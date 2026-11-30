package com.goto.memory.model

/** 记忆类型（DESIGN.md §3.2 kind）。 */
enum class MemoryKind { EPISODIC, SEMANTIC, PROCEDURAL, USER_MODEL }

/**
 * 可信程度三态（§7 推断≠事实；MEMORY-DESIGN §3.3 判定表）。
 * user_stated：用户第一人称明确表达；inferred：合理推断；
 * synthesized：跨 ≥2 来源综合归纳。
 */
enum class Confidence { USER_STATED, INFERRED, SYNTHESIZED }

/** 记忆状态（软删/演化，永不物理覆盖）。 */
enum class MemoryStatus { ACTIVE, SUPERSEDED, ARCHIVED, DELETED }

/**
 * 记忆核心实体（DESIGN.md §3.2 memories 表 + §4 Memory 结构）。
 */
data class Memory(
    val id: MemoryId,
    val peerId: CorePeerId,
    val kind: MemoryKind,
    val content: String,
    val confidence: Confidence,
    val status: MemoryStatus,
    val importance: Float,
    val createdAt: Long,
    val updatedAt: Long,
    val lastUsedAt: Long?,
    val useCount: Int,
    val supersededBy: MemoryId?,
    val sourceSession: SessionId?,
    val embeddedAt: Long?,
)

/**
 * 提取/工具写入的候选记忆（MEMORY-DESIGN §3.2）。
 * MemoryDraft ≠ 最终记忆：必须经 ConsolidationStage 落库。
 */
data class MemoryDraft(
    val content: String,
    val kind: MemoryKind,
    val confidence: Confidence,
    val importance: Float,
    val tags: List<String>,
    val sourceMessageIds: List<MessageId>,
    val draftReason: String,
)

/**
 * 版本链记录（DESIGN.md §3.2 memory_versions）。
 * change_kind: created|updated|merged|conflict_resolved|retracted
 * actor: processor|chat_tool|user
 */
data class VersionRecord(
    val id: String,
    val memoryId: MemoryId,
    val versionNo: Int,
    val content: String,
    val confidence: Confidence,
    val changeKind: String,
    val changeNote: String?,
    val createdAt: Long,
    val actor: String,
)
