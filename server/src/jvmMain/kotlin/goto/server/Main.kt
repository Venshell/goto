package goto.server

import com.goto.memory.MemoryEngine
import com.goto.memory.context.ContextBuilder
import com.goto.memory.llm.LlmClient
import com.goto.memory.llm.LlmConfig
import com.goto.memory.maintenance.MaintenanceConfig
import com.goto.memory.maintenance.MaintenanceJob
import com.goto.memory.model.ChatMessage
import com.goto.memory.model.Confidence
import com.goto.memory.model.CorePeerId
import com.goto.memory.model.MemoryDraft
import com.goto.memory.model.MemoryKind
import com.goto.memory.model.MessageId
import com.goto.memory.model.RetrievalQuery
import com.goto.memory.model.SessionId
import com.goto.memory.model.newUlid
import com.goto.memory.processor.ConsolidationStage
import com.goto.memory.processor.ExtractionStage
import com.goto.memory.processor.PromptRunner
import com.goto.memory.retriever.HybridRetriever
import com.goto.memory.store.DriverFactory
import com.goto.memory.store.JdbcMemoryStore
import com.goto.memory.store.JdbcMessageStore
import com.goto.memory.store.JdbcRuntimeMetaStore
import com.goto.memory.store.JdbcSearchIndexStore
import com.goto.memory.store.ports.MessageStore
import goto.channel.ChannelAdapter
import goto.channel.InboundListener
import goto.channel.InboundMessage
import goto.gateway.ChatOrchestrator
import goto.gateway.GatewayConfig
import goto.gateway.MemoryToolHandlers
import goto.gateway.Persona
import goto.gateway.SessionRules
import goto.gateway.SessionState
import goto.channel.ContentPart
import goto.channel.PeerId
import co.touchlab.kermit.Logger
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import java.nio.file.Files
import java.nio.file.Paths

private val log = Logger.withTag("server")

/**
 * goto 服务器组装根（Assembly Root）。
 * 职责：把 core/gateway/channel 三层装配成一个可运行整体。
 * 配置读取 config.json（LlmConfig/GatewayConfig/embedding），无配置文件时给可用默认值。
 */
class Assembly(private val dataDir: String) {

    /** 运行配置：{dataDir}/config.json（不存在自动生成样例），环境变量覆盖 LLM 段。 */
    val appConfig = AppConfig.load(dataDir)

    val handles = DriverFactory().create(
        DriverFactory.Config(
            dbPath = "jdbc:sqlite:$dataDir/goto.db",
            // sqlite-vec 扩展（可选）：存在即加载，缺失自动降级 FTS-only（MEMORY-DESIGN §7.2 L2）
            vecExtensionPath = appConfig.vector.extensionPath?.takeIf { it.isNotBlank() },
            embeddingDim = appConfig.embedding?.dim ?: appConfig.vector.dim,
        ),
    )

    val memoryStore = JdbcMemoryStore(handles.database, handles.connection, com.goto.memory.store.JdbcFtsSupport(handles.connection))
    val messageStore: MessageStore = JdbcMessageStore(handles.database)
    val runtimeMeta = JdbcRuntimeMetaStore(handles.database)
    val searchIndex = JdbcSearchIndexStore(handles.database, handles.connection, com.goto.memory.store.JdbcFtsSupport(handles.connection))
    val entityStore: com.goto.memory.entity.EntityStore = com.goto.memory.entity.JdbcEntityStore(handles.database)

    /** LLM 配置：环境变量（GOTO_LLM_BASE_URL/GOTO_LLM_API_KEY/GOTO_LLM_MODEL）优先于 config.json。 */
    val llmConfig = LlmConfig(
        baseUrl = System.getenv("GOTO_LLM_BASE_URL") ?: appConfig.llm.baseUrl,
        apiKey = System.getenv("GOTO_LLM_API_KEY") ?: appConfig.llm.apiKey,
        model = System.getenv("GOTO_LLM_MODEL") ?: appConfig.llm.model,
        temperature = appConfig.llm.temperature,
    )

    val llm: LlmClient = com.goto.memory.llm.OpenAiCompatClient(llmConfig)

    /** Embedding 配置：config.json embedding 段非 null 即启用向量通道（L0 完整形态）。 */
    private val embeddingClient: com.goto.memory.llm.EmbeddingClient? =
        appConfig.embedding?.let { sec ->
            com.goto.memory.llm.OpenAiCompatClient(
                llmConfig = LlmConfig(baseUrl = sec.baseUrl, apiKey = sec.apiKey, model = sec.model),
                embeddingConfig = com.goto.memory.llm.EmbeddingConfig(
                    baseUrl = sec.baseUrl, apiKey = sec.apiKey, model = sec.model, dim = sec.dim,
                ),
            )
        }

    val gatewayConfig = GatewayConfig(
        model = llmConfig.model,
        warmGapMs = appConfig.gateway.warmGapMinutes * 60 * 1000,
        archiveGapMs = appConfig.gateway.archiveGapMinutes * 60 * 1000,
        compactThresholdMessages = appConfig.gateway.compactThresholdMessages,
        retrievalTopN = appConfig.gateway.retrievalTopN,
    )

    val conflictLookup = com.goto.memory.store.ConflictLookupPortImpl(memoryStore)

    val engine = MemoryEngine(
        memoryStore = memoryStore,
        messageStore = messageStore,
        searchIndex = searchIndex,
        runtimeMeta = runtimeMeta,
        extraction = ExtractionStage(PromptRunner(llm, model = llmConfig.model)),
        consolidation = ConsolidationStage(
            memoryStore = memoryStore,
            searchIndex = searchIndex,
            arbitration = com.goto.memory.processor.ArbitrationStage(
                memoryStore = memoryStore,
                promptRunner = PromptRunner(llm, model = llmConfig.model),
            ),
        ),
        retriever = HybridRetriever(memoryStore, searchIndex, embedding = embeddingClient, conflictLookup = conflictLookup),
        contextBuilder = ContextBuilder(),
        embeddingClient = embeddingClient, // config.json embedding 段启用时 L0 完整形态
        conflictLookup = conflictLookup,
    )

    val tools = MemoryToolHandlers(engine)

    /** 记忆维护作业（M3-C：unembedded 回填 + 自动归档 + FTS 自检，挂 sweep 周期）。 */
    val maintenance = MaintenanceJob(
        engine = engine,
        searchIndex = searchIndex,
        config = MaintenanceConfig(
            archiveDays = appConfig.maintenance.archiveDays,
            maxImportance = appConfig.maintenance.maxImportance,
        ),
        ftsIntervalRounds = 10,       // FTS rebuild 自检每 10 轮维护一次（≈100 分钟 @60s sweep）
    )

    val orchestrator = ChatOrchestrator(
        engine = engine,
        llm = llm,
        tools = tools,
        config = gatewayConfig,
        persona = Persona(),
    )

    /** 启动期维护：FTS 自检 + sweep 协程由宿主启动。 */
    fun startupMaintenance() {
        DriverFactory().checkAndRepairFts(handles, System.currentTimeMillis())
    }
}

/**
 * 统一入口：`MainKt login|bot|api [dataDir]`
 * - login: QR 登录 CLI（复用 channel-ilink 工具）
 * - bot:   记忆版微信 bot（QR 已登录凭据 + LLM + 记忆）
 * - api:   HTTP API 服务器（Ktor，M1 提供管理端只读接口 + 手动触发）
 */
fun main(args: Array<String>) {
    val mode = args.firstOrNull()?.lowercase() ?: "bot"
    val dataDir = args.getOrNull(1) ?: "./data"
    Files.createDirectories(Paths.get(dataDir))

    when (mode) {
        "login" -> goto.channel.ilink.tools.runQrLoginCli(arrayOf(dataDir))
        "bot" -> runBot(dataDir)
        "api" -> runApi(dataDir)
        else -> {
            println("用法: goto-server login|bot|api [dataDir]")
            kotlin.system.exitProcess(2)
        }
    }
}

/**
 * 记忆版 bot：iLink 收消息 → gateway 编排（检索注入 + tools）→ 回复。
 * T2 兜底 sweep 以 60s 周期跑在独立协程。
 */
fun runBot(dataDir: String) = runBlocking {
    val assembly = Assembly(dataDir)
    assembly.startupMaintenance()

    val adapter: ChannelAdapter = goto.channel.ilink.IlinkChannelAdapter(
        config = goto.channel.ilink.IlinkConfig(dataDir = dataDir),
    )

    // sweep 协程（T2 兜底）：60s 周期；每 10 轮叠加一次记忆维护（M3-C 自动遗忘/归档）
    val sweepJob = launch(kotlinx.coroutines.Dispatchers.Default) {
        var sweepRounds = 0
        while (true) {
            kotlinx.coroutines.delay(60_000)
            sweepRounds += 1
            runCatching { assembly.engine.runSweep() }
                .onFailure { log.w { "sweep failed: ${it.message}" } }
            if (sweepRounds % 10 == 0) {
                runCatching { assembly.maintenance.runFullMaintenance() }
                    .onSuccess { report ->
                        log.i { "maintenance: archived=${report.archived} backfilled=${report.backfilled} fts=${report.ftsChecked}" }
                    }
                    .onFailure { log.w { "maintenance failed: ${it.message}" } }
            }
        }
    }

    adapter.start(InboundListener { msg ->
        try {
            handleInbound(assembly, adapter, msg)
        } catch (e: Exception) {
            log.e(e) { "turn failed: ${e.message}" }
            runCatching {
                adapter.send(msg.peerId, goto.channel.OutboundMessage(
                    parts = listOf(ContentPart.Text("（我这边出了点小状况，稍后再聊）")),
                    replyTicket = msg.replyTicket,
                ))
            }
        }
    })
    log.i { "goto bot started (dataDir=$dataDir, model=${assembly.gatewayConfig.model})" }
    sweepJob.join()
}

/** 单条入站消息处理：Q11 会话判定 → 编排一轮。 */
private suspend fun handleInbound(
    assembly: Assembly,
    adapter: ChannelAdapter,
    msg: InboundMessage,
) {
    val peer = CorePeerId(msg.peerId.value)
    val now = System.currentTimeMillis()

    // Q11 会话判定：活跃继续 / 保温回归 / 冷启动
    val activeSession = findActiveSession(assembly.messageStore, peer)
    when (val decision = SessionRules.decide(activeSession?.let { it.id }, activeSession?.lastMsgAt, now, assembly.gatewayConfig)) {
        is goto.gateway.SessionRules.TouchDecision.ColdStart -> {
            // 归档旧会话（如有），新建会话
            decision.archivedSessionId?.let {
                assembly.messageStore.updateSessionState(it, "archived", null)
                assembly.engine.ingestSessionClosed(it)
            }
            assembly.messageStore.ensurePeer(peer, msg.peerId.value, isSelf = false, now)
            // 必须用 DB 实际写入的 session id（createSession 自己生成，
            // 不能用 decision.newSessionId 那个未落库的占位 id，否则 messages FK 失败）
            val realSessionId = assembly.messageStore.createSession(peer, now)
            runTurnFor(assembly, adapter, msg, realSessionId)
        }
        is goto.gateway.SessionRules.TouchDecision.ReopenAfterGap -> {
            // 关闭旧会话触发提取，保温回归继续同一会话
            if (decision.closedForExtraction) {
                assembly.engine.ingestSessionClosed(decision.sessionId)
            }
            runTurnFor(assembly, adapter, msg, decision.sessionId)
        }
        is goto.gateway.SessionRules.TouchDecision.Continue -> {
            runTurnFor(assembly, adapter, msg, decision.sessionId)
        }
    }
}

private suspend fun runTurnFor(
    assembly: Assembly,
    adapter: ChannelAdapter,
    msg: InboundMessage,
    session: SessionId,
) {
    assembly.orchestrator.runTurn(
        inbound = msg,
        session = session,
        peerDisplayName = msg.peerId.value,
    ) { outbound ->
        adapter.send(msg.peerId, outbound)
    }
}

/** 查 peer 的活跃/保温会话（state != archived，lastMsgAt 最新）。 */
private suspend fun findActiveSession(
    store: MessageStore,
    peer: CorePeerId,
): MessageStore.SessionInfo? =
    store.listSessions().firstOrNull { it.peerId == peer && it.state != "archived" }

/**
 * HTTP API 模式（M1 只读管理接口 + 手动触发提取）。
 * 端口 GOTO_API_PORT（默认 8718）。
 */
fun runApi(dataDir: String) = runBlocking {
    val assembly = Assembly(dataDir)
    assembly.startupMaintenance()
    val port = System.getenv("GOTO_API_PORT")?.toIntOrNull() ?: assembly.appConfig.apiPort
    goto.server.api.startApiServer(assembly.engine, assembly.messageStore, port, entityStore = assembly.entityStore)
}
