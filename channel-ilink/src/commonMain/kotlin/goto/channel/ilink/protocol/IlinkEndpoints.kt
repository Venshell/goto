package goto.channel.ilink.protocol

import goto.channel.ChannelErrorSeverity
import goto.channel.ChannelException
import kotlinx.serialization.json.JsonObject

/**
 * 全端点函数（CHANNEL-DESIGN §2.2；字段与上游 api.js / login-qr.js 对齐）。
 *
 * 端点清单：
 * | 函数 | 端点 | 鉴权 | 超时 |
 * |---|---|---|---|
 * | getBotQrcode | POST ilink/bot/get_bot_qrcode?bot_type=3 | 无 token | 35s |
 * | pollQrStatus | GET ilink/bot/get_qrcode_status?qrcode=... | 无（GET header 差异） | 35s |
 * | getUpdates | POST ilink/bot/getupdates | token | 35s（服务端可覆盖） |
 * | sendMessage | POST ilink/bot/sendmessage | token | 15s |
 * | getUploadUrl | POST ilink/bot/getuploadurl | token | 15s |
 * | getConfig | POST ilink/bot/getconfig | token | 10s |
 * | sendTyping | POST ilink/bot/sendtyping | token | 10s |
 * | notifyStart/notifyStop | POST ilink/bot/msg/notify{start,stop} | token | 10s |
 */
class IlinkEndpoints(
    private val http: IlinkHttp,
    private val channelVersion: String,
    private val botAgent: String?,
) {
    /** QR 状态轮询客户端超时（login-qr.js `QR_LONG_POLL_TIMEOUT_MS`）。 */
    private val qrLongPollTimeoutMs: Long = 35_000L

    // ---------------------------------------------------------------------------
    // §2.2.1 get_bot_qrcode（body 无 base_info —— 事实）
    // ---------------------------------------------------------------------------

    /**
     * POST ilink/bot/get_bot_qrcode?bot_type={botType}
     * bot_type 固定 "3"（login-qr.js `DEFAULT_ILINK_BOT_TYPE`）。
     */
    suspend fun getBotQrcode(
        localTokens: List<String>,
        baseUrl: String,
        botType: String = DEFAULT_BOT_TYPE,
    ): QrCodeResponse {
        val body = IlinkJson.json.encodeToString(
            GetBotQrcodeReq.serializer(),
            GetBotQrcodeReq(local_token_list = localTokens),
        )
        val raw = http.postJson(
            baseUrl = baseUrl,
            endpoint = "ilink/bot/get_bot_qrcode?bot_type=$botType",
            body = body,
            token = null,
            timeoutMs = qrLongPollTimeoutMs,
            label = "fetchQRCode",
        )
        return IlinkJson.json.decodeFromString(QrCodeResponse.serializer(), raw)
    }

    // ---------------------------------------------------------------------------
    // §2.2.2 get_qrcode_status（GET，header 差异；网关错误由调用方按 wait 处理）
    // ---------------------------------------------------------------------------

    /** GET ilink/bot/get_qrcode_status?qrcode={qrcode}[&verify_code={code}]。 */
    suspend fun pollQrStatus(
        qrcode: String,
        verifyCode: String?,
        baseUrl: String,
    ): QrStatusResponse {
        var endpoint = "ilink/bot/get_qrcode_status?qrcode=${urlEncode(qrcode)}"
        if (!verifyCode.isNullOrEmpty()) {
            endpoint += "&verify_code=${urlEncode(verifyCode)}"
        }
        // GET 失败（含 HTTP 错误）不在此处转 wait —— 与上游 pollQRStatus 一致，由状态机循环 catch。
        val raw = http.get(
            baseUrl = baseUrl,
            endpoint = endpoint,
            timeoutMs = qrLongPollTimeoutMs,
            label = "pollQRStatus",
        )
        return IlinkJson.json.decodeFromString(QrStatusResponse.serializer(), raw)
    }

    // ---------------------------------------------------------------------------
    // §2.2.3 getupdates（长轮询；客户端超时 → 空响应控制流）
    // ---------------------------------------------------------------------------

    /**
     * POST ilink/bot/getupdates。
     * 客户端超时（外部取消之外的内部超时）返回空响应（ret=0、buf 不变）——正常控制流。
     * 外部取消（CancellationException）透传。
     */
    suspend fun getUpdates(
        getUpdatesBuf: String,
        token: String,
        baseUrl: String,
        timeoutMs: Long? = DEFAULT_LONG_POLL_TIMEOUT_MS,
    ): GetUpdatesResp {
        val req = GetUpdatesReq(
            get_updates_buf = getUpdatesBuf,
            base_info = BaseInfoDto.from(BaseInfo.build(channelVersion, botAgent)),
        )
        val body = IlinkJson.json.encodeToString(GetUpdatesReq.serializer(), req)
        val raw = try {
            http.postJson(
                baseUrl = baseUrl,
                endpoint = "ilink/bot/getupdates",
                body = body,
                token = token,
                timeoutMs = timeoutMs,
                label = "getUpdates",
            )
        } catch (e: goto.channel.ChannelException) {
            // api.js getUpdates catch：AbortError（超时）→ 空响应（buf 不变）；其余 rethrow。
            val c = http.classify(e)
            if (c.type == IlinkHttp.ErrorType.TIMEOUT) {
                return GetUpdatesResp(get_updates_buf = getUpdatesBuf)
            }
            throw e
        }
        return parseUpdatesResp(raw)
    }

    private fun parseUpdatesResp(raw: String): GetUpdatesResp {
        val obj = IlinkJson.parse(raw)
        return IlinkJson.json.decodeFromJsonElement(GetUpdatesResp.serializer(), obj)
    }

    // ---------------------------------------------------------------------------
    // §2.2.4 sendmessage（ret != 0 抛错）
    // ---------------------------------------------------------------------------

    suspend fun sendMessage(
        msg: SendMessageMsg,
        token: String,
        baseUrl: String,
        timeoutMs: Long? = null,
    ): SendMessageResp {
        val req = SendMessageReq(msg = msg, base_info = BaseInfoDto.from(BaseInfo.build(channelVersion, botAgent)))
        val body = IlinkJson.json.encodeToString(SendMessageReq.serializer(), req)
        val raw = http.postJson(
            baseUrl = baseUrl,
            endpoint = "ilink/bot/sendmessage",
            body = body,
            token = token,
            timeoutMs = timeoutMs ?: DEFAULT_API_TIMEOUT_MS,
            label = "sendMessage",
        )
        val resp = IlinkJson.json.decodeFromJsonElement(SendMessageResp.serializer(), IlinkJson.parse(raw))
        if (resp.ret != 0) {
            throw ChannelException(
                ChannelErrorSeverity.RETRYABLE,
                "sendMessage ret=${resp.ret} errmsg=${resp.errmsg ?: "(none)"}",
            )
        }
        return resp
    }

    // ---------------------------------------------------------------------------
    // §2.2.5 getuploadurl
    // ---------------------------------------------------------------------------

    suspend fun getUploadUrl(
        req: GetUploadUrlReq,
        token: String,
        baseUrl: String,
    ): GetUploadUrlResp {
        val body = IlinkJson.json.encodeToString(GetUploadUrlReq.serializer(), req)
        val raw = http.postJson(
            baseUrl = baseUrl,
            endpoint = "ilink/bot/getuploadurl",
            body = body,
            token = token,
            timeoutMs = DEFAULT_API_TIMEOUT_MS,
            label = "getUploadUrl",
        )
        return IlinkJson.json.decodeFromString(GetUploadUrlResp.serializer(), raw)
    }

    // ---------------------------------------------------------------------------
    // §2.2.6 getconfig / §2.2.7 sendtyping / §2.2.8 notify*
    // ---------------------------------------------------------------------------

    suspend fun getConfig(
        ilinkUserId: String,
        contextToken: String,
        token: String,
        baseUrl: String,
    ): GetConfigResp {
        val req = GetConfigReq(
            ilink_user_id = ilinkUserId,
            context_token = contextToken,
            base_info = BaseInfoDto.from(BaseInfo.build(channelVersion, botAgent)),
        )
        val raw = http.postJson(
            baseUrl = baseUrl,
            endpoint = "ilink/bot/getconfig",
            body = IlinkJson.json.encodeToString(GetConfigReq.serializer(), req),
            token = token,
            timeoutMs = DEFAULT_CONFIG_TIMEOUT_MS,
            label = "getConfig",
        )
        return IlinkJson.json.decodeFromString(GetConfigResp.serializer(), raw)
    }

    suspend fun sendTyping(
        ilinkUserId: String,
        typingTicket: String,
        status: Int,
        token: String,
        baseUrl: String,
    ) {
        val req = SendTypingReq(
            ilink_user_id = ilinkUserId,
            typing_ticket = typingTicket,
            status = status,
            base_info = BaseInfoDto.from(BaseInfo.build(channelVersion, botAgent)),
        )
        http.postJson(
            baseUrl = baseUrl,
            endpoint = "ilink/bot/sendtyping",
            body = IlinkJson.json.encodeToString(SendTypingReq.serializer(), req),
            token = token,
            timeoutMs = DEFAULT_CONFIG_TIMEOUT_MS,
            label = "sendTyping",
        )
    }

    suspend fun notifyStart(token: String, baseUrl: String): NotifyResp =
        notify("ilink/bot/msg/notifystart", token, baseUrl, "notifyStart")

    suspend fun notifyStop(token: String, baseUrl: String): NotifyResp =
        notify("ilink/bot/msg/notifystop", token, baseUrl, "notifyStop")

    private suspend fun notify(endpoint: String, token: String, baseUrl: String, label: String): NotifyResp {
        val req = NotifyReq(base_info = BaseInfoDto.from(BaseInfo.build(channelVersion, botAgent)))
        val raw = http.postJson(
            baseUrl = baseUrl,
            endpoint = endpoint,
            body = IlinkJson.json.encodeToString(NotifyReq.serializer(), req),
            token = token,
            timeoutMs = DEFAULT_CONFIG_TIMEOUT_MS,
            label = label,
        )
        return IlinkJson.json.decodeFromString(NotifyResp.serializer(), raw)
    }

    companion object {
        /** login-qr.js `DEFAULT_ILINK_BOT_TYPE`。 */
        const val DEFAULT_BOT_TYPE: String = "3"

        /** api.js `DEFAULT_API_TIMEOUT_MS`（sendmessage/getuploadurl）。 */
        const val DEFAULT_API_TIMEOUT_MS: Long = 15_000L

        /** api.js `DEFAULT_CONFIG_TIMEOUT_MS`（getconfig/sendtyping/notify*）。 */
        const val DEFAULT_CONFIG_TIMEOUT_MS: Long = 10_000L

        /** 默认长轮询超时（api.js `DEFAULT_LONG_POLL_TIMEOUT_MS`）。 */
        const val DEFAULT_LONG_POLL_TIMEOUT_MS: Long = 35_000L

        /**
         * query 参数百分号编码（对齐 JS `encodeURIComponent` 效果；采用 RFC 3986 unreserved
         * 集合更严格，服务端解码等价）。
         */
        internal fun urlEncode(s: String): String {
            val out = StringBuilder(s.length)
            for (b in s.encodeToByteArray()) {
                val c = b.toInt() and 0xff
                when {
                    c in 'A'.code..'Z'.code || c in 'a'.code..'z'.code ||
                        c in '0'.code..'9'.code || c == '-'.code || c == '.'.code ||
                        c == '_'.code || c == '~'.code -> out.append(c.toChar())
                    else -> {
                        out.append('%')
                        val hex = c.toString(16).uppercase()
                        if (hex.length == 1) out.append('0')
                        out.append(hex)
                    }
                }
            }
            return out.toString()
        }
    }
}
