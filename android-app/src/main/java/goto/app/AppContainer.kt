package goto.app

import android.content.Context
import goto.app.data.ApiClient
import goto.app.login.LoginController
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
        serviceScope.launch {
            runCatching { a?.stop() }
        }
    }
}
