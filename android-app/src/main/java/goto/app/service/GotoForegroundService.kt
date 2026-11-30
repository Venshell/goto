package goto.app.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import goto.app.AppContainer
import kotlinx.coroutines.launch

/**
 * goto 内嵌前台服务（M3-CONTRACT M3-A）。
 *
 * 职责：
 * - 常驻通知（channel "goto"，dataSync type，targetSdk 34+ 运行时传 type）；
 * - 启动 iLink adapter 收消息循环（dataDir = <filesDir>/goto/ilink）；
 * - 内嵌 Assembly/HTTP 服务：当前被 JDBC-only 存储层阻断（见 AppContainer 注释），
 *   恢复后在此挂接 Assembly 启动 + runApi 等价逻辑。
 *
 * 运行时授权：POST_NOTIFICATIONS 由 MainActivity 骨架请求；未授权时前台服务仍运行，
 * 仅通知展示受限。
 */
class GotoForegroundService : Service() {

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        createChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startInForeground()

        val adapter = AppContainer.ilinkAdapter(applicationContext)
        AppContainer.serviceScope.launch {
            runCatching {
                adapter.start(AppContainer.inboundListener())
            }.onFailure { e ->
                println("[goto-service] adapter.start failed: ${e.message}")
            }
        }

        // START_STICKY：进程被杀后系统尝试重建服务（单人自用，凭据落盘可无缝续跑）
        return START_STICKY
    }

    override fun onDestroy() {
        AppContainer.shutdown()
        super.onDestroy()
    }

    private fun startInForeground() {
        val notification: Notification = Notification.Builder(this, CHANNEL_ID)
            .setContentTitle("goto 运行中")
            .setContentText("内嵌服务与 iLink 渠道已启动")
            // 占位图标（M3-B 换 app 资源图标）
            .setSmallIcon(android.R.drawable.stat_notify_sync)
            .setOngoing(true)
            .build()

        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun createChannel() {
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val channel = NotificationChannel(
            CHANNEL_ID,
            "goto 常驻服务",
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            description = "内嵌 goto 服务与 iLink 渠道连接状态"
            setShowBadge(false)
        }
        manager.createNotificationChannel(channel)
    }

    companion object {
        const val CHANNEL_ID = "goto"
        const val NOTIFICATION_ID = 1

        fun start(context: Context) {
            context.startForegroundService(Intent(context, GotoForegroundService::class.java))
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, GotoForegroundService::class.java))
        }
    }
}
