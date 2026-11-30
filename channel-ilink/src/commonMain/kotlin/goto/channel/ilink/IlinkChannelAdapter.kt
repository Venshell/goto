package goto.channel.ilink

import co.touchlab.kermit.Logger
import goto.channel.ChannelAccount
import goto.channel.ChannelAdapter
import goto.channel.ChannelCapabilities
import goto.channel.ChannelErrorSeverity
import goto.channel.ChannelException
import goto.channel.ChannelStatus
import goto.channel.ChatScope
import goto.channel.ContentKind
import goto.channel.InboundListener
import goto.channel.LoginUiFlow
import goto.channel.OutboundMessage
import goto.channel.PeerId
import goto.channel.SendReceipt
import goto.channel.ilink.auth.QrLoginClient
import goto.channel.ilink.media.CdnClient
import goto.channel.ilink.media.CdnConfig
import goto.channel.ilink.media.CdnHttp
import goto.channel.ilink.media.MediaStorage
import goto.channel.ilink.media.NoOpSilkTranscoder
import goto.channel.ilink.media.SilkTranscoder
import goto.channel.ilink.media.ktorCdnHttp
import goto.channel.ilink.outbound.MessageSender
import goto.channel.ilink.poll.InboundPipeline
import goto.channel.ilink.poll.SessionPauseGuard
import goto.channel.ilink.poll.SessionPausedException
import goto.channel.ilink.poll.UpdatesPoller
import goto.channel.ilink.protocol.BaseInfo
import goto.channel.ilink.protocol.BaseInfoDto
import goto.channel.ilink.protocol.GetUploadUrlReq
import goto.channel.ilink.protocol.GetUploadUrlResp
import goto.channel.ilink.protocol.IlinkEndpoints
import goto.channel.ilink.protocol.IlinkHttp
import goto.channel.ilink.protocol.IlinkJson
import goto.channel.ilink.protocol.SendMessageMsg
import goto.channel.ilink.protocol.SendMessageResp
import goto.channel.ilink.protocol.TypingStatusValues
import goto.channel.ilink.protocol.WeixinMessage
import goto.channel.ilink.store.ContextTokenStore
import goto.channel.ilink.store.CredentialStore
import goto.channel.ilink.store.UpdatesBufStore
import io.ktor.client.HttpClient
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject

/**
 * ChannelAdapter 的 iLink 装配实现（M0-CONTRACT 实现者 C；§1.3 SPI / §2.6 / §2.7）。
 *
 * - login：[QrLoginClient.runLogin] 驱动 [LoginUiFlow]；CONFIRMED 落盘凭据后返回账号。
 * - start：读凭据 → notifyStart → 起 [UpdatesPoller] 循环协程。
 * - send：经 [MessageSender]，受 [SessionPauseGuard] 约束（暂停时抛 TOKEN_STALE）。
 * - setTyping：getconfig → typing_ticket → sendtyping；24h TTL 缓存（简化为固定 24h）。
 * - status：StateFlow，暂停/错误/收发时间戳随循环更新。
 */
class IlinkChannelAdapter(
    val config: IlinkConfig = IlinkConfig(),
    private val httpClient: HttpClient = IlinkHttp.defaultHttpClient(),
    private val silkTranscoder: SilkTranscoder = NoOpSilkTranscoder(),
) : ChannelAdapter {

    override val channelId: String = "ilink"

    override val capabilities = ChannelCapabilities(
        chatScopes = setOf(ChatScope.DIRECT),
        inboundKinds = setOf(ContentKind.TEXT, ContentKind.IMAGE, ContentKind.VOICE, ContentKind.FILE, ContentKind.VIDEO),
        // VOICE 出站路径上游不存在（§2.8）
        outboundKinds = setOf(ContentKind.TEXT, ContentKind.IMAGE, ContentKind.VIDEO, ContentKind.FILE),
        maxOutboundTextChars = MessageSender.MAX_OUTBOUND_TEXT_CHARS,
        maxInboundMediaBytes = CdnClient.MAX_INBOUND_MEDIA_BYTES,
        maxOutboundMediaBytes = null, // UNKNOWN（U12）
        supportsTyping = true,
        supportsQuote = true,
        supportsStreaming = false,
    )

    private val logger = Logger.withTag("ilink")

    private val http = IlinkHttp(httpClient, object : IlinkHttp.ConfigAccess {
        override val ilinkAppId: String = config.ilinkAppId
        override val appVersion: String = config.appVersion
        override val routeTag: String? = config.routeTag
    })
    private val endpoints = IlinkEndpoints(
        http = http,
        channelVersion = config.appVersion,
        botAgent = config.botAgent,
    )
    private val loginClient = QrLoginClient(http, endpoints)

    private val credentialStore = CredentialStore(config.dataDir)
    private val bufStore = UpdatesBufStore(config.dataDir)
    private val contextTokenStore = ContextTokenStore(config.dataDir)
    private val storage = MediaStorage(config.dataDir)
    private val pauseGuard = SessionPauseGuard()

    private val cdnHttp: CdnHttp = ktorCdnHttp(httpClient)
    private val cdnClient = CdnClient(
        getUploadUrl = { req: GetUploadUrlReq -> uploadUrlCall(req) },
        config = CdnConfig.from(config) { baseInfo() },
        storage = storage,
        http = cdnHttp,
    )

    private val pipeline = InboundPipeline(
        cdnClient = cdnClient,
        storage = storage,
        contextTokenStore = contextTokenStore,
        silkTranscoder = silkTranscoder,
    )
    private val messageSender = MessageSender(
        sendMessage = { msg: SendMessageMsg -> sendCall(msg) },
        cdnClient = cdnClient,
        contextTokenStore = contextTokenStore,
    )

    private val statusFlow = MutableStateFlow(
        ChannelStatus(running = false, pausedUntilMs = null, lastInboundAtMs = null, lastOutboundAtMs = null, lastError = null),
    )
    override val status: StateFlow<ChannelStatus> = statusFlow.asStateFlow()

    // 运行态（start/stop 管理）
    private val scope = CoroutineScope(SupervisorJob())
    private var pollJob: Job? = null
    private var sessionToken: String? = null
    private var sessionBaseUrl: String? = null

    private fun baseInfo(): BaseInfoDto = BaseInfo.build(config.appVersion, config.botAgent).let { BaseInfoDto.from(it) }

    // ------------------------------------------------------------------
    // login
    // ------------------------------------------------------------------

    override suspend fun login(ui: LoginUiFlow): ChannelAccount? {
        val localToken = credentialStore.load()?.token
        val result = loginClient.runLogin(
            ui = ui,
            localTokens = listOfNotNull(localToken),
            nowMs = { System.currentTimeMillis() },
            onRefresh = {
                try {
                    loginClient.fetchQrCode(listOfNotNull(localToken))
                } catch (e: Exception) {
                    logger.e { "refresh qrcode failed: ${e.message}" }
                    null
                }
            },
        )
        if (!result.connected) {
            // ALREADY_BOUND 是成功终态但 SPI 返回 null（本地凭据视为有效，无需重复登录）
            logger.i { "login finished: connected=${result.connected} alreadyBound=${result.alreadyBound} msg=${result.message}" }
            return null
        }
        val accountId = result.accountId
            ?: throw ChannelException(ChannelErrorSeverity.FATAL, "登录失败：服务器未返回 ilink_bot_id。")
        val credential = CredentialStore.StoredCredential(
            accountId = accountId,
            baseUrl = result.baseUrl,
            ownerPeerId = result.userId,
            tokenCipher = result.botToken.orEmpty(),
            keySource = CredentialStore.StoredCredential.KEY_SOURCE_PLAIN_DEV,
        )
        credentialStore.save(credential)
        // 登录成功后触发 notifystart（对齐上游 gateway.startAccount；失败仅告警不阻断）
        notifyLifecycle(start = true, credential)
        ui.onState(goto.channel.LoginState.CONFIRMED)
        return ChannelAccount(
            accountId = accountId,
            displayName = null,
            endpointHint = result.baseUrl,
            ownerPeerId = result.userId?.let { PeerId(it) },
            secret = buildJsonObject {
                put("bot_token", JsonPrimitive(result.botToken.orEmpty()))
                put("baseurl", JsonPrimitive(result.baseUrl ?: ""))
                put("ilink_user_id", JsonPrimitive(result.userId ?: ""))
            },
        )
    }

    // ------------------------------------------------------------------
    // start / stop
    // ------------------------------------------------------------------

    override suspend fun start(listener: InboundListener) {
        if (pollJob?.isActive == true) {
            logger.w { "start: poller already running (idempotent)" }
            return
        }
        val credential = credentialStore.load()
            ?: throw ChannelException(ChannelErrorSeverity.FATAL, "未登录：凭据不存在（先执行 QR 登录）。")
        val token = credential.token
        if (token.isBlank()) {
            throw ChannelException(ChannelErrorSeverity.FATAL, "凭据存在但 bot_token 为空。")
        }
        val baseUrl = credential.baseUrl?.takeIf { it.isNotBlank() } ?: config.defaultBaseUrl
        sessionToken = token
        sessionBaseUrl = baseUrl

        notifyLifecycle(start = true, credential)

        pollJob = scope.launch {
            val poller = UpdatesPoller(
                getUpdates = { buf, timeoutMs ->
                    endpoints.getUpdates(
                        getUpdatesBuf = buf,
                        token = token,
                        baseUrl = baseUrl,
                        timeoutMs = timeoutMs,
                    )
                },
                processMessage = { msg ->
                    // raw 审计：message_id 等已由 uint64 扫描保证为字符串，重新编码为 JsonObject
                    val raw: JsonObject = Json.parseToJsonElement(
                        IlinkJson.json.encodeToString(WeixinMessage.serializer(), msg),
                    ) as JsonObject
                    val inbound = pipeline.process(msg, raw)
                    if (inbound != null) {
                        updateStatus { it.copy(lastInboundAtMs = System.currentTimeMillis()) }
                        listener.onMessage(inbound)
                    }
                },
                bufStore = bufStore,
                pauseGuard = pauseGuard,
                defaultTimeoutMs = config.longPollTimeoutMs,
                onPauseChange = { pausedUntil ->
                    updateStatus { it.copy(pausedUntilMs = pausedUntil) }
                },
                onError = { m -> updateStatus { it.copy(lastError = m) } },
            )
            updateStatus { it.copy(running = true, lastError = null) }
            logger.i { "poller started (baseUrl=$baseUrl)" }
            try {
                poller.run()
            } catch (e: kotlinx.coroutines.CancellationException) {
                logger.i { "poller stopped (aborted)" }
            } catch (e: Exception) {
                logger.e { "poller crashed: ${e.message}" }
                updateStatus { it.copy(lastError = "poller crashed: ${e.message}") }
            } finally {
                updateStatus { it.copy(running = false) }
            }
        }
    }

    override suspend fun stop() {
        logger.i { "stopping: cancel in-flight long poll + notifyStop" }
        pollJob?.cancelAndJoin()
        pollJob = null
        sessionToken = null
        sessionBaseUrl = null
        updateStatus { it.copy(running = false, pausedUntilMs = null) }
        // notifyStop 失败仅告警不阻断（channel.js stopAccount 事实）
        val credential = credentialStore.load()
        if (credential != null) {
            notifyLifecycle(start = false, credential)
        }
    }

    // ------------------------------------------------------------------
    // send
    // ------------------------------------------------------------------

    override suspend fun send(peerId: PeerId, message: OutboundMessage): List<SendReceipt> {
        val token = sessionToken ?: credentialStore.load()?.token
            ?: throw ChannelException(ChannelErrorSeverity.FATAL, "未登录：凭据不存在。")
        try {
            pauseGuard.assertActive()
        } catch (e: SessionPausedException) {
            throw ChannelException(
                ChannelErrorSeverity.TOKEN_STALE,
                "session paused (errcode -14), ${e.remainingMs / 60_000} min remaining",
                e,
            )
        }
        val baseUrl = sessionBaseUrl
            ?: credentialStore.load()?.baseUrl?.takeIf { it.isNotBlank() }
            ?: config.defaultBaseUrl
        if (sessionToken == null) {
            sessionToken = token
            sessionBaseUrl = baseUrl
        }
        val receipts = messageSender.send(peerId, message)
        updateStatus { it.copy(lastOutboundAtMs = System.currentTimeMillis()) }
        return receipts
    }

    // ------------------------------------------------------------------
    // setTyping（§2.7：getconfig → typing_ticket → sendtyping；24h 固定 TTL 简化）
    // ------------------------------------------------------------------

    private data class TypingTicket(val ticket: String, val cachedAtMs: Long)

    @Volatile
    private var typingTicketCache: TypingTicket? = null

    override suspend fun setTyping(peerId: PeerId, typing: Boolean) {
        val token = sessionToken ?: return
        val baseUrl = sessionBaseUrl ?: config.defaultBaseUrl
        val contextToken = contextTokenStore.get(peerId.value)
        if (contextToken == null) {
            logger.d { "setTyping: no context_token for ${peerId.value}, skip" }
            return
        }
        val ticket = obtainTypingTicket(peerId.value, contextToken, token, baseUrl)
        if (ticket.isNullOrEmpty()) {
            logger.d { "setTyping: ticket unavailable, typing disabled" }
            return
        }
        try {
            endpoints.sendTyping(
                ilinkUserId = peerId.value,
                typingTicket = ticket,
                status = if (typing) TypingStatusValues.TYPING else TypingStatusValues.CANCEL,
                token = token,
                baseUrl = baseUrl,
            )
        } catch (e: ChannelException) {
            logger.w { "sendTyping failed (ignored): ${e.message}" }
        }
    }

    private suspend fun obtainTypingTicket(userId: String, contextToken: String, token: String, baseUrl: String): String? {
        typingTicketCache?.let { cached ->
            if (System.currentTimeMillis() - cached.cachedAtMs < TYPING_TICKET_TTL_MS) return cached.ticket
        }
        return try {
            val resp = endpoints.getConfig(
                ilinkUserId = userId,
                contextToken = contextToken,
                token = token,
                baseUrl = baseUrl,
            )
            val ticket = resp.typing_ticket
            typingTicketCache = ticket?.let { TypingTicket(it, System.currentTimeMillis()) }
            ticket
        } catch (e: ChannelException) {
            // getconfig 失败：静默降级，typing 禁用（§2.10）
            logger.w { "getConfig for typing ticket failed (ignored): ${e.message}" }
            null
        }
    }

    // ------------------------------------------------------------------
    // 内部端点桥接（供 CdnClient / MessageSender 注入）
    // ------------------------------------------------------------------

    private suspend fun uploadUrlCall(req: GetUploadUrlReq): GetUploadUrlResp {
        val token = sessionToken ?: credentialStore.load()?.token
            ?: throw ChannelException(ChannelErrorSeverity.FATAL, "未登录：凭据不存在。")
        val baseUrl = sessionBaseUrl
            ?: credentialStore.load()?.baseUrl?.takeIf { it.isNotBlank() }
            ?: config.defaultBaseUrl
        return endpoints.getUploadUrl(req = req, token = token, baseUrl = baseUrl)
    }

    private suspend fun sendCall(msg: SendMessageMsg): SendMessageResp {
        val token = sessionToken ?: credentialStore.load()?.token
            ?: throw ChannelException(ChannelErrorSeverity.FATAL, "未登录：凭据不存在。")
        val baseUrl = sessionBaseUrl
            ?: credentialStore.load()?.baseUrl?.takeIf { it.isNotBlank() }
            ?: config.defaultBaseUrl
        return endpoints.sendMessage(msg = msg, token = token, baseUrl = baseUrl)
    }

    private suspend fun notifyLifecycle(start: Boolean, credential: CredentialStore.StoredCredential) {
        val token = credential.token
        if (token.isBlank()) return
        val baseUrl = credential.baseUrl?.takeIf { it.isNotBlank() } ?: config.defaultBaseUrl
        try {
            if (start) endpoints.notifyStart(token, baseUrl) else endpoints.notifyStop(token, baseUrl)
        } catch (e: ChannelException) {
            logger.w { "notify${if (start) "Start" else "Stop"} failed (ignored): ${e.message}" }
        }
    }

    private inline fun updateStatus(transform: (ChannelStatus) -> ChannelStatus) {
        statusFlow.value = transform(statusFlow.value)
    }

    companion object {
        /** §2.7：typing ticket 缓存 TTL = 24h 内随机时刻刷新；M0 简化为固定 24h。 */
        const val TYPING_TICKET_TTL_MS: Long = 24 * 60 * 60 * 1000L
    }
}
