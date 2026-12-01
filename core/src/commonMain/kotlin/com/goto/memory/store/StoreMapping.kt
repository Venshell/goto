package com.goto.memory.store

import com.goto.memory.db.Memories
import com.goto.memory.db.Messages
import com.goto.memory.db.Sessions
import com.goto.memory.model.Confidence
import com.goto.memory.model.ChatMessage
import com.goto.memory.model.CorePeerId
import com.goto.memory.model.Memory
import com.goto.memory.model.MemoryId
import com.goto.memory.model.MemoryKind
import com.goto.memory.model.MemoryStatus
import com.goto.memory.model.MessageId
import com.goto.memory.model.SessionId
import com.goto.memory.store.ports.MessageStore

/**
 * 行映射与枚举 ↔ 数据库字面量的转换（平台无关）。
 *
 * 为什么放 commonMain：JVM（Jdbc*Store）与 Android（Android*Store）读写同一套表，
 * 映射规则必须逐字一致——一旦两侧对某个枚举字面量理解不同（例如 status 拼写），
 * 数据会在平台间「消失」而没有任何编译期信号。故规则只此一份，
 * 由两平台实现共用。这些函数都是纯转换，不做 IO。
 */

// ---------- memory_entities.role ----------

/** memory_entities.role 的冲突标注值（M2-A mark_conflict）。 */
const val ROLE_CONTRADICTS: String = "contradicts"

/** 维护动作的版本链 actor（M3-C 自动归档）。 */
const val ACTOR_MAINTENANCE: String = "maintenance"

// ---------- 枚举 → 数据库字面量 ----------

fun MemoryKind.dbName(): String = when (this) {
    MemoryKind.EPISODIC -> "episodic"
    MemoryKind.SEMANTIC -> "semantic"
    MemoryKind.PROCEDURAL -> "procedural"
    MemoryKind.USER_MODEL -> "user_model"
}

fun Confidence.dbName(): String = when (this) {
    Confidence.USER_STATED -> "user_stated"
    Confidence.INFERRED -> "inferred"
    Confidence.SYNTHESIZED -> "synthesized"
}

fun MemoryStatus.dbName(): String = when (this) {
    MemoryStatus.ACTIVE -> "active"
    MemoryStatus.SUPERSEDED -> "superseded"
    MemoryStatus.ARCHIVED -> "archived"
    MemoryStatus.DELETED -> "deleted"
}

// ---------- 数据库字面量 → 枚举 ----------

fun String.toKind(): MemoryKind = when (this) {
    "episodic" -> MemoryKind.EPISODIC
    "semantic" -> MemoryKind.SEMANTIC
    "procedural" -> MemoryKind.PROCEDURAL
    "user_model" -> MemoryKind.USER_MODEL
    else -> throw IllegalArgumentException("unknown kind: $this")
}

fun String.toConfidence(): Confidence = when (this) {
    "user_stated" -> Confidence.USER_STATED
    "inferred" -> Confidence.INFERRED
    "synthesized" -> Confidence.SYNTHESIZED
    else -> throw IllegalArgumentException("unknown confidence: $this")
}

fun String.toStatus(): MemoryStatus = when (this) {
    "active" -> MemoryStatus.ACTIVE
    "superseded" -> MemoryStatus.SUPERSEDED
    "archived" -> MemoryStatus.ARCHIVED
    "deleted" -> MemoryStatus.DELETED
    else -> throw IllegalArgumentException("unknown status: $this")
}

// ---------- 行 → 领域模型 ----------

fun Memories.toModel(tags: Set<String> = emptySet()): Memory = Memory(
    id = MemoryId(id),
    peerId = CorePeerId(peer_id),
    kind = kind.toKind(),
    content = content,
    confidence = confidence.toConfidence(),
    status = status.toStatus(),
    importance = importance.toFloat(),
    createdAt = created_at,
    updatedAt = updated_at,
    lastUsedAt = last_used_at,
    useCount = use_count.toInt(),
    supersededBy = superseded_by?.let(::MemoryId),
    sourceSession = source_session?.let(::SessionId),
    embeddedAt = embedded_at,
)

fun Messages.toModel(): ChatMessage = ChatMessage(
    id = MessageId(id),
    sessionId = SessionId(session_id),
    peerId = CorePeerId(peer_id),
    direction = direction,
    msgType = msg_type,
    content = content,
    ts = ts,
)

fun Sessions.toInfo(): MessageStore.SessionInfo = MessageStore.SessionInfo(
    id = SessionId(id),
    peerId = CorePeerId(peer_id),
    startedAt = started_at,
    lastMsgAt = last_msg_at,
    state = state,
    summary = summary,
    extractedUptoTs = extracted_upto_ts,
    extractedAt = extracted_at,
)
