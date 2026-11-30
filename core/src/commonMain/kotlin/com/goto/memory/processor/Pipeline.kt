package com.goto.memory.processor

import co.touchlab.kermit.Logger
import com.goto.memory.model.ConsolidationReport
import com.goto.memory.model.CorePeerId
import com.goto.memory.model.MessageBatch
import com.goto.memory.model.SessionId
import com.goto.memory.store.ports.MessageStore
import com.goto.memory.store.ports.RuntimeMetaPort
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * 触发器编排（MEMORY-DESIGN §3.5；DESIGN §5 ingestSessionClosed）。
 * 依赖 S 实现者的 `store.ports`（已落地，直接引用）。
 *
 * 三类触发器：
 * - **T1 会话关闭（主路径）**：gateway 在 active→warm 迁移时调用 [ingestSessionClosed]；
 * - **T2 定时兜底**：[runSweep]（宿主以 60s 周期调用）扫描 active 且静默超 warm_gap 的会话；
 * - **T3 手动**：[triggerManual]（REST POST /api/sessions/{id}/extract，force=忽略游标全量重提）。
 *
 * 幂等游标：sessions.extracted_upto_ts。入口无新消息即 no-op；**失败不推进游标**，
 * 由 T2 自动重试；同一会话连续 [FAILURE_THRESHOLD] 次失败标记 needs_attention
 * （schema_meta，经 [RuntimeMetaPort]）并停止自动重试。
 *
 * 并发：同 peer 串行（保证 consolidation 读到一致候选集），跨 peer 并行。
 */
class Pipeline(
    private val messageStore: MessageStore,
    private val extraction: ExtractionStage,
    private val consolidation: ConsolidationStage,
    private val runtimeMeta: RuntimeMetaPort,
    /** warm_gap（默认 5min，Q11）；T2 扫描口径与 gateway 状态机一致。 */
    private val warmGapMs: Long = 5 * 60 * 1000,
    /** 单次 T2 扫描兜底会话上限。 */
    private val sweepBatchSize: Int = 10,
) {

    private val logger = Logger.withTag("memory")

    /** 注册表锁：保护 peerMutexes。 */
    private val peerRegistryMutex = Mutex()

    /** 同 peer 串行锁（惰性建锁，按 peerId 维度）。 */
    private val peerMutexes = HashMap<String, Mutex>()

    private suspend fun mutexFor(peerId: CorePeerId): Mutex =
        peerRegistryMutex.withLock { peerMutexes.getOrPut(peerId.value) { Mutex() } }

    // ————— T1：会话关闭（主路径） —————

    /** gateway 在 active→warm 迁移时调用。无新消息 no-op；失败不推进游标。 */
    suspend fun ingestSessionClosed(sessionId: SessionId) {
        runForSession(sessionId, source = "T1_session_closed", overrideAfterTs = null)
    }

    // ————— T2：定时兜底 —————

    /**
     * 定时兜底扫描（宿主定时器 60s 周期调用）：
     * 扫 `state='active' AND last_msg_at < now − warm_gap` 的会话逐个触发。
     * 单会话失败不影响其余；本轮已因连续失败 needs_attention 的会话跳过。
     */
    suspend fun runSweep(now: Long = System.currentTimeMillis()) {
        val candidates = try {
            messageStore.findExpiredActiveSessions(now, warmGapMs)
        } catch (e: Exception) {
            logger.w("memory T2 兜底扫描失败：${e.message}")
            return
        }
        for (session in candidates.take(sweepBatchSize)) {
            if (isNeedsAttention(session.id)) {
                logger.w("memory 会话 ${session.id.value} 连续失败已达阈值（needs_attention），T2 跳过")
                continue
            }
            try {
                runForSession(session.id, source = "T2_sweep", overrideAfterTs = null)
            } catch (e: Exception) {
                // runForSession 内部已计数告警；此处隔离异常防止中断本轮扫描
                logger.w("memory T2 兜底处理会话 ${session.id.value} 异常：${e.message}")
            }
        }
    }

    // ————— T3：手动触发 —————

    /**
     * 手动触发（REST/管理端）。force=true 时忽略游标、从会话起点全量重提
     * （调试/补跑；重复内容由 consolidation 判重兜底）。游标仍按单调规则推进。
     */
    suspend fun triggerManual(sessionId: SessionId, force: Boolean = false) {
        runForSession(sessionId, source = "T3_manual", overrideAfterTs = if (force) 0L else null)
    }

    // ————— 核心执行 —————

    /**
     * 单会话提取全流程（同 peer 串行）：
     * 读游标 → 组装增量批次 → 提取 → 整理 → 推进游标。
     *
     * 失败路径：任何异常均**不推进游标**，失败计数 +1（连续 [FAILURE_THRESHOLD] 次
     * 标记 needs_attention）；成功则失败计数清零。
     *
     * @param overrideAfterTs 非 null 时忽略游标从该值起读（T3 force）
     */
    private suspend fun runForSession(
        sessionId: SessionId,
        source: String,
        overrideAfterTs: Long?,
    ): List<ConsolidationReport> {
        val session = try {
            messageStore.getSession(sessionId)
        } catch (e: Exception) {
            recordFailure(sessionId, "读取会话失败: ${e.message}")
            return emptyList()
        }
        if (session == null) {
            logger.w("memory 会话 ${sessionId.value} 不存在（$source）")
            return emptyList()
        }
        return mutexFor(session.peerId).withLock {
            runLocked(sessionId, session, source, overrideAfterTs)
        }
    }

    /** 持有 peer 锁后的执行体。 */
    private suspend fun runLocked(
        sessionId: SessionId,
        session: MessageStore.SessionInfo,
        source: String,
        overrideAfterTs: Long?,
    ): List<ConsolidationReport> {
        // 读游标：增量下界（游标 NULL = 从未提取 → 从 0 起）
        val afterTs = overrideAfterTs ?: session.extractedUptoTs ?: 0L
        val now = System.currentTimeMillis()
        val uptoTs = maxOf(session.lastMsgAt, afterTs)

        // 组装增量批次。S 的 getMessages 为闭区间 [fromTs, uptoTs]，
        // 此处按游标语义（半开 (afterTs, uptoTs]）过滤下边界，防边界消息重复提取。
        val messages = try {
            messageStore.getMessages(sessionId, afterTs, uptoTs)
                .filter { overrideAfterTs != null || it.ts > afterTs }
        } catch (e: Exception) {
            recordFailure(sessionId, "读取消息失败: ${e.message}")
            return emptyList()
        }

        // 幂等：无新消息即 no-op（游标不推进）
        if (messages.isEmpty()) {
            logger.d("memory 会话 ${sessionId.value} 无新消息（游标=$afterTs），no-op（$source）")
            return emptyList()
        }

        val batch = MessageBatch(
            sessionId = sessionId,
            peerId = session.peerId,
            fromTs = afterTs,
            uptoTs = uptoTs,
            messages = messages,
            prevSummary = session.summary,
            // S 的 SessionInfo 不含 peers.display_name；null 时提示词回退「用户」
            peerDisplayName = null,
        )

        // 提取（PromptRunner 内部块级跳过+告警；失败块不阻断其余块）
        val outcome = try {
            extraction.processWithReport(batch)
        } catch (e: Exception) {
            recordFailure(sessionId, "提取阶段异常: ${e.message}")
            return emptyList()
        }
        if (outcome.failedChunkCount > 0) {
            logger.w(
                "memory 会话 ${sessionId.value} 本批 ${outcome.failedChunkCount} 个分块提取失败（已告警跳过，" +
                    "本批继续整理已成功部分）",
            )
        }

        // 整理 + 落库（M1 阈值分流；单事务在 MemoryStore.createMemory 内）
        val reports = try {
            consolidation.process(outcome.drafts, session.peerId, sessionId, now)
        } catch (e: Exception) {
            recordFailure(sessionId, "整理阶段异常: ${e.message}")
            return emptyList()
        }

        // 推进游标（§3.5 单事务；到此为止全部成功才推进；S 侧保证单调）
        try {
            messageStore.advanceExtractionCursor(sessionId, uptoTs, now)
        } catch (e: Exception) {
            // 落库已成功但游标推进失败：下轮重复提取由 consolidation 判重兜底
            logger.w("memory 会话 ${sessionId.value} 游标推进失败（记忆已落库，下轮判重兜底）：${e.message}")
            throw e
        }
        resetFailure(sessionId)
        logger.i(
            "memory 会话 ${sessionId.value} 提取完成（$source）：消息 ${messages.size} 条，" +
                "draft ${outcome.drafts.size} 条，落库动作 ${reports.size} 项，游标 → $uptoTs",
        )
        return reports
    }

    // ————— 失败计数 / needs_attention（schema_meta） —————

    private fun failKey(sessionId: SessionId) = "extract_fail_count:${sessionId.value}"
    private fun attentionKey(sessionId: SessionId) = "extract_needs_attention:${sessionId.value}"

    private suspend fun recordFailure(sessionId: SessionId, reason: String) {
        val count = (runtimeMeta.getLong(failKey(sessionId)) ?: 0).toInt() + 1
        runtimeMeta.putLong(failKey(sessionId), count.toLong())
        logger.w("memory 会话 ${sessionId.value} 提取失败（$count/$FAILURE_THRESHOLD）：$reason；游标不推进")
        if (count >= FAILURE_THRESHOLD) {
            runtimeMeta.putBool(attentionKey(sessionId), true)
            logger.w("memory 会话 ${sessionId.value} 连续 $count 次失败 → needs_attention（T2 不再自动重试）")
        }
    }

    private suspend fun resetFailure(sessionId: SessionId) {
        runtimeMeta.putLong(failKey(sessionId), 0)
        // needs_attention 一旦标记，M1 不自动清除——由管理端确认后手动清（fail-safe）
    }

    /** 会话是否已被标记 needs_attention。 */
    suspend fun isNeedsAttention(sessionId: SessionId): Boolean =
        runtimeMeta.getBool(attentionKey(sessionId))

    /** 管理端确认后清除 needs_attention（重置失败计数，恢复自动重试）。 */
    suspend fun clearNeedsAttention(sessionId: SessionId) {
        runtimeMeta.putBool(attentionKey(sessionId), false)
        runtimeMeta.putLong(failKey(sessionId), 0)
    }

    private companion object {
        /** 连续失败阈值（§3.5：连续 3 次失败标记 needs_attention）。 */
        const val FAILURE_THRESHOLD = 3
    }
}
