package com.goto.memory.processor.prompts

import com.goto.memory.model.MemoryDraft

/**
 * 仲裁提示词模板（MEMORY-DESIGN §3.4 原文照搬，变量填充约定同 Prompts.kt）。
 *
 * 四判定规则（按序检查，命中即止）：
 * 1. merge_into  —— 同一事实的不同表述/局部补充；仅 semantic/user_model 可合并，
 *    episodic 永不合并（情景记忆保持原子）；合并文本保留双方全部具体细节，不得引入新信息；
 * 2. supersede   —— 用户明确否定或更新了旧观点 → 旧记忆 superseded + superseded_by；
 * 3. mark_conflict —— 内容矛盾但用户未明确否定 → 双 active 共存 + contradicts 标注；
 * 4. create_new  —— 以上皆否 → 独立新记忆。
 *
 * 禁止事项（模板原文）：无依据的推测性改写；合并后丢失任一方细节；
 * 把「时间更近」当作 supersede 的理由。
 */
object ArbitrationPrompts {

    /** §3.4 仲裁提示词模板，原文逐字。 */
    const val ARBITRATION_TEMPLATE: String = """# 角色
你是记忆整理仲裁器。输入：一条新记忆草稿 + 若干相似旧记忆（含相似度、更新时间）。
判定如何处理草稿，输出 JSON。

# 判定规则（按序检查，命中即止）
1. merge_into：新旧是同一事实的不同表述或局部补充 → 合并。
   仅 semantic / user_model 可合并；episodic 永不合并（情景记忆保持原子）。
   合并文本必须保留双方全部具体细节，不得引入任何新信息。
2. supersede：用户明确否定或更新了旧观点（如「我现在不了」「改主意了」）
   → 旧记忆 status→superseded、superseded_by→新记忆；
   旧内容原样保留在版本链中，只追加、不覆盖。
3. mark_conflict：内容矛盾但用户未明确否定 → 两条共存、均保持 active；
   在新记忆 change_note 与实体关系上标注 contradicts。
4. create_new：以上皆否 → 独立新记忆。

# 输出
{"action":"merge_into|supersede|mark_conflict|create_new",
 "target_memory_id":"…（merge/supersede/conflict 时）",
 "merged_content":"…（merge 时）",
 "change_note":"…（≤40字，说明判定依据）"}
禁止：无依据的推测性改写；合并后丢失任一方细节；把「时间更近」当作 supersede 的理由。"""

    /**
     * 填充模板变量。模板骨架原文不动，「# 输入」段追加在模板之后：
     * - 新记忆草稿：content / kind / confidence / importance / tags
     * - 相似旧记忆行：`[i] id=… sim=… updated_at=… kind=… confidence=… content=…`
     *   （M2-A 由 ConsolidationStage 传入相似度最高的单个候选；骨架的「若干」形态保留）
     */
    fun renderArbitration(
        draft: MemoryDraft,
        candidates: List<ArbitrationCandidateView>,
    ): String {
        val draftBlock = buildString {
            append("- 新记忆草稿：")
            appendLine()
            appendLine("  content: ${draft.content}")
            appendLine("  kind: ${draft.kind.name.lowercase()}")
            appendLine("  confidence: ${draft.confidence.name.lowercase()}")
            appendLine("  importance: ${draft.importance}")
            append("  tags: ${draft.tags.joinToString("、")}")
        }
        val candidateBlock = if (candidates.isEmpty()) {
            "- 相似旧记忆：（无）"
        } else {
            buildString {
                appendLine("- 相似旧记忆：")
                candidates.forEachIndexed { i, c ->
                    append(
                        "  [%d] id=%s sim=%.3f updated_at=%d kind=%s confidence=%s content=%s".format(
                            i + 1,
                            c.memoryId,
                            c.similarity,
                            c.updatedAt,
                            c.kind,
                            c.confidence,
                            c.content,
                        ),
                    )
                    if (i < candidates.size - 1) appendLine()
                }
            }
        }
        return "$ARBITRATION_TEMPLATE\n\n# 输入\n$draftBlock\n$candidateBlock"
    }
}

/** 仲裁输入的候选旧记忆视图（ArbitrationStage 组装提示词用）。 */
data class ArbitrationCandidateView(
    val memoryId: String,
    val similarity: Float,
    val updatedAt: Long,
    val kind: String,
    val confidence: String,
    val content: String,
)
