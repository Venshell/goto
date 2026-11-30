package goto.channel.ilink.poll

import goto.channel.ilink.media.MediaStorageTest
import goto.channel.ilink.protocol.GetUpdatesResp
import goto.channel.ilink.protocol.WeixinMessage
import goto.channel.ilink.store.UpdatesBufStore
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * §3.4 长轮询循环测试行：退避节奏（2s/30s）、-14 暂停 1h、buf 持久化时机、
 * longpolling_timeout_ms 采纳、客户端超时=空响应、外部取消。
 *
 * IlinkHttp/Endpoints 层以 lambda mock；时间用 kotlinx-coroutines-test 虚拟时间。
 * SessionPauseGuard 的时钟注入 `testScheduler.currentTime` —— 与 runTest 虚拟时间
 * 同一时间轴：poller 内部 delay 推进虚拟时间后，guard 的 remainingMs() 随之到期。
 *
 * 挂起模型（对断言很关键）：
 * - 成功路径无挂起点 → 一个 task 连续执行多轮，直到 mock 脚本耗尽后的「在途长轮询」
 *   （挂起的 CompletableDeferred.await）才停住；
 * - 退避/暂停的 delay 是调度器任务，必须 advanceTimeBy + runCurrent 推进。
 */
@OptIn(ExperimentalCoroutinesApi::class)
class UpdatesPollerTest {

    /** 可编程 getUpdates mock：按脚本返回；脚本耗尽后挂起（模拟在途长轮询）。 */
    private class FakeGetUpdates {
        val calls = mutableListOf<Pair<String, Long>>() // buf to timeoutMs
        private val script = ArrayDeque<suspend () -> GetUpdatesResp>()

        /** 脚本耗尽时挂起的续体；release() 可唤醒（模拟服务端迟到响应）。 */
        var pending: CompletableDeferred<GetUpdatesResp>? = null
            private set

        fun enqueue(resp: GetUpdatesResp) = script.add { resp }
        fun enqueueError(e: Throwable) = script.add { throw e }

        /** 唤醒挂起的在途请求（返回空响应、buf 不变）。 */
        fun release() {
            pending?.complete(GetUpdatesResp(get_updates_buf = calls.lastOrNull()?.first ?: ""))
        }

        suspend fun call(buf: String, timeoutMs: Long): GetUpdatesResp {
            calls.add(buf to timeoutMs)
            val step = script.removeFirstOrNull()
            if (step != null) return step()
            val d = CompletableDeferred<GetUpdatesResp>()
            pending = d
            return d.await()
        }
    }

    private fun resp(
        ret: Int = 0,
        errcode: Int? = null,
        errmsg: String? = null,
        msgs: List<WeixinMessage> = emptyList(),
        buf: String = "",
        longpollingTimeoutMs: Long? = null,
    ) = GetUpdatesResp(
        ret = ret,
        errcode = errcode,
        errmsg = errmsg,
        msgs = msgs,
        get_updates_buf = buf,
        longpolling_timeout_ms = longpollingTimeoutMs,
    )

    /** TestScope 内构造与虚拟时间同轴的 guard。 */
    private fun TestScope.virtualPauseGuard(): SessionPauseGuard =
        SessionPauseGuard({ testScheduler.currentTime })

    // ------------------------------------------------------------------
    // 1. 成功：buf 持久化 + longpolling_timeout_ms 采纳 + 消息逐条进管线
    // ------------------------------------------------------------------

    @Test
    fun `success - persists buf before pipeline and adopts server timeout`() = runTest {
        val bufStore = UpdatesBufStore(MediaStorageTest.tempDir())
        val fake = FakeGetUpdates()
        fake.enqueue(resp(buf = "BUF-1", longpollingTimeoutMs = 20_000, msgs = listOf(WeixinMessage(message_id = "1"))))
        fake.enqueue(resp(buf = "")) // 第二轮空 buf：游标不变，最终落盘仍为 BUF-1
        val processed = mutableListOf<String>()

        val poller = UpdatesPoller(
            getUpdates = { buf, timeout -> fake.call(buf, timeout) },
            processMessage = { processed.add(it.message_id ?: "") },
            bufStore = bufStore,
            pauseGuard = virtualPauseGuard(),
        )
        val job = launch { poller.run() }
        // 成功路径无挂起点：call1 成功 → 处理 → call2 连续执行，call3 在途挂起
        runCurrent()

        assertEquals(3, fake.calls.size, "call1、call2 连续执行，call3 在途")
        assertEquals("BUF-1" to 20_000L, fake.calls[1], "longpolling_timeout_ms 采纳为下轮超时")
        assertEquals("BUF-1", bufStore.load(), "buf 持久化先于消息处理（call2 空 buf 不覆盖）")
        assertEquals(listOf("1"), processed)
        job.cancel()
    }

    @Test
    fun `success - resumes buf from store and dispatches messages in order`() = runTest {
        val bufStore = UpdatesBufStore(MediaStorageTest.tempDir())
        bufStore.save("SAVED-CURSOR")
        val fake = FakeGetUpdates()
        fake.enqueue(
            resp(
                msgs = listOf(
                    WeixinMessage(message_id = "1"),
                    WeixinMessage(message_id = "2"),
                    WeixinMessage(message_id = "3"),
                ),
                buf = "NEW",
            ),
        )
        val processed = mutableListOf<String>()

        val poller = UpdatesPoller(
            getUpdates = { buf, t -> fake.call(buf, t) },
            processMessage = { processed.add(it.message_id ?: "") },
            bufStore = bufStore,
            pauseGuard = virtualPauseGuard(),
        )
        val job = launch { poller.run() }
        runCurrent()

        assertEquals("SAVED-CURSOR", fake.calls[0].first, "启动时从 store 恢复游标")
        assertEquals(listOf("1", "2", "3"), processed)
        assertEquals("NEW", bufStore.load())
        assertEquals("NEW", fake.calls[1].first, "下一轮使用新游标")
        job.cancel()
    }

    // ------------------------------------------------------------------
    // 2. 失败退避：2s × 2 → 第 3 次 30s 且计数清零（API 错误与网络异常共用计数）
    // ------------------------------------------------------------------

    @Test
    fun `backoff - api errors 2s twice then 30s and reset`() = runTest {
        val fake = FakeGetUpdates()
        val bufStore = UpdatesBufStore(MediaStorageTest.tempDir())
        fake.enqueue(resp(ret = 5, errmsg = "boom")) // #1 → 2s
        fake.enqueue(resp(errcode = 7, errmsg = "boom")) // #2 → 2s
        fake.enqueue(resp(ret = 9, errmsg = "boom")) // #3 → 30s（计数清零）
        fake.enqueue(resp(buf = "OK"))
        val poller = UpdatesPoller(
            getUpdates = { buf, t -> fake.call(buf, t) },
            processMessage = {},
            bufStore = bufStore,
            pauseGuard = virtualPauseGuard(),
        )
        val job = launch { poller.run() }
        runCurrent()
        assertEquals(1, fake.calls.size, "首轮失败后进入 2s 退避")

        testScheduler.advanceTimeBy(34_000L) // 2s + 2s + 30s 全部退避
        runCurrent()

        assertEquals(5, fake.calls.size, "3 次失败 + 1 次成功 + 1 次在途")
        assertEquals(34_000L, testScheduler.currentTime, "虚拟时间累计 = 2s + 2s + 30s")
        assertEquals("OK", fake.calls[4].first, "第 4 轮成功后计数清零，第 5 轮立即发起")
        assertEquals("OK", bufStore.load())
        job.cancel()
    }

    @Test
    fun `backoff - network errors share the same counter`() = runTest {
        val fake = FakeGetUpdates()
        fake.enqueueError(RuntimeException("dns down")) // #1 → 2s
        fake.enqueueError(RuntimeException("tcp reset")) // #2 → 2s
        fake.enqueueError(RuntimeException("tls fail")) // #3 → 30s
        fake.enqueue(resp(buf = "OK"))
        val poller = UpdatesPoller(
            getUpdates = { buf, t -> fake.call(buf, t) },
            processMessage = {},
            bufStore = UpdatesBufStore(MediaStorageTest.tempDir()),
            pauseGuard = virtualPauseGuard(),
        )
        val job = launch { poller.run() }
        runCurrent()
        assertEquals(1, fake.calls.size)

        testScheduler.advanceTimeBy(34_000L)
        runCurrent()

        assertEquals(5, fake.calls.size)
        assertEquals(34_000L, testScheduler.currentTime)
        job.cancel()
    }

    // ------------------------------------------------------------------
    // 3. -14：暂停 1h（SessionPauseGuard），期间不轮询，到期自动恢复
    // ------------------------------------------------------------------

    @Test
    fun `stale token -14 via errcode - pauses 1h then resumes`() = runTest {
        val bufStore = UpdatesBufStore(MediaStorageTest.tempDir())
        val fake = FakeGetUpdates()
        fake.enqueue(resp(errcode = -14))
        fake.enqueue(resp(buf = "AFTER-PAUSE"))
        val pauseGuard = virtualPauseGuard()
        var reportedPause: Long? = null
        val poller = UpdatesPoller(
            getUpdates = { buf, t -> fake.call(buf, t) },
            processMessage = {},
            bufStore = bufStore,
            pauseGuard = pauseGuard,
            onPauseChange = { if (it != null) reportedPause = it },
        )
        val job = launch { poller.run() }
        runCurrent()

        assertEquals(1, fake.calls.size, "-14 后暂停，暂停期间不轮询")
        assertEquals(
            SessionPauseGuard.SESSION_PAUSE_DURATION_MS,
            reportedPause,
            "onPauseChange 上报 pausedUntilMs（t=0 触发 → 到期 1h）",
        )
        assertTrue(pauseGuard.isPaused())

        // 虚拟时间推进 1h：循环顶部的 delay(remaining) 到期 → 恢复轮询
        testScheduler.advanceTimeBy(3_600_000L)
        runCurrent()

        assertEquals(3, fake.calls.size, "恢复后 1 次成功 + 1 次在途")
        assertEquals("", fake.calls[1].first, "-14 响应 buf 为空 → 游标不变")
        assertEquals("AFTER-PAUSE", fake.calls[2].first, "第 3 轮使用恢复后的新游标")
        assertEquals("AFTER-PAUSE", bufStore.load())
        assertFalse(pauseGuard.isPaused(), "恢复后 guard 已过期")
        assertEquals(3_600_000L, testScheduler.currentTime, "暂停窗口 = 1h 虚拟时间")
        job.cancel()
    }

    @Test
    fun `stale token -14 via ret field also triggers pause`() = runTest {
        val fake = FakeGetUpdates()
        fake.enqueue(resp(ret = -14)) // monitor.js：ret 与 errcode 双字段独立检查
        fake.enqueue(resp(buf = "OK"))
        val pauseGuard = virtualPauseGuard()
        val poller = UpdatesPoller(
            getUpdates = { buf, t -> fake.call(buf, t) },
            processMessage = {},
            bufStore = UpdatesBufStore(MediaStorageTest.tempDir()),
            pauseGuard = pauseGuard,
        )
        val job = launch { poller.run() }
        runCurrent()
        assertEquals(1, fake.calls.size)
        assertTrue(pauseGuard.isPaused())

        testScheduler.advanceTimeBy(3_600_000L)
        runCurrent()

        assertEquals(3, fake.calls.size)
        assertEquals(3_600_000L, testScheduler.currentTime, "-14 暂停窗口 = 1h（计数清零，无退避叠加）")
        job.cancel()
    }

    // ------------------------------------------------------------------
    // 4. 客户端超时归一为空响应：不退避、buf 不变、时间不推进
    // ------------------------------------------------------------------

    @Test
    fun `client timeout - normalized empty response continues without backoff`() = runTest {
        val bufStore = UpdatesBufStore(MediaStorageTest.tempDir())
        bufStore.save("KEEP")
        val fake = FakeGetUpdates()
        // endpoints.getUpdates 语义：客户端超时 → GetUpdatesResp(get_updates_buf = 原 buf)
        fake.enqueue(resp(buf = "KEEP"))
        val poller = UpdatesPoller(
            getUpdates = { buf, t -> fake.call(buf, t) },
            processMessage = {},
            bufStore = bufStore,
            pauseGuard = virtualPauseGuard(),
        )
        val job = launch { poller.run() }
        runCurrent()

        assertEquals(2, fake.calls.size, "空响应按成功继续，立即发起下一轮（在途挂起）")
        assertEquals(0L, testScheduler.currentTime, "无退避 sleep")
        assertEquals("KEEP", fake.calls[1].first, "buf 不变")
        assertEquals("KEEP", bufStore.load())
        job.cancel()
    }

    // ------------------------------------------------------------------
    // 5. 外部取消：循环退出（stop 语义）
    // ------------------------------------------------------------------

    @Test
    fun `external cancel - loop exits promptly`() = runTest {
        val fake = FakeGetUpdates()
        fake.enqueue(resp(buf = "B1"))
        val poller = UpdatesPoller(
            getUpdates = { buf, t -> fake.call(buf, t) },
            processMessage = {},
            bufStore = UpdatesBufStore(MediaStorageTest.tempDir()),
            pauseGuard = virtualPauseGuard(),
        )
        val job = launch { poller.run() }
        runCurrent()
        assertEquals(2, fake.calls.size, "call1 成功 + call2 在途")
        fake.release() // 唤醒挂起的在途请求
        runCurrent()
        assertEquals(3, fake.calls.size, "唤醒后又发起下一轮")
        job.cancel()
        assertTrue(job.isCancelled)
    }
}
