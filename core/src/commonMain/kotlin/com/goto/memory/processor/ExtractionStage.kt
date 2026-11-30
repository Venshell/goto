package com.goto.memory.processor

import com.goto.memory.model.Confidence
import com.goto.memory.model.MemoryDraft
import com.goto.memory.model.MemoryKind
import com.goto.memory.model.MessageBatch
import com.goto.memory.processor.asFloatOrNull
import com.goto.memory.processor.asIntOrNull
import com.goto.memory.processor.asStringOrNull
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject

/**
 * 提取阶段（MEMORY-DESIGN §3.1–§3.3；DESIGN §5 阶段接口）。
 *
 * MessageBatch → List<MemoryDraft>：调 LLM（经 [PromptRunner]，JSON mode + 重试 + 分块）
 * → 对成功块的 JSON 元素做**确定性校验**：
 * 1. kind / confidence 枚举白名单——白名单外整条剔除（S7 CHECK 的前置防线）；
 * 2. importance clamp 到 [0,1]（缺失默认 0.5）；
 * 3. sources 编号（transcript 中的 [n]）映射回 MessageId——越界编号丢弃；
 *    全部越界 → 剔除（§3.3 原则 3：至少 1 条来源）；
 * 4. 空内容（null/空白）剔除；
 * 5. 完全重复去重（content trim 后相同取首条）；
 * 6. synthesized 但有效来源 <2 → 降级 inferred（§3.3 判定表「必须引用 ≥2 个来源」，
 *    确定性降级而非丢弃，宁降级不误删）。
 *
 * 失败块已在 PromptRunner 告警并计入 [ExtractionOutcome.failedChunkCount]，
 * 本阶段不静默丢弃任何成功块的结果。
 */
class ExtractionStage(
    private val promptRunner: PromptRunner,
) {

    /** DESIGN §5 阶段接口形态。 */
    suspend fun process(batch: MessageBatch): List<MemoryDraft> =
        processWithReport(batch).drafts

    /** 带块失败计数的完整结果（Pipeline 据此决定是否推进游标）。 */
    suspend fun processWithReport(batch: MessageBatch): ExtractionOutcome {
        val chunked = promptRunner.extractJsonArrays(batch)
        val drafts = ArrayList<MemoryDraft>()
        val seenContent = HashSet<String>()
        for (array in chunked.arrays) {
            for (element in array) {
                if (element !is JsonObject) continue
                val draft = validate(element, batch) ?: continue
                if (!seenContent.add(draft.content)) continue // 完全重复去重
                drafts.add(draft)
            }
        }
        return ExtractionOutcome(drafts, chunked.failedChunkCount)
    }

    /** 单条 JSON 元素 → 校验后的 draft；不合法返回 null（剔除）。 */
    private fun validate(element: JsonObject, batch: MessageBatch): MemoryDraft? {
        // 4. 空内容剔除
        val content = element["content"]?.asStringOrNull()?.trim().takeUnless { it.isNullOrEmpty() }
            ?: return null

        // 1a. kind 白名单
        val kind = element["kind"]?.asStringOrNull()?.let { kindOf(it) } ?: return null

        // 1b. confidence 白名单
        val confidence = element["confidence"]?.asStringOrNull()?.let { confidenceOf(it) } ?: return null

        // 2. importance clamp（缺失默认 0.5）
        val importance = (element["importance"]?.asFloatOrNull() ?: 0.5f).coerceIn(0f, 1f)

        // tags：非空短标签，去重截断到 5（§3.3：1~5 个）
        val tags = (element["tags"] as? JsonArray)
            ?.mapNotNull { it.asStringOrNull()?.trim() }
            ?.filter { it.isNotEmpty() }
            ?.distinct()
            ?.take(5)
            ?: emptyList()

        // 3. sources 编号 → MessageId（[n] = batch.messages 下标 n-1）
        val sourceIndexes = (element["sources"] as? JsonArray)
            ?.mapNotNull { it.asIntOrNull() }
            ?.filter { it in 1..batch.messages.size }
            ?.distinct()
            ?: emptyList()
        if (sourceIndexes.isEmpty()) return null // 原则 3：至少 1 条有效来源
        val sources = sourceIndexes.map { batch.messages[it - 1].id }

        // 6. synthesized 来源不足 2 → 降级 inferred
        val effectiveConfidence =
            if (confidence == Confidence.SYNTHESIZED && sources.size < 2) Confidence.INFERRED else confidence

        // draftReason ≤20 字（审计用），超长截断
        val reason = (element["reason"]?.asStringOrNull() ?: "").take(20)

        return MemoryDraft(
            content = content,
            kind = kind,
            confidence = effectiveConfidence,
            importance = importance,
            tags = tags,
            sourceMessageIds = sources,
            draftReason = reason,
        )
    }

    /** kind 枚举白名单映射（大小写宽容）。 */
    private fun kindOf(raw: String): MemoryKind? = when (raw.lowercase().trim()) {
        "episodic" -> MemoryKind.EPISODIC
        "semantic" -> MemoryKind.SEMANTIC
        "procedural" -> MemoryKind.PROCEDURAL
        "user_model" -> MemoryKind.USER_MODEL
        else -> null
    }

    /** confidence 枚举白名单映射（大小写宽容）。 */
    private fun confidenceOf(raw: String): Confidence? = when (raw.lowercase().trim()) {
        "user_stated" -> Confidence.USER_STATED
        "inferred" -> Confidence.INFERRED
        "synthesized" -> Confidence.SYNTHESIZED
        else -> null
    }
}

/** 提取结果：校验后的 drafts + 失败块数（供 Pipeline 决定游标推进）。 */
data class ExtractionOutcome(
    val drafts: List<MemoryDraft>,
    val failedChunkCount: Int,
)
