package goto.channel.ilink.poll

import co.touchlab.kermit.Logger
import kotlin.math.ceil

/**
 * -14 暂停状态守卫（对齐 `api/session-guard.js`）。
 *
 * 事实（CHANNEL-DESIGN §2.6）：服务端返回 errcode/ret == -14 表示 bot token 过期，
 * 上游没有刷新/重登 API，唯一策略是暂停**全部**收发请求 1 小时
 * （`SESSION_PAUSE_DURATION_MS = 60 * 60 * 1000`），到期自动恢复。
 *
 * 线程安全：单账号单循环协程 + send 并发调用，用锁保护。
 *
 * @param nowMs 毫秒时钟注入（commonMain 无平台 API；生产用 { System.currentTimeMillis() }，
 *              测试注入假时钟做虚拟时间推进）
 */
class SessionPauseGuard(
    private val nowMs: () -> Long = { System.currentTimeMillis() },
) {
    private val logger = Logger.withTag("ilink")

    @Volatile
    private var pausedUntil: Long = 0L

    /**
     * -14 触发：暂停 [durationMs]（默认 1h）。
     * 重复触发会延长暂停（与上游 pauseSession 一致：直接覆盖为 now + duration）。
     * 返回暂停到期时间戳。
     */
    fun pause(durationMs: Long = SESSION_PAUSE_DURATION_MS): Long {
        val until = nowMs() + durationMs
        pausedUntil = until
        logger.w {
            "session-guard: paused until=$until (${ceil(durationMs / 60_000.0).toInt()} min, errcode -14)"
        }
        return until
    }

    /** 当前是否处于暂停窗口内（到期自动失效）。 */
    fun isPaused(): Boolean = remainingMs() > 0

    /**
     * 剩余暂停毫秒数（未暂停返回 0）。到期后惰性清除。
     */
    fun remainingMs(): Long {
        val until = pausedUntil
        if (until == 0L) return 0L
        val remaining = until - nowMs()
        if (remaining <= 0) {
            pausedUntil = 0L
            return 0L
        }
        return remaining
    }

    /** 暂停到期时间戳（未暂停返回 null，上报 ChannelStatus.pausedUntilMs 用）。 */
    fun pausedUntilMs(): Long? = if (isPaused()) pausedUntil else null

    /**
     * 暂停期间调用抛 [SessionPausedException]（send 前必须 assert，
     * 对齐上游 channel.js `sendWeixinOutbound` 的 assertSessionActive）。
     */
    fun assertActive() {
        val remaining = remainingMs()
        if (remaining > 0) {
            throw SessionPausedException(remaining)
        }
    }

    /** 仅供测试重置。 */
    fun resetForTest() {
        pausedUntil = 0L
    }

    companion object {
        /** session-guard.js `SESSION_PAUSE_DURATION_MS`。 */
        const val SESSION_PAUSE_DURATION_MS: Long = 60 * 60 * 1000L

        /** session-guard.js `STALE_TOKEN_ERRCODE`。 */
        const val STALE_TOKEN_ERRCODE: Int = -14
    }
}

/** -14 暂停期间发起请求。send 会包装为 ChannelException(TOKEN_STALE) 上抛。 */
class SessionPausedException(val remainingMs: Long) :
    Exception("session paused (errcode -14), ${ceil(remainingMs / 60_000.0).toInt()} min remaining")
