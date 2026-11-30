package com.goto.memory.processor

import com.goto.memory.model.Confidence
import com.goto.memory.model.ConsolidationReport
import com.goto.memory.model.CorePeerId
import com.goto.memory.model.Memory
import com.goto.memory.model.MemoryDraft
import com.goto.memory.model.MemoryId
import com.goto.memory.model.SessionId
import com.goto.memory.store.ports.MemoryStore
import com.goto.memory.store.ports.SearchIndexStore

/**
 * 整理阶段 M1 简化版（MEMORY-DESIGN §3.4 阈值分流，不含 LLM 仲裁——M2 补）。
 * 依赖 S 实现者的 `store.ports`（已落地，直接引用）。
 *
 * 对每条 draft：
 * 1. 候选召回（§3.4）：
 *    - FTS 通道：draft.content 经 [SearchIndexStore.searchFts]（归一化分 ∈ (0,1]）；
 *    - tag 通道：draft.tags 经 [MemoryStore.findByTags]（S 的 tag 通道），
 *      相似度按 tag 重叠率 = |重叠 tags| / |draft tags|；
 *    - 向量通道 hook：M1 提取阶段不产 draft embedding → 传零向量走 [SearchIndexStore.knn]，
 *      vec 不可用时恒空，等价「未接入」；S 层 embedding ready 后无需改动 processor。
 * 2. 三通道并集去重，每候选取最高 sim。
 * 3. 阈值分流（§3.4 表）：
 *    - sim ≥ T_dup：重复 → 丢弃 draft；draft confidence 严格更高（synthesized<inferred<
 *      user_stated）→ 升级既有记忆 confidence（[MemoryStore.updateConfidence] 追加版本
 *      change_kind='updated'）并 [MemoryStore.appendSources] 并入来源；
 *    - T_upd ≤ sim < T_dup：M1 中间带按新建处理；M2（[arbitration] 非 null）改走
 *      [ArbitrationStage.arbitrate] LLM 仲裁四判定 + 时间窗规则（§3.4）——
 *      新记忆落库由 ArbitrationStage 完成，本阶段只做报告映射，不重复 createMemory；
 *    - sim < T_upd：直接新建（[MemoryStore.createMemory] 单事务四表原子）。
 * 4. L1 降级（§7.2）：向量通道不可用时 T_dup 上调一档（0.92→0.95）——无向量佐证宁可少合并。
 *
 * 产出 [ConsolidationReport]：每条 draft 的 action / 目标 id / 依据。
 *
 * **只增不改（M2-CONTRACT）**：[processOne] 签名保持；[arbitration] 为 null（默认，M1 形态）
 * 时中间带行为与 M1 完全一致（新建）；[windowDays] 为 §3.4 时间窗可配项（默认 180），
 * 透传给 [ArbitrationStage]。
 */
class ConsolidationStage(
    private val memoryStore: MemoryStore,
    private val searchIndex: SearchIndexStore,
    /** 重复阈值 T_dup（默认 0.92）。 */
    private val tDup: Float = 0.92f,
    /** 更新带下界 T_upd（默认 0.75）；M1 中间带按新建处理。 */
    private val tUpd: Float = 0.75f,
    /** 候选召回条数（每通道）。 */
    private val candidateLimit: Int = 20,
    /** M2 中间带 LLM 仲裁（null = M1 行为：中间带按新建）。 */
    private val arbitration: ArbitrationStage? = null,
    /** §3.4 时间窗（天，默认 180）：候选 updated_at 距今超窗 → 不改旧记忆（新建+标注演化）。 */
    private val windowDays: Int = 180,
) {

    /** confidence 升级序：synthesized < inferred < user_stated（§3.3 优先级）。 */
    private fun rank(c: Confidence): Int = when (c) {
        Confidence.SYNTHESIZED -> 0
        Confidence.INFERRED -> 1
        Confidence.USER_STATED -> 2
    }

    /**
     * 处理一批 drafts。@param peerId 候选过滤与落库归属；
     * @param sourceSession 新建记忆的来源会话；@param now 落库时间基准。
     */
    suspend fun process(
        drafts: List<MemoryDraft>,
        peerId: CorePeerId,
        sourceSession: SessionId?,
        now: Long,
    ): List<ConsolidationReport> {
        val reports = ArrayList<ConsolidationReport>(drafts.size)
        for (draft in drafts) {
            reports.add(processOne(draft, peerId, sourceSession, now))
        }
        return reports
    }

    /** 单条 draft 的阈值分流（公开以便单测逐条验证）。 */
    suspend fun processOne(
        draft: MemoryDraft,
        peerId: CorePeerId,
        sourceSession: SessionId?,
        now: Long,
    ): ConsolidationReport {
        // —— 候选召回：FTS + tag（+ 向量 hook）——
        val ftsHits = runCatching {
            searchIndex.searchFts(peerId, draft.content, limit = candidateLimit)
        }.getOrElse { emptyList() }

        val tagHits: List<Pair<MemoryId, Float>> = if (draft.tags.isEmpty()) {
            emptyList()
        } else {
            runCatching {
                memoryStore.findByTags(peerId, draft.tags, candidateLimit).map { it.id to simByTags(draft, it) }
            }.getOrElse { emptyList() }
        }

        // 向量通道 hook：M1 无 draft embedding（零向量占位）；vec 不可用时 knn 恒空
        val vecAvailable = runCatching { searchIndex.vectorAvailable }.getOrElse { false }
        val effectiveTDup = if (vecAvailable) tDup else (tDup + L1_T_DUP_BUMP).coerceAtMost(1f)

        // —— 三通道并集去重，每候选取最高 sim ——
        val best = HashMap<MemoryId, Float>()
        for ((id, sim) in ftsHits.map { it.memoryId to it.rank } + tagHits) {
            val prev = best[id]
            if (prev == null || sim > prev) best[id] = sim
        }

        // 取相似度最高的候选判定重复
        val top = best.entries.maxByOrNull { it.value }
        if (top != null && top.value >= effectiveTDup) {
            val existing = memoryStore.getMemory(top.key)
            if (existing != null) {
                return handleDuplicate(draft, existing, top.value)
            }
            // 候选记录被并发删除等：按新建兜底
        }

        // —— 新建（sim < T_upd 独立记忆）；中间带：M1 按新建 / M2（arbitration 非 null）走 LLM 仲裁 ——
        if (top != null && top.value >= tUpd) {
            // M1 行为（arbitration == null）：中间带按新建，rationale 保持原文
            if (arbitration == null) {
                val newId = memoryStore.createMemory(draft, peerId, sourceSession, ACTOR, now)
                return ConsolidationReport(
                    draft = draft,
                    action = "created",
                    targetMemoryId = newId,
                    rationale = "sim=%.3f ∈ [T_upd=%.2f, T_dup=%.2f) 中间带，M1 按新建（M2 LLM 仲裁）"
                        .format(top.value, tUpd, effectiveTDup),
                )
            }
            // M2：中间带 LLM 仲裁（四判定 + 时间窗规则；落库在 ArbitrationStage 内完成）
            val candidate = memoryStore.getMemory(top.key)
                ?: return createIndependent(draft, peerId, sourceSession, now, "候选记录被并发删除，独立新建")
            val outcome = arbitration.arbitrate(draft, candidate, top.value, peerId, sourceSession, now)
            return ConsolidationReport(
                draft = draft,
                action = outcome.reportAction,
                targetMemoryId = outcome.targetMemoryId,
                rationale = outcome.rationale,
            )
        }

        val band = when {
            top == null -> "无相似候选"
            else -> "sim=%.3f < T_upd=%.2f 独立新建".format(top.value, tUpd)
        }
        return createIndependent(draft, peerId, sourceSession, now, band)
    }

    /** 独立新建（sim < T_upd / 兜底路径共用；actor=processor）。 */
    private suspend fun createIndependent(
        draft: MemoryDraft,
        peerId: CorePeerId,
        sourceSession: SessionId?,
        now: Long,
        rationale: String,
    ): ConsolidationReport {
        val newId = memoryStore.createMemory(
            draft = draft,
            peerId = peerId,
            sourceSession = sourceSession,
            actor = ACTOR,
            now = now,
        )
        return ConsolidationReport(
            draft = draft,
            action = "created",
            targetMemoryId = newId,
            rationale = rationale,
        )
    }

    /** tag 通道相似度：|重叠 tags| / |draft tags|（S 的 findByTags 已按精确重叠过滤）。 */
    private suspend fun simByTags(draft: MemoryDraft, memory: Memory): Float {
        val memoryTags = runCatching {
            memoryStore.getTags(listOf(memory.id))[memory.id] ?: emptySet()
        }.getOrElse { emptySet() }
        val draftTags = draft.tags.toSet()
        if (draftTags.isEmpty()) return 0f
        val overlap = draftTags.intersect(memoryTags).size
        return overlap.toFloat() / draftTags.size
    }

    /** sim ≥ T_dup：丢弃 draft；confidence 更高则升级 + 追加 version + 并入来源。 */
    private suspend fun handleDuplicate(
        draft: MemoryDraft,
        existing: Memory,
        sim: Float,
    ): ConsolidationReport {
        val upgraded = rank(draft.confidence) > rank(existing.confidence)
        if (upgraded) {
            memoryStore.updateConfidence(
                id = existing.id,
                confidence = draft.confidence,
                actor = "processor",
                changeNote = "重复检出 confidence 升级（%s→%s，sim=%.3f）"
                    .format(existing.confidence.name.lowercase(), draft.confidence.name.lowercase(), sim),
                now = System.currentTimeMillis(),
            )
            if (draft.sourceMessageIds.isNotEmpty()) {
                memoryStore.appendSources(existing.id, draft.sourceMessageIds)
            }
            return ConsolidationReport(
                draft = draft,
                action = "duplicate_dropped",
                targetMemoryId = existing.id,
                rationale = "sim=%.3f ≥ T_dup 重复丢弃；confidence 升级 %s→%s 并追加 version"
                    .format(sim, existing.confidence.name.lowercase(), draft.confidence.name.lowercase()),
            )
        }
        return ConsolidationReport(
            draft = draft,
            action = "duplicate_dropped",
            targetMemoryId = existing.id,
            rationale = "sim=%.3f ≥ T_dup 重复丢弃（confidence 不升级）".format(sim),
        )
    }

    private companion object {
        /** §7.2 L1：无向量佐证时 T_dup 上调一档（如 0.92→0.95），宁可少合并。 */
        const val L1_T_DUP_BUMP = 0.03f

        /** 落库 actor（§3.4：actor=processor）。 */
        const val ACTOR = "processor"
    }
}
