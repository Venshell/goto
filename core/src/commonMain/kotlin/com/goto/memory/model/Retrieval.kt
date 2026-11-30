package com.goto.memory.model

/** 检索请求（DESIGN.md §5 RetrievalQuery）。 */
data class RetrievalQuery(
    val peerId: CorePeerId,
    val queryText: String,
    val kind: MemoryKind? = null,
    val topN: Int = 8,
    /** 当前会话文本，用于注入去重（MEMORY-DESIGN §5.2）。 */
    val excludeSessionText: String? = null,
)

/** 分项得分（§4 线性加权，可解释——Inspector 逐项展示）。 */
data class ScoreBreakdown(
    val semantic: Float,   // s_sem = clamp(1 - cosine_distance, 0, 1)
    val fts: Float,        // s_fts = |bm25| / (|bm25| + 1)
    val time: Float,       // s_time = 0.5 ^ (Δdays / half_life)
    val importance: Float, // s_imp = importance
)

/** 检索结果条目（DESIGN.md §4 RetrievedMemory）。 */
data class RetrievedMemory(
    val memory: Memory,
    val score: Float,
    val breakdown: ScoreBreakdown,
    val tags: Set<String>,
)

/** 记忆来源追溯（§7「你为什么认为我有这个观点」）。 */
data class SourceRef(
    val messageId: MessageId,
    val sessionId: SessionId?,
    val ts: Long,
    val excerpt: String,
)

/** 调用记录（DESIGN.md §3.3 memory_usage_log）。 */
data class UsageRecord(
    val memoryId: MemoryId,
    val usedIn: String,      // injection|tool_query|inspection
    val sessionId: SessionId?,
    val score: Float,
    val ts: Long,
)
