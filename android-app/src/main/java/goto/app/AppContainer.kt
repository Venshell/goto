package goto.app

import android.content.Context
import goto.app.data.ApiClient
import goto.channel.InboundListener
import goto.channel.ilink.IlinkChannelAdapter
import goto.channel.ilink.IlinkConfig
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.io.File

/**
 * Application 级 DI 容器（M3-CONTRACT M3-A；M3-B 追加 ApiClient）。
 *
 * 当前可运行面：iLink 渠道 adapter（channel-ilink 的 commonMain 在 android 变体完整可用）。
 * 内嵌 Assembly（server jvmMain）当前被 JDBC-only 存储层阻断（sqlite-jdbc 无 Android native，
 * 见 server/build.gradle.kts 注释）——恢复路径：存储层换 Android 原生 SQLite 后在此组装
 * Assembly 并启动内嵌 HTTP 服务（BaseUrl 127.0.0.1:8718）。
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

    @Volatile
    private var adapter: IlinkChannelAdapter? = null

    /** iLink 数据根：<filesDir>/goto/ilink（凭据/游标/context token/媒体落盘）。 */
    fun ilinkDataDir(context: Context): String =
        File(File(context.filesDir, "goto"), "ilink").absolutePath

    /** 单例 adapter：QR 登录态落盘后 start 循环收消息。 */
    fun ilinkAdapter(context: Context): IlinkChannelAdapter =
        adapter ?: synchronized(this) {
            adapter ?: IlinkChannelAdapter(IlinkConfig(dataDir = ilinkDataDir(context)))
                .also { adapter = it }
        }

    /** 入站桩：M3 内嵌恢复后由 orchestrator 接管（EchoBot 同构）。 */
    fun inboundListener(): InboundListener = InboundListener { msg ->
        println("[goto-app] inbound from ${msg.peerId.value}, parts=${msg.parts.size}")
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
