package goto.app

import android.content.Context
import com.goto.memory.EmbeddedEngine
import com.goto.memory.llm.EmbeddingConfig
import com.goto.memory.llm.LlmConfig
import goto.app.data.ApiClient
import goto.app.data.Prefs
import goto.app.login.LoginController
import goto.channel.ContentPart
import goto.channel.InboundListener
import goto.channel.InboundMessage
import goto.channel.ilink.IlinkChannelAdapter
import goto.channel.ilink.IlinkConfig
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.io.File

/**
 * Application 级 DI 容器。
 *
 * 手机端双模式（Q4 双部署形态的 Android 侧）：
 * - **内嵌模式**：App 内启动 iLink adapter + 记忆引擎 + Ktor HTTP（127.0.0.1:8718）
 * - **远程模式**：只跑管理端 UI，连桌面/服务器上的 goto server
 *
 * 当前可运行面：
 * - iLink 渠道 adapter 在 Android 完整可用（channel-ilink commonMain + androidMain）
 * - QR 登录控制器（LoginController）驱动扫码
 * - 内嵌记忆引擎待 store 层 Android 化完成后在此组装
 */
object AppContainer {

    /** 服务生命周期 scope：onDestroy 时统一取消。 */
    val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** 管理端 HTTP 客户端单例（BaseUrl 随设置页变更）。 */
    @Volatile
    private var apiClient: ApiClient? = null

    fun apiClient(context: Context): ApiClient =
        apiClient ?: synchronized(this) {
            apiClient ?: ApiClient().also { apiClient = it }
        }

    /** 登录控制器单例（登录流程跨页面存活）。 */
    @Volatile
    private var loginController: LoginController? = null

    fun loginController(context: Context): LoginController =
        loginController ?: synchronized(this) {
            loginController ?: LoginController(context.applicationContext).also { loginController = it }
        }

    @Volatile
    private var adapter: IlinkChannelAdapter? = null

    /** iLink 数据根：<filesDir>/goto（凭据/游标/context token/媒体落盘）。 */
    fun ilinkDataDir(context: Context): String = File(context.filesDir, "goto").absolutePath

    /** 单例 adapter：QR 登录态落盘后 start 循环收消息。 */
    fun ilinkAdapter(context: Context): IlinkChannelAdapter =
        adapter ?: synchronized(this) {
            adapter ?: IlinkChannelAdapter(IlinkConfig(dataDir = ilinkDataDir(context)))
                .also { adapter = it }
        }

    /** 登录是否已完成（凭据存在即视为已登录）。 */
    fun hasCredential(context: Context): Boolean =
        File(ilinkDataDir(context), "credentials/ilink-account.json").isFile

    /** 入站消息处理器（内嵌模式由记忆引擎接管；未接线时仅记录日志）。 */
    @Volatile
    var inboundHandler: (suspend (InboundMessage) -> Unit)? = null

    // ---------- 内嵌记忆引擎（手机本地跑记忆，不再只当管理端） ----------

    /** 内嵌引擎单例。null = 未启动（配置不全或纯远程模式）。 */
    @Volatile
    private var embedded: EmbeddedEngine? = null

    /**
     * 按当前配置启动内嵌记忆引擎（幂等：已启动则直接返回）。
     *
     * 前提：LLM 配置完整（[AppSettings.canRunEmbedded]）。embedding 段可选——
     * 不配则检索降级为纯全文（MEMORY-DESIGN §7.2 L1），记忆写入照常。
     *
     * 存储层走 [AndroidDriverFactory]：向量是普通 BLOB 表 + 纯 Kotlin 余弦，
     * 全文按设备是否编译 fts5 自动选 FTS5 或 LIKE，**不再需要任何原生扩展**。
     */
    @Synchronized
    fun startEmbedded(context: Context): EmbeddedEngine? {
        embedded?.let { return it }
        val settings = Prefs.load(context)
        if (!settings.canRunEmbedded) {
            println("[goto-app] embedded engine skipped: LLM 未配置")
            return null
        }
        val engine = EmbeddedEngine.create(
            context = context.applicationContext,
            llm = LlmConfig(
                baseUrl = settings.llm.baseUrl,
                apiKey = settings.llm.apiKey,
                model = settings.llm.model,
            ),
            // embedding 段未配置 → null（L1 降级，仅全文检索）
            embedding = if (settings.embedding.enabled) {
                EmbeddingConfig(
                    baseUrl = settings.embedding.baseUrl,
                    apiKey = settings.embedding.apiKey,
                    model = settings.embedding.model,
                    dim = settings.embedding.dim,
                )
            } else {
                null
            },
        )
        embedded = engine
        return engine
    }

    /** 当前内嵌引擎（未启动为 null）。 */
    fun embeddedEngine(): EmbeddedEngine? = embedded

    /**
     * 把 iLink 入站消息接到内嵌引擎：落库（原始记录层）。
     *
     * 说明：完整的「检索注入 → LLM 编排 → 回复」由 gateway 的 ChatOrchestrator 承担，
     * 这里只做记忆核心的落库接线，保证手机上消息能进库、可被提取管线消费。
     */
    fun wireInboundToEmbedded(context: Context) {
        val engine = startEmbedded(context) ?: return
        inboundHandler = { msg ->
            runCatching {
                val peer = com.goto.memory.model.CorePeerId(msg.peerId.value)
                val now = System.currentTimeMillis()
                // 只落文本部分（媒体部件由渠道层下载，记忆核心只消费文本）
                val text = msg.parts.filterIsInstance<ContentPart.Text>()
                    .joinToString("\n") { it.text }
                    .ifBlank { null }
                if (text != null) {
                    engine.messageStore.ensurePeer(peer, msg.peerId.value, isSelf = false, now)
                    val session = engine.messageStore.getOrCreateSession(peer, now)
                    engine.messageStore.appendMessage(
                        com.goto.memory.model.ChatMessage(
                            id = com.goto.memory.model.MessageId(com.goto.memory.model.newUlid()),
                            sessionId = session,
                            peerId = peer,
                            direction = "inbound",
                            msgType = "text",
                            content = text,
                            ts = msg.timestampMs ?: now,
                        ),
                        rawJson = null,
                    )
                }
            }.onFailure { e ->
                println("[goto-app] inbound persist failed: ${e.message}")
            }
        }
    }

    fun inboundListener(): InboundListener = InboundListener { msg ->
        val handler = inboundHandler
        if (handler != null) {
            handler(msg)
        } else {
            println("[goto-app] inbound from ${msg.peerId.value} (no handler wired)")
        }
    }

    /** 发起 QR 登录（协程在给定 scope 内跑，结果推给 LoginController）。 */
    fun launchLoginOn(scope: CoroutineScope, context: Context, controller: LoginController) {
        scope.launch {
            val adapter = ilinkAdapter(context)
            runCatching {
                val account = adapter.login(controller.buildFlow())
                if (account != null) {
                    controller.onSuccess(account.accountId, account.ownerPeerId?.value)
                } else {
                    // ALREADY_BOUND / TIMEOUT 等：凭据存在即算可用
                    if (hasCredential(context)) {
                        controller.onSuccess("（已登录）", null)
                    } else {
                        controller.onFailure("未获得凭据")
                    }
                }
            }.onFailure { e ->
                controller.onFailure(e.message ?: e.javaClass.simpleName)
            }
        }
    }

    /** 服务停止：取消收消息循环并优雅 stop。 */
    fun shutdown() {
        val a = adapter
        adapter = null
        embedded?.close()
        embedded = null
        serviceScope.launch {
            runCatching { a?.stop() }
        }
    }
}
