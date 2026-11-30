package com.goto.memory.processor

import co.touchlab.kermit.Logger
import com.goto.memory.model.CorePeerId
import com.goto.memory.model.Memory
import com.goto.memory.model.MemoryDraft
import com.goto.memory.model.MemoryId
import com.goto.memory.model.MemoryKind
import com.goto.memory.model.SessionId
import com.goto.memory.processor.asStringOrNull
import com.goto.memory.processor.prompts.ArbitrationCandidateView
import com.goto.memory.processor.prompts.ArbitrationPrompts
import com.goto.memory.store.ports.MemoryStore
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
/**
 * 中间带 LLM 仲裁阶段（MEMORY-DESIGN §3.4 四判定 + 时间窗规则；M2-CONTRACT M2-A）。
 *
 * 输入：一条 draft + 相似度最高的旧记忆候选（T_upd ≤ sim < T_dup 区间产生）。
 * 流程：
 * 1. **时间窗规则（先于 LLM，§3.4）**：候选 updated_at 距今 > [windowDays] → 不改旧记忆、
 *    不调 LLM，直接新建并在 change_note（版本链 created 行）标注「可能演化自旧观点」。
 * 2. **LLM 仲裁**：§3.4 提示词骨架原文（[ArbitrationPrompts.ARBITRATION_TEMPLATE]），
 *    JSON mode，经 [PromptRunner.runJsonOnce]（复用 JSON 解析与失败重试 1 次语义）；
 *    两次均失败 → 兜底 create_new，不静默丢失该 draft。
 * 3. **确定性守卫（对照 §3.4 判定规则；LLM 输出不可信处一律回落独立新建）**：
 *    - merge_into：draft 与候选任一方为 episodic → 拒绝（episodic 永不合并）；
 *      merged_content 空 → 拒绝（合并不得丢内容）；
 *    - 非 create_new 判定的 target_memory_id 必须等于本候选（仲裁只呈现一个候选；
 *      幻觉他者 id → 拒绝执行）；
 *    - change_note 截断到 40 字（模板约定 ≤40 字）。
 * 4. **落库**（actor=processor；新记忆一律由本阶段创建，ConsolidationStage 不重复落库；
 *    version change_kind ∈ merged|conflict_resolved|updated）：
 *    - merge_into：新建（承载草稿来源）→ 旧记忆 editMemoryContent(merged_content,
 *      change_kind='merged') → appendSources 并入草稿来源 → supersede(旧→新)。
 *      旧内容留版本链（只追加不覆盖），检索只命中新记忆；action="merged"；
 *    - supersede：新建 → MemoryStore.supersede(旧→新) → appendSources；action="superseded"；
 *    - mark_conflict：新建 → 旧记忆追加 change_kind='conflict_resolved' 版本（仲裁依据写
 *      change_note）→ [MemoryStore.markConflictPair] 双向标注 → appendSources；
 *      两条记忆均保持 active；action="marked_conflict"；
 *    - create_new（含守卫兜底与解析失败兜底）：仅新建；action="created"。
 */
class ArbitrationStage(
    private val memoryStore: MemoryStore,
    /** LLM 调用封装（JSON mode + 重试 1 次 + 宽容解析）；宿主装配（与提取共用同一 LlmClient）。 */
    private val promptRunner: PromptRunner,
    /** §3.4 时间窗（天）：候选 updated_at 距今超窗 → 不改旧记忆（新建+标注演化）。 */
    private val windowDays: Int = 180,
) {

    private val logger = Logger.withTag("memory")

    /** 仲裁四判定（§3.4 输出 action 的强类型化）。 */
    enum class Action { MERGE_INTO, SUPERSEDE, MARK_CONFLICT, CREATE_NEW }

    /** LLM 仲裁解析结果（守卫前）。 */
    data class ArbitrationVerdict(
        val action: Action,
        val targetMemoryId: String?,
        val mergedContent: String?,
        val changeNote: String?,
    )

    /**
     * 仲裁结果（ConsolidationStage 只做映射，不再落库——新记忆已由本阶段创建）：
     * - [action]：四判定；
     * - [targetMemoryId]：新记忆 id（create_new 时也非空）；
     * - [reportAction]：写入 ConsolidationReport.action 的动作字串
     *   （created|merged|superseded|marked_conflict，与 §3.4 报告约定一致）；
     * - [rationale]：审计依据（供 Inspector / REST 展示）。
     */
    data class ArbitrationOutcome(
        val action: Action,
        val targetMemoryId: MemoryId,
        val reportAction: String,
        val rationale: String,
    )

    /**
     * 仲裁一条中间带 draft 并落库。
     * @param draft 待仲裁草稿
     * @param candidate 相似度最高的旧记忆候选（T_upd ≤ sim < T_dup）
     * @param sim 该候选的相似度（提示词与审计用）
     * @param peerId 新建记忆归属
     * @param sourceSession 新建记忆来源会话
     * @param now 时间基准（时间窗判定与落库）
     */
    suspend fun arbitrate(
        draft: MemoryDraft,
        candidate: Memory,
        sim: Float,
        peerId: CorePeerId,
        sourceSession: SessionId?,
        now: Long,
    ): ArbitrationOutcome {
        // ---- 时间窗规则（先于 LLM；§3.4：窗口外不改旧记忆）----
        val windowMs = windowDays.toLong() * 24L * 60L * 60L * 1000L
        val ageDays = (now - candidate.updatedAt) / DAY_MS.toFloat()
        if (now - candidate.updatedAt > windowMs) {
            val newId = createAnnotated(draft, candidate, peerId, sourceSession, now)
            return ArbitrationOutcome(
                action = Action.CREATE_NEW,
                targetMemoryId = newId,
                reportAction = "created",
                rationale = ("时间窗外：候选 %s updated_at 距今 %.1f 天 > window_days=%d，不改旧记忆；" +
                    "新建并在 change_note 标注「可能演化自旧观点」（sim=%.3f）")
                    .format(candidate.id.value, ageDays, windowDays, sim),
            )
        }

        // ---- LLM 仲裁（§3.4 提示词骨架原文；解析失败重试 1 次后兜底独立新建）----
        val prompt = ArbitrationPrompts.renderArbitration(
            draft = draft,
            candidates = listOf(
                ArbitrationCandidateView(
                    memoryId = candidate.id.value,
                    similarity = sim,
                    updatedAt = candidate.updatedAt,
                    kind = candidate.kind.name.lowercase(),
                    confidence = candidate.confidence.name.lowercase(),
                    content = candidate.content,
                ),
            ),
        )
        val verdict = promptRunner.runJsonObjectOnce(prompt)?.let { parseVerdict(it) }
        if (verdict == null) {
            logger.w { "memory 仲裁 JSON 两次尝试均不可解析，draft 兜底独立新建：${draft.content.take(20)}" }
            val newId = memoryStore.createMemory(draft, peerId, sourceSession, ACTOR, now)
            return ArbitrationOutcome(
                action = Action.CREATE_NEW,
                targetMemoryId = newId,
                reportAction = "created",
                rationale = "仲裁输出不可解析（重试 1 次仍失败），兜底独立新建（sim=%.3f）".format(sim),
            )
        }

        // ---- 确定性守卫（§3.4 判定规则；不可信输出一律回落独立新建，不丢草稿）----
        val note = verdict.changeNote?.trim()?.take(40)
        val guardFail: String? = when (verdict.action) {
            Action.MERGE_INTO -> when {
                candidate.kind == MemoryKind.EPISODIC || draft.kind == MemoryKind.EPISODIC ->
                    "episodic 永不合并"
                verdict.mergedContent.isNullOrBlank() -> "merged_content 为空（合并不得丢内容）"
                else -> null
            }
            else -> null
        }
        val targetMismatch = verdict.action != Action.CREATE_NEW &&
            verdict.targetMemoryId?.trim() != candidate.id.value

        if (guardFail != null) {
            val newId = memoryStore.createMemory(draft, peerId, sourceSession, ACTOR, now)
            return ArbitrationOutcome(
                action = Action.CREATE_NEW,
                targetMemoryId = newId,
                reportAction = "created",
                rationale = "仲裁=${verdict.action} 被守卫拒绝（$guardFail），回落独立新建（sim=%.3f）".format(sim),
            )
        }
        if (targetMismatch) {
            val newId = memoryStore.createMemory(draft, peerId, sourceSession, ACTOR, now)
            return ArbitrationOutcome(
                action = Action.CREATE_NEW,
                targetMemoryId = newId,
                reportAction = "created",
                rationale = "仲裁=${verdict.action} 的 target_memory_id 与候选不匹配，拒绝执行回落独立新建（sim=%.3f）"
                    .format(sim),
            )
        }

        // ---- 四判定落库（§3.4；新记忆承载草稿来源消息）----
        return when (verdict.action) {
            Action.MERGE_INTO -> persistMerge(verdict.mergedContent!!.trim(), note, draft, candidate, sim, peerId, sourceSession, now)
            Action.SUPERSEDE -> persistSupersede(note, draft, candidate, sim, peerId, sourceSession, now)
            Action.MARK_CONFLICT -> persistMarkConflict(note, draft, candidate, sim, peerId, sourceSession, now)
            Action.CREATE_NEW -> {
                val newId = memoryStore.createMemory(draft, peerId, sourceSession, ACTOR, now)
                ArbitrationOutcome(
                    action = Action.CREATE_NEW,
                    targetMemoryId = newId,
                    reportAction = "created",
                    rationale = "仲裁=create_new：" + (note ?: "LLM 判定为独立新记忆") +
                        "（sim=%.3f）".format(sim),
                )
            }
        }
    }

    // ---------- 四判定的落库 ----------

    /** merge_into：新记忆承载草稿来源 → 旧记忆内容合并（版本链保留旧文）→ supersede 旧→新。 */
    private suspend fun persistMerge(
        mergedContent: String,
        note: String?,
        draft: MemoryDraft,
        candidate: Memory,
        sim: Float,
        peerId: CorePeerId,
        sourceSession: SessionId?,
        now: Long,
    ): ArbitrationOutcome {
        val newId = memoryStore.createMemory(draft, peerId, sourceSession, ACTOR, now)
        memoryStore.editMemoryContent(
            id = candidate.id,
            newContent = mergedContent,
            actor = ACTOR,
            changeKind = "merged",
            changeNote = note ?: "LLM 仲裁合并（保留双方细节）",
            now = now,
        )
        if (draft.sourceMessageIds.isNotEmpty()) {
            memoryStore.appendSources(candidate.id, draft.sourceMessageIds)
        }
        memoryStore.supersede(candidate.id, supersededBy = newId, actor = ACTOR, changeNote = note, now = now)
        return ArbitrationOutcome(
            action = Action.MERGE_INTO,
            targetMemoryId = newId,
            reportAction = "merged",
            rationale = "仲裁=merge_into：旧 %s 内容合并后 superseded（版本链保留旧内容），新记忆 %s（sim=%.3f）"
                .format(candidate.id.value, newId.value, sim),
        )
    }

    /** supersede：新建新记忆 → 旧记忆 superseded（旧内容留版本链，只追加不覆盖）。 */
    private suspend fun persistSupersede(
        note: String?,
        draft: MemoryDraft,
        candidate: Memory,
        sim: Float,
        peerId: CorePeerId,
        sourceSession: SessionId?,
        now: Long,
    ): ArbitrationOutcome {
        val newId = memoryStore.createMemory(draft, peerId, sourceSession, ACTOR, now)
        memoryStore.supersede(candidate.id, supersededBy = newId, actor = ACTOR, changeNote = note, now = now)
        if (draft.sourceMessageIds.isNotEmpty()) {
            memoryStore.appendSources(newId, draft.sourceMessageIds)
        }
        return ArbitrationOutcome(
            action = Action.SUPERSEDE,
            targetMemoryId = newId,
            reportAction = "superseded",
            rationale = "仲裁=supersede：旧 %s 被新记忆 %s 取代（旧内容原样保留在版本链，sim=%.3f）"
                .format(candidate.id.value, newId.value, sim),
        )
    }

    /**
     * mark_conflict：双 active 共存 + memory_entities(role='contradicts') 双向标注。
     * 落库形态（M2 简化，M2-CONTRACT 约定）：memory_entities 两行自指对——
     * (旧id, 新id, 'contradicts') 与 (新id, 旧id, 'contradicts')，entity_id 列直接承载
     * 对方记忆 id；另在旧记忆追加 change_kind='conflict_resolved' 版本（仲裁依据写
     * change_note），新记忆版本链 created 行自带 draftReason。
     */
    private suspend fun persistMarkConflict(
        note: String?,
        draft: MemoryDraft,
        candidate: Memory,
        sim: Float,
        peerId: CorePeerId,
        sourceSession: SessionId?,
        now: Long,
    ): ArbitrationOutcome {
        val newId = memoryStore.createMemory(draft, peerId, sourceSession, ACTOR, now)
        val conflictNote = ((note ?: "内容矛盾，双 active 共存") + "（contradicts 双向标注）").take(40)
        memoryStore.editMemoryContent(
            id = candidate.id,
            newContent = candidate.content, // 内容不变：仅追加 conflict_resolved 版本行
            actor = ACTOR,
            changeKind = "conflict_resolved",
            changeNote = conflictNote,
            now = now,
        )
        memoryStore.markConflictPair(candidate.id, newId, now)
        if (draft.sourceMessageIds.isNotEmpty()) {
            memoryStore.appendSources(newId, draft.sourceMessageIds)
        }
        return ArbitrationOutcome(
            action = Action.MARK_CONFLICT,
            targetMemoryId = newId,
            reportAction = "marked_conflict",
            rationale = "仲裁=mark_conflict：两条记忆均保持 active，contradicts 双向标注（旧 %s ↔ 新 %s，sim=%.3f）"
                .format(candidate.id.value, newId.value, sim),
        )
    }

    /** 时间窗外新建：change_note（版本链 created 行）标注「可能演化自旧观点」。 */
    private suspend fun createAnnotated(
        draft: MemoryDraft,
        candidate: Memory,
        peerId: CorePeerId,
        sourceSession: SessionId?,
        now: Long,
    ): MemoryId {
        val annotated = draft.copy(
            draftReason = (draft.draftReason + "；可能演化自旧观点 " + candidate.id.value).take(60),
        )
        return memoryStore.createMemory(annotated, peerId, sourceSession, ACTOR, now)
    }

    // ---------- LLM 输出解析 ----------

    /** §3.4 输出 JSON → 强类型判定；action 白名单外返回 null（守卫统一兜底）。 */
    private fun parseVerdict(element: JsonElement): ArbitrationVerdict? {
        if (element !is JsonObject) return null
        val action = when (element["action"]?.asStringOrNull()?.trim()?.lowercase()) {
            "merge_into" -> Action.MERGE_INTO
            "supersede" -> Action.SUPERSEDE
            "mark_conflict" -> Action.MARK_CONFLICT
            "create_new" -> Action.CREATE_NEW
            else -> return null
        }
        return ArbitrationVerdict(
            action = action,
            targetMemoryId = element["target_memory_id"]?.asStringOrNull()?.trim(),
            mergedContent = element["merged_content"]?.asStringOrNull()?.trim(),
            changeNote = element["change_note"]?.asStringOrNull()?.trim(),
        )
    }

    private companion object {
        const val ACTOR = "processor"
        const val DAY_MS: Long = 24L * 60L * 60L * 1000L
    }
}
