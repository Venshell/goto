package com.goto.memory.store

import co.touchlab.kermit.Logger
import com.goto.memory.db.AppDatabase
import com.goto.memory.db.Memories
import com.goto.memory.model.Confidence
import com.goto.memory.model.CorePeerId
import com.goto.memory.model.Memory
import com.goto.memory.model.MemoryDraft
import com.goto.memory.model.MemoryId
import com.goto.memory.model.MemoryKind
import com.goto.memory.model.MemoryStatus
import com.goto.memory.model.MessageId
import com.goto.memory.model.SessionId
import com.goto.memory.model.SourceRef
import com.goto.memory.model.UsageRecord
import com.goto.memory.model.VersionRecord
import com.goto.memory.model.newUlid
import com.goto.memory.store.ports.MemoryEntityRef
import com.goto.memory.store.ports.MemoryStore
import com.goto.memory.store.DB_SINGLE_THREAD
import kotlinx.coroutines.withContext

private val log = Logger.withTag("memory")

/** memory_entities.role 的冲突标注值（M2-A mark_conflict）。 */
internal const val ROLE_CONTRADICTS = "contradicts"

/** 维护动作的版本链 actor（M3-C 自动归档）。 */
internal const val ACTOR_MAINTENANCE = "maintenance"

/**
 * MemoryStore JVM 实现。
 *
 * 关键事务语义（MEMORY-DESIGN §2.6 / §2.3）：
 * - [createMemory]：memories + memory_tags + memory_sources + memory_versions + FTS 词条，单事务原子；
 * - FTS 同步三节点：插入（createMemory）/ 编辑（editMemoryContent：delete 旧值→insert 新值）/
 *   硬删（hardDelete：delete 带旧值）；status 变化不动 FTS，检索按 status='active' 过滤；
 * - CHECK 违例（importance 越界 / 枚举脏值）抛异常 → 事务整体回滚，四表无残留。
 */
class JdbcMemoryStore(
    private val db: AppDatabase,
    private val connection: java.sql.Connection,
    private val fts: FtsSupport,
) : MemoryStore {

    override suspend fun createMemory(
        draft: MemoryDraft,
        peerId: CorePeerId,
        sourceSession: SessionId?,
        actor: String,
        now: Long,
    ): MemoryId = withContext(DB_SINGLE_THREAD) {
        val id = MemoryId.generate()
        db.transactionWithResult {
            db.memoriesQueries.insertMemory(
                id = id.value,
                peer_id = peerId.value,
                kind = draft.kind.dbName(),
                content = draft.content,
                confidence = draft.confidence.dbName(),
                importance = draft.importance.toDouble(),
                created_at = now,
                updated_at = now,
                source_session = sourceSession?.value,
            )
            val rowid = fts.rowidForMemory(connection, id.value)
                ?: throw IllegalStateException("rowid missing for fresh memory $id")
            draft.tags.forEach { db.memory_tagsQueries.insertTag(id.value, it) }
            // 来源消息 FK 安全：消息可能尚未落库（异批到达）——不存在则跳过（与 appendSources 同策略）
            draft.sourceMessageIds.forEach { mid ->
                if (db.messagesQueries.selectMessageById(mid.value).executeAsOneOrNull() != null) {
                    db.memory_sourcesQueries.insertSource(id.value, mid.value)
                } else {
                    log.w { "createMemory: source message ${mid.value} not found; skipped (FK)" }
                }
            }
            db.memory_versionsQueries.insertVersion(
                id = newUlid(),
                memory_id = id.value,
                version_no = 1L,
                content = draft.content,
                confidence = draft.confidence.dbName(),
                change_kind = "created",
                change_note = draft.draftReason,
                created_at = now,
                actor = actor,
            )
            // FTS 同步点 ①：插入（与记忆写入同事务）
            fts.insert(connection, rowid, draft.content)
            id
        }
    }

    override suspend fun editMemoryContent(
        id: MemoryId,
        newContent: String,
        actor: String,
        changeKind: String,
        changeNote: String?,
        now: Long,
    ) = withContext(DB_SINGLE_THREAD) {
        db.transaction {
            val row = db.memoriesQueries.selectMemory(id.value).executeAsOneOrNull()
                ?: throw IllegalArgumentException("memory not found: $id")
            val rowid = fts.rowidForMemory(connection, id.value)
                ?: throw IllegalStateException("rowid missing for memory $id")
            // FTS 同步点 ③：编辑 = 先删旧值再写新值（两语句配对）
            fts.delete(connection, rowid, row.content)
            db.memoriesQueries.updateMemoryContent(newContent, now, id.value)
            fts.insert(connection, rowid, newContent)
            appendVersionLocked(id, newContent, row.confidence, changeKind, changeNote, now, actor)
        }
    }

    override suspend fun updateConfidence(
        id: MemoryId,
        confidence: Confidence,
        actor: String,
        changeNote: String?,
        now: Long,
    ) = withContext(DB_SINGLE_THREAD) {
        db.transaction {
            val row = db.memoriesQueries.selectMemory(id.value).executeAsOneOrNull()
                ?: throw IllegalArgumentException("memory not found: $id")
            db.memoriesQueries.updateMemoryConfidence(confidence.dbName(), now, id.value)
            appendVersionLocked(id, row.content, confidence.dbName(), "updated", changeNote, now, actor)
        }
    }

    override suspend fun appendSources(id: MemoryId, messageIds: List<MessageId>) =
        withContext(DB_SINGLE_THREAD) {
            messageIds.forEach { mid ->
                // FK 安全：来源消息可能尚未落库（记忆与消息异批到达）——不存在则跳过并告警，
                // 不让记忆整理因 FK 阻断（§7「记忆写入永不因向量/外围失败而失败」同理）
                val exists = db.messagesQueries.selectMessageById(mid.value).executeAsOneOrNull() != null
                if (exists) {
                    db.memory_sourcesQueries.insertSource(id.value, mid.value) // INSERT OR IGNORE 幂等
                } else {
                    log.w { "appendSources: message ${mid.value} not found; skipped (FK)" }
                }
            }
        }

    override suspend fun supersede(
        id: MemoryId,
        supersededBy: MemoryId,
        actor: String,
        changeNote: String?,
        now: Long,
    ) = withContext(DB_SINGLE_THREAD) {
        db.transaction {
            val row = db.memoriesQueries.selectMemory(id.value).executeAsOneOrNull()
                ?: throw IllegalArgumentException("memory not found: $id")
            db.memoriesQueries.markSuperseded(supersededBy.value, now, id.value)
            appendVersionLocked(id, row.content, row.confidence, "updated", changeNote, now, actor)
        }
    }

    override suspend fun softDelete(id: MemoryId, actor: String, changeNote: String?, now: Long) =
        withContext(DB_SINGLE_THREAD) {
            db.transaction {
                val row = db.memoriesQueries.selectMemory(id.value).executeAsOneOrNull()
                    ?: throw IllegalArgumentException("memory not found: $id")
                db.memoriesQueries.markDeleted(now, id.value)
                appendVersionLocked(id, row.content, row.confidence, "retracted", changeNote, now, actor)
            }
        }

    override suspend fun hardDelete(id: MemoryId) = withContext(DB_SINGLE_THREAD) {
        db.transaction {
            val row = db.memoriesQueries.selectMemory(id.value).executeAsOneOrNull() ?: return@transaction
            val rowid = fts.rowidForMemory(connection, id.value) ?: return@transaction
            // FTS 同步点 ②：硬删必须带旧值（external content 约束）
            fts.delete(connection, rowid, row.content)
            db.memoriesQueries.deleteMemoryCascade(id.value) // 子表 ON DELETE CASCADE
        }
        // 向量条目清理：尽力而为，不在记忆事务内（由调用方经 SearchIndexStore.deleteVector 处理）
    }

    override suspend fun markEmbedded(id: MemoryId, embeddedAt: Long) =
        withContext(DB_SINGLE_THREAD) { db.memoriesQueries.markEmbedded(embeddedAt, id.value) }

    override suspend fun findUnembedded(limit: Int): List<Memory> =
        withContext(DB_SINGLE_THREAD) {
            db.memoriesQueries.selectUnembedded(limit.toLong()).executeAsList().map { it.toModel() }
        }

    override suspend fun getMemory(id: MemoryId): Memory? = withContext(DB_SINGLE_THREAD) {
        db.memoriesQueries.selectMemory(id.value).executeAsOneOrNull()?.toModel()
    }

    override suspend fun getMemories(ids: Collection<MemoryId>): List<Memory> = withContext(DB_SINGLE_THREAD) {
        if (ids.isEmpty()) return@withContext emptyList()
        db.memoriesQueries.selectMemoriesByIds(ids.map { it.value }).executeAsList().map { it.toModel() }
    }

    override suspend fun getTags(memoryIds: Collection<MemoryId>): Map<MemoryId, Set<String>> =
        withContext(DB_SINGLE_THREAD) {
            if (memoryIds.isEmpty()) return@withContext emptyMap()
            val rows = db.memory_tagsQueries.selectTagsForMemories(memoryIds.map { it.value }).executeAsList()
            val acc = mutableMapOf<MemoryId, MutableSet<String>>()
            rows.forEach {
                val key = MemoryId(it.memory_id)
                acc.getOrPut(key) { mutableSetOf() }.add(it.tag)
            }
            acc
        }

    override suspend fun getSources(memoryId: MemoryId): List<SourceRef> = withContext(DB_SINGLE_THREAD) {
        db.memory_sourcesQueries.selectSourcesWithMessages(memoryId.value).executeAsList().map {
            SourceRef(
                messageId = MessageId(it.message_id),
                sessionId = SessionId(it.session_id),
                ts = it.ts,
                excerpt = it.content ?: "",
            )
        }
    }

    override suspend fun getVersions(memoryId: MemoryId): List<VersionRecord> = withContext(DB_SINGLE_THREAD) {
        db.memory_versionsQueries.selectVersionsForMemory(memoryId.value).executeAsList().map {
            VersionRecord(
                id = it.id,
                memoryId = MemoryId(it.memory_id),
                versionNo = it.version_no.toInt(),
                content = it.content,
                confidence = it.confidence.toConfidence(),
                changeKind = it.change_kind,
                changeNote = it.change_note,
                createdAt = it.created_at,
                actor = it.actor,
            )
        }
    }

    override suspend fun listMemories(
        peerId: CorePeerId,
        status: MemoryStatus?,
        kind: MemoryKind?,
    ): List<Memory> = withContext(DB_SINGLE_THREAD) {
        val rows = when {
            status == null && kind == null ->
                db.memoriesQueries.selectMemoriesByPeerAll(peerId.value).executeAsList()
            status != null && kind == null ->
                db.memoriesQueries.selectMemoriesByPeerStatus(peerId.value, status.dbName()).executeAsList()
            status == null && kind != null ->
                db.memoriesQueries.selectMemoriesByPeerKind(peerId.value, kind.dbName()).executeAsList()
            else ->
                db.memoriesQueries.selectMemoriesByPeerStatusKind(peerId.value, status!!.dbName(), kind!!.dbName()).executeAsList()
        }
        rows.map { it.toModel() }
    }

    override suspend fun findByTags(peerId: CorePeerId, tags: Collection<String>, limit: Int): List<Memory> =
        withContext(DB_SINGLE_THREAD) {
            if (tags.isEmpty()) return@withContext emptyList()
            val rows = db.memoriesQueries.selectByTags(peerId.value, tags.toList(), limit.toLong()).executeAsList()
            rows.map { it.toModel() }
        }

    override suspend fun findHighImportance(peerId: CorePeerId, minImportance: Float, limit: Int): List<Memory> =
        withContext(DB_SINGLE_THREAD) {
            db.memoriesQueries.selectHighImportance(peerId.value, minImportance.toDouble(), limit.toLong())
                .executeAsList()
                .map { it.toModel() }
        }

    override suspend fun logUsage(records: List<UsageRecord>) = withContext(DB_SINGLE_THREAD) {
        records.forEach { rec ->
            db.memory_usage_logQueries.insertUsage(
                id = newUlid(),
                memory_id = rec.memoryId.value,
                used_in = rec.usedIn,
                session_id = rec.sessionId?.value,
                score = rec.score.toDouble(),
                ts = rec.ts,
            )
        }
    }

    override suspend fun touchUsage(memoryIds: Collection<MemoryId>, now: Long) =
        withContext(DB_SINGLE_THREAD) {
            memoryIds.forEach { db.memoriesQueries.touchUsage(now, it.value) }
        }

    override suspend fun getUsageHistory(memoryId: MemoryId, limit: Int): List<UsageRecord> =
        withContext(DB_SINGLE_THREAD) {
            db.memory_usage_logQueries.selectUsageForMemory(memoryId.value, limit.toLong()).executeAsList().map {
                UsageRecord(
                    memoryId = MemoryId(it.memory_id),
                    usedIn = it.used_in,
                    sessionId = it.session_id?.let(::SessionId),
                    score = it.score?.toFloat() ?: 0f,
                    ts = it.ts,
                )
            }
        }

    /** 事务内已持锁状态下追加版本（version_no 原子分配）。 */
    private fun appendVersionLocked(
        id: MemoryId,
        content: String,
        confidence: String,
        changeKind: String,
        changeNote: String?,
        now: Long,
        actor: String,
    ) {
        val nextNo = db.memory_versionsQueries.nextVersionNo(id.value).executeAsOne()
        db.memory_versionsQueries.insertVersion(
            id = newUlid(),
            memory_id = id.value,
            version_no = nextNo,
            content = content,
            confidence = confidence,
            change_kind = changeKind,
            change_note = changeNote,
            created_at = now,
            actor = actor,
        )
    }

    // ---------- 冲突仲裁标注（M2-A：MEMORY-DESIGN §3.4 mark_conflict） ----------

    /**
     * mark_conflict 双向标注（memory_entities 自指对，M2 简化形态）：
     * 写 (A,B,'contradicts') 与 (B,A,'contradicts') 两行，entity_id 列承载对方记忆 id。
     * 幂等（INSERT OR IGNORE）；两条记忆内容/status 均不动。
     */
    override suspend fun markConflictPair(memoryIdA: MemoryId, memoryIdB: MemoryId, now: Long) =
        withContext(DB_SINGLE_THREAD) {
            if (memoryIdA == memoryIdB) return@withContext
            db.memory_entitiesQueries.insertMemoryEntity(memoryIdA.value, memoryIdB.value, ROLE_CONTRADICTS)
            db.memory_entitiesQueries.insertMemoryEntity(memoryIdB.value, memoryIdA.value, ROLE_CONTRADICTS)
        }

    /**
     * 双向冲突查询：role='contradicts' 且 from=memoryId OR to=memoryId（§3.4/§4 冲突共现）。
     * 残留兜底：结果过滤「对方记忆仍存在」（自删一方后孤行不外泄）；去重、剔除自身、升序。
     */
    override suspend fun findConflictingIds(memoryId: MemoryId): List<MemoryId> =
        withContext(DB_SINGLE_THREAD) {
            db.memory_entitiesQueries.selectContradictLinksRaw(memoryId.value, memoryId.value)
                .executeAsList()
                .map { if (it.memory_id == memoryId.value) it.entity_id else it.memory_id }
                .filter { it != memoryId.value }
                .distinct()
                .filter { other -> db.memoriesQueries.selectMemory(other).executeAsOneOrNull() != null }
                .map(::MemoryId)
                .sortedBy { it.value }
        }

    override suspend fun getMemoryEntities(memoryId: MemoryId): List<MemoryEntityRef> =
        withContext(DB_SINGLE_THREAD) {
            db.memory_entitiesQueries.selectMemoryEntitiesForMemory(memoryId.value).executeAsList().map {
                MemoryEntityRef(
                    memoryId = MemoryId(it.memory_id),
                    entityId = it.entity_id,
                    role = it.role,
                )
            }
        }

    override suspend fun findConflictPairs(peerId: CorePeerId): List<Pair<MemoryId, MemoryId>> =
        withContext(DB_SINGLE_THREAD) {
            db.memory_entitiesQueries.selectConflictPairsByPeer(peerId.value, peerId.value)
                .executeAsList()
                .map { MemoryId(it.memory_id) to MemoryId(it.entity_id) }
                .distinctBy { (a, b) -> listOf(a.value, b.value).sorted() }
        }

    // ---------- 记忆维护（M3-C：MEMORY-DESIGN §3.5 T2 MaintenanceJob） ----------

    override suspend fun findArchiveCandidates(cutoffMs: Long, maxImportance: Float, limit: Int): List<Memory> =
        withContext(DB_SINGLE_THREAD) {
            db.memoriesQueries.selectArchiveCandidates(
                importance = maxImportance.toDouble(),
                updated_at = cutoffMs,
                last_used_at = cutoffMs,
                value_ = limit.toLong(),
            ).executeAsList().map { it.toModel() }
        }

    /**
     * 自动归档（事务）：status→archived + updated_at 刷新 + 版本链追加。
     * change_kind='maintenance'（S8 白名单）、actor='maintenance'；
     * FTS 词条保留（status 变化不同步 FTS，§2.3），last_used_at/use_count 不动。
     */
    override suspend fun archiveMemory(id: MemoryId, changeNote: String?, now: Long) =
        withContext(DB_SINGLE_THREAD) {
            db.transaction {
                val row = db.memoriesQueries.selectMemory(id.value).executeAsOneOrNull()
                    ?: throw IllegalArgumentException("memory not found: $id")
                db.memoriesQueries.markArchived(now, id.value)
                appendVersionLocked(id, row.content, row.confidence, "maintenance", changeNote, now, ACTOR_MAINTENANCE)
            }
        }
}

/**
 * ConflictLookupPort 正式实现（M2-CONTRACT：落点 memory_entities(role='contradicts') 双向查询，
 * 适配器放 store 层）。宿主装配：`ConflictLookupPortImpl(jdbcMemoryStore)`。
 * 基于 [MemoryStore.findConflictingIds] 端口方法而非具体 JDBC 类，fake store 测试亦可复用。
 */
class ConflictLookupPortImpl(
    private val store: MemoryStore,
) : com.goto.memory.retriever.ConflictLookupPort {
    override suspend fun findConflictIds(memoryId: String): List<String> =
        store.findConflictingIds(MemoryId(memoryId)).map { it.value }
}

// ---------- 行映射（store/mapping 职责，M1 内联在此） ----------

internal fun MemoryKind.dbName() = when (this) {
    MemoryKind.EPISODIC -> "episodic"
    MemoryKind.SEMANTIC -> "semantic"
    MemoryKind.PROCEDURAL -> "procedural"
    MemoryKind.USER_MODEL -> "user_model"
}

internal fun Confidence.dbName() = when (this) {
    Confidence.USER_STATED -> "user_stated"
    Confidence.INFERRED -> "inferred"
    Confidence.SYNTHESIZED -> "synthesized"
}

internal fun MemoryStatus.dbName() = when (this) {
    MemoryStatus.ACTIVE -> "active"
    MemoryStatus.SUPERSEDED -> "superseded"
    MemoryStatus.ARCHIVED -> "archived"
    MemoryStatus.DELETED -> "deleted"
}

internal fun String.toKind(): MemoryKind = when (this) {
    "episodic" -> MemoryKind.EPISODIC
    "semantic" -> MemoryKind.SEMANTIC
    "procedural" -> MemoryKind.PROCEDURAL
    "user_model" -> MemoryKind.USER_MODEL
    else -> throw IllegalArgumentException("unknown kind: $this")
}

internal fun String.toConfidence(): Confidence = when (this) {
    "user_stated" -> Confidence.USER_STATED
    "inferred" -> Confidence.INFERRED
    "synthesized" -> Confidence.SYNTHESIZED
    else -> throw IllegalArgumentException("unknown confidence: $this")
}

internal fun String.toStatus(): MemoryStatus = when (this) {
    "active" -> MemoryStatus.ACTIVE
    "superseded" -> MemoryStatus.SUPERSEDED
    "archived" -> MemoryStatus.ARCHIVED
    "deleted" -> MemoryStatus.DELETED
    else -> throw IllegalArgumentException("unknown status: $this")
}

internal fun Memories.toModel(tags: Set<String> = emptySet()): Memory = Memory(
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
