package goto.channel.ilink.poll

import co.touchlab.kermit.Logger
import goto.channel.ilink.protocol.GetUpdatesResp
import goto.channel.ilink.protocol.IlinkEndpoints
import goto.channel.ilink.protocol.WeixinMessage
import goto.channel.ilink.store.UpdatesBufStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive

/**
 * §2.6 getupdates 长轮询循环（对齐 `monitor/monitor.js`，协程实现）。
 *
 * 循环语义（事实逐条对齐）：
 * - 启动：buf 从 [UpdatesBufStore] 恢复（空则从 "" 起始）。
 * - 客户端超时 → [getUpdates] 的实现（IlinkEndpoints.getUpdates）已转为空响应
 *   （ret=0、msgs=[]、buf 不变）→ 本循环按成功继续，不退避。
 * - `longpolling_timeout_ms > 0` → 采纳为下一轮客户端超时（服务端自适应）。
 * - `ret/errcode == -14` → [SessionPauseGuard.pause] 暂停全部收发 1h、计数清零，
 *   睡满剩余时长后继续轮询（无 token 刷新 API，唯一策略）。
 * - 其他 API 错误 → 失败计数 +1；<3 次 sleep 2s；≥3 次 sleep 30s 并计数清零。
 * - 网络异常 → 同失败计数退避（错误分类仅日志）。
 * - 成功：buf 非空时**先持久化**（崩溃安全点）再逐条进消息管线。
 * - 外部取消：协程取消贯穿 delay 与在途请求（IlinkHttp 透传 CancellationException）。
 *
 * 可测试性：[getUpdates] / [processMessage] 均为注入的挂起 lambda，
 * [SessionPauseGuard] 时钟可注入 → 测试用 runTest 虚拟时间验证退避节奏。
 *
 * @param getUpdates 执行一次长轮询（实现方负责"客户端超时→空响应"归一）
 * @param processMessage 单条消息处理器（装配层接 InboundPipeline + listener）
 * @param onPauseChange 暂停窗口变化回调（null = 未暂停；adapter 上报 ChannelStatus）
 * @param onError 错误回调（adapter 写 lastError）
 */
class UpdatesPoller(
    private val getUpdates: suspend (buf: String, timeoutMs: Long) -> GetUpdatesResp,
    private val processMessage: suspend (WeixinMessage) -> Unit,
    private val bufStore: UpdatesBufStore,
    private val pauseGuard: SessionPauseGuard,
    private val defaultTimeoutMs: Long = IlinkEndpoints.DEFAULT_LONG_POLL_TIMEOUT_MS,
    private val onPauseChange: (pausedUntilMs: Long?) -> Unit = {},
    private val onError: (message: String) -> Unit = {},
) {
    private val logger = Logger.withTag("ilink")

    /** 运行直到协程被取消（adapter stop() 的外部 abort 语义）。 */
    suspend fun run() {
        var buf = bufStore.load() ?: ""
        if (buf.isNotEmpty()) {
            logger.i { "resuming from previous get_updates_buf (${buf.length} bytes)" }
        } else {
            logger.i { "no previous get_updates_buf, starting fresh" }
        }
        var nextTimeoutMs = defaultTimeoutMs
        var consecutiveFailures = 0

        while (currentCoroutineContext().isActive) {
            // 暂停窗口守卫：-14 后回到循环顶，若仍在窗口内先睡到到期再继续轮询
            val pauseRemaining = pauseGuard.remainingMs()
            if (pauseRemaining > 0) {
                onPauseChange(pauseGuard.pausedUntilMs())
                logger.d { "session paused, sleeping ${pauseRemaining}ms before next poll" }
                delay(pauseRemaining)
                continue
            }
            onPauseChange(null)
            try {
                val resp = getUpdates(buf, nextTimeoutMs)
                // 服务端建议的下轮超时（>0 采纳；monitor.js 事实）
                resp.longpolling_timeout_ms?.takeIf { it > 0 }?.let { nextTimeoutMs = it }

                val code = resp.effectiveErrorCode
                if (code != 0) {
                    // monitor.js：ret 与 errcode 两字段独立检查 STALE_TOKEN_ERRCODE
                    val isStale = resp.ret == SessionPauseGuard.STALE_TOKEN_ERRCODE ||
                        resp.errcode == SessionPauseGuard.STALE_TOKEN_ERRCODE
                    if (isStale) {
                        // -14：暂停全部收发 1h（session-guard.js）；失败计数清零。
                        // 不在此处 sleep —— 循环顶部统一按 remainingMs() 睡到到期，避免双重等待。
                        pauseGuard.pause()
                        consecutiveFailures = 0
                        val m = "getUpdates ret/errcode=-14: bot token stale, pausing all requests " +
                            "for ${SessionPauseGuard.SESSION_PAUSE_DURATION_MS / 60_000} min"
                        logger.e { m }
                        onError(m)
                        continue
                    }
                    consecutiveFailures++
                    val m = "getUpdates failed: ret=${resp.ret} errcode=${resp.errcode} " +
                        "errmsg=${resp.errmsg ?: ""} ($consecutiveFailures/$MAX_CONSECUTIVE_FAILURES)"
                    logger.e { m }
                    onError(m)
                    consecutiveFailures = backoff(consecutiveFailures)
                    continue
                }

                consecutiveFailures = 0
                // 崩溃安全点：buf 持久化先于消息处理（§2.6 成功分支）
                if (resp.get_updates_buf.isNotEmpty()) {
                    bufStore.save(resp.get_updates_buf)
                    buf = resp.get_updates_buf
                    logger.d { "get_updates_buf persisted (${buf.length} bytes)" }
                }
                for (msg in resp.msgs) {
                    if (!currentCoroutineContext().isActive) return
                    processMessage(msg)
                }
            } catch (e: CancellationException) {
                // 外部 abort：取消在途长轮询并退出（不记为失败）
                throw e
            } catch (e: Throwable) {
                consecutiveFailures++
                val m = "getUpdates error ($consecutiveFailures/$MAX_CONSECUTIVE_FAILURES): " +
                    "${e.message ?: e::class.simpleName}"
                logger.e { "$m type=${e::class.simpleName}" }
                onError(m)
                consecutiveFailures = backoff(consecutiveFailures)
            }
        }
        logger.i { "poller loop ended" }
    }

    /**
     * 退避策略（monitor.js）：失败 1..2 次 → 2s；第 3 次 → 30s 且计数清零。
     * @return 新的失败计数
     */
    private suspend fun backoff(consecutiveFailures: Int): Int {
        return if (consecutiveFailures >= MAX_CONSECUTIVE_FAILURES) {
            logger.w { "$MAX_CONSECUTIVE_FAILURES consecutive failures, backing off ${BACKOFF_DELAY_MS / 1000}s" }
            delay(BACKOFF_DELAY_MS)
            0
        } else {
            delay(RETRY_DELAY_MS)
            consecutiveFailures
        }
    }

    companion object {
        /** monitor.js `MAX_CONSECUTIVE_FAILURES`。 */
        const val MAX_CONSECUTIVE_FAILURES: Int = 3

        /** monitor.js `RETRY_DELAY_MS`。 */
        const val RETRY_DELAY_MS: Long = 2_000L

        /** monitor.js `BACKOFF_DELAY_MS`。 */
        const val BACKOFF_DELAY_MS: Long = 30_000L
    }
}
