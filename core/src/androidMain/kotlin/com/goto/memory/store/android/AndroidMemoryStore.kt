package com.goto.memory.store.android

import co.touchlab.kermit.Logger
import com.goto.memory.db.AppDatabase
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
import com.goto.memory.store.ACTOR_MAINTENANCE
import com.goto.memory.store.ANDROID_DB_SINGLE_THREAD
import com.goto.memory.store.FtsSupport
import com.goto.memory.store.ROLE_CONTRADICTS
import com.goto.memory.store.dbName
import com.goto.memory.store.ports.MemoryEntityRef
import com.goto.memory.store.ports.MemoryStore
import com.goto.memory.store.toConfidence
import com.goto.memory.store.toModel
import kotlinx.coroutines.withContext

private val log = Logger.withTag("memory")

/**
 * MemoryStore 的 Android 实现。
 *
 * 与 jvmMain `JdbcMemoryStore` 逐方法等价（SQLDelight Queries 调用方式完全相同），
 * 差异只有两点：
 * 1. SQL 下发载体——[FtsSupport] 用 Android 实现（SupportSQLiteDatabase）；
 * 2. 调度器——统一走 [ANDROID_DB_SINGLE_THREAD]（单连接上事务不可交叠）。
 *
 * 关键事务语义（MEMORY-DESIGN §2.6 / §2.3）：
 * - [createMemory]：memories + memory_tags + memory_sources + memory_versions + FTS 词条，
 *   **单事务原子**。FTS 必须用 `fts.insertSync`（Sync 版）——`db.transaction {}` 不是挂起
 *   上下文，suspend 方法调不进来；而 FTS 同步必须与记忆写入同事务；
 * - FTS 三同步点：插入（createMemory）/ 编辑（先删旧值再写新值）/ 硬删（delete 带旧值）；
 * - status 变化（softDelete/supersede/archive）**不同步 FTS**，检索侧按 status='active' 过滤；
 * - CHECK 违例（importance 越界 / 枚举脏值）抛异常 → 事务整体回滚，四表无残留。
 */
class AndroidMemoryStore(
    private val db: AppDatabase,
    private val fts: FtsSupport,
) : MemoryStore {

    // ---------- 写入 ----------

    override suspend fun createMemory(
        draft: MemoryDraft,
        peerId: CorePeerId,
        sourceSession: SessionId?,
        actor: String,
        now: Long,
    ): MemoryId = withContext(ANDROID_DB_SINGLE_THREAD) {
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
            val rowid = fts.rowidForMemorySync(id.value)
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
            // FTS 同步点 ①：插入（与记忆写入同事务；必须用 Sync 版）
            fts.insertSync(rowid, draft.content)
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
    ) = withContext(ANDROID_DB_SINGLE_THREAD) {
        db.transaction {
            val row = db.memoriesQueries.selectMemory(id.value).executeAsOneOrNull()
                ?: throw IllegalArgumentException("memory not found: $id")
            val rowid = fts.rowidForMemorySync(id.value)
                ?: throw IllegalStateException("rowid missing for memory $id")
            // FTS 同步点 ③：编辑 = 先删旧值再写新值（两语句配对）
            fts.deleteSync(rowid, row.content)
            db.memoriesQueries.updateMemoryContent(newContent, now, id.value)
            fts.insertSync(rowid, newContent)
            appendVersionLocked(id, newContent, row.confidence, changeKind, changeNote, now, actor)
        }
    }

    override suspend fun updateConfidence(
        id: MemoryId,
        confidence: Confidence,
        actor: String,
        changeNote: String?,
        now: Long,
    ) = withContext(ANDROID_DB_SINGLE_THREAD) {
        db.transaction {
            val row = db.memoriesQueries.selectMemory(id.value).executeAsOneOrNull()
                ?: throw IllegalArgumentException("memory not found: $id")
            db.memoriesQueries.updateMemoryConfidence(confidence.dbName(), now, id.value)
            appendVersionLocked(id, row.content, confidence.dbName(), "updated", changeNote, now, actor)
        }
    }

    override suspend fun appendSources(id: MemoryId, messageIds: List<MessageId>) =
        withContext(ANDROID_DB_SINGLE_THREAD) {
            messageIds.forEach { mid ->
                // FK 安全：来源消息可能尚未落库——不存在则跳过并告警（§7 记忆写入永不因外围失败而失败）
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
    ) = withContext(ANDROID_DB_SINGLE_THREAD) {
        db.transaction {
            val row = db.memoriesQueries.selectMemory(id.value).executeAsOneOrNull()
                ?: throw IllegalArgumentException("memory not found: $id")
            db.memoriesQueries.markSuperseded(supersededBy.value, now, id.value)
            appendVersionLocked(id, row.content, row.confidence, "updated", changeNote, now, actor)
        }
    }

    override suspend fun softDelete(id: MemoryId, actor: String, changeNote: String?, now: Long) =
        withContext(ANDROID_DB_SINGLE_THREAD) {
            db.transaction {
                val row = db.memoriesQueries.selectMemory(id.value).executeAsOneOrNull()
                    ?: throw IllegalArgumentException("memory not found: $id")
                db.memoriesQueries.markDeleted(now, id.value)
                appendVersionLocked(id, row.content, row.confidence, "retracted", changeNote, now, actor)
            }
        }

    override suspend fun hardDelete(id: MemoryId) = withContext(ANDROID_DB_SINGLE_THREAD) {
        db.transaction {
            val row = db.memoriesQueries.selectMemory(id.value).executeAsOneOrNull() ?: return@transaction
            val rowid = fts.rowidForMemorySync(id.value) ?: return@transaction
            // FTS 同步点 ②：硬删必须带旧值（external content 约束）
            fts.deleteSync(rowid, row.content)
            db.memoriesQueries.deleteMemoryCascade(id.value) // 子表 ON DELETE CASCADE
        }
        // 向量条目清理：尽力而为，不在记忆事务内（由调用方经 SearchIndexStore.deleteVector 处理）
    }

    override suspend fun markEmbedded(id: MemoryId, embeddedAt: Long) =
        withContext(ANDROID_DB_SINGLE_THREAD) {
            db.memoriesQueries.markEmbedded(embeddedAt, id.value)
            Unit
        }

    override suspend fun findUnembedded(limit: Int): List<Memory> =
        withContext(ANDROID_DB_SINGLE_THREAD) {
            db.memoriesQueries.selectUnembedded(limit.toLong()).executeAsList().map { it.toModel() }
        }

    // ---------- 读取 ----------

    override suspend fun getMemory(id: MemoryId): Memory? = withContext(ANDROID_DB_SINGLE_THREAD) {
        db.memoriesQueries.selectMemory(id.value).executeAsOneOrNull()?.toModel()
    }

    override suspend fun getMemories(ids: Collection<MemoryId>): List<Memory> = withContext(ANDROID_DB_SINGLE_THREAD) {
        if (ids.isEmpty()) return@withContext emptyList()
        db.memoriesQueries.selectMemoriesByIds(ids.map { it.value }).executeAsList().map { it.toModel() }
    }

    override suspend fun getTags(memoryIds: Collection<MemoryId>): Map<MemoryId, Set<String>> =
        withContext(ANDROID_DB_SINGLE_THREAD) {
            if (memoryIds.isEmpty()) return@withContext emptyMap()
            val rows = db.memory_tagsQueries.selectTagsForMemories(memoryIds.map { it.value }).executeAsList()
            val acc = mutableMapOf<MemoryId, MutableSet<String>>()
            rows.forEach {
                val key = MemoryId(it.memory_id)
                acc.getOrPut(key) { mutableSetOf() }.add(it.tag)
            }
            acc
        }

    override suspend fun getSources(memoryId: MemoryId): List<SourceRef> = withContext(ANDROID_DB_SINGLE_THREAD) {
        db.memory_sourcesQueries.selectSourcesWithMessages(memoryId.value).executeAsList().map {
            SourceRef(
                messageId = MessageId(it.message_id),
                sessionId = SessionId(it.session_id),
                ts = it.ts,
                excerpt = it.content ?: "",
            )
        }
    }

    override suspend fun getVersions(memoryId: MemoryId): List<VersionRecord> = withContext(ANDROID_DB_SINGLE_THREAD) {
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
    ): List<Memory> = withContext(ANDROID_DB_SINGLE_THREAD) {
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
        withContext(ANDROID_DB_SINGLE_THREAD) {
            if (tags.isEmpty()) return@withContext emptyList()
            db.memoriesQueries.selectByTags(peerId.value, tags.toList(), limit.toLong())
                .executeAsList().map { it.toModel() }
        }

    override suspend fun findHighImportance(peerId: CorePeerId, minImportance: Float, limit: Int): List<Memory> =
        withContext(ANDROID_DB_SINGLE_THREAD) {
            db.memoriesQueries.selectHighImportance(peerId.value, minImportance.toDouble(), limit.toLong())
                .executeAsList()
                .map { it.toModel() }
        }

    // ---------- 使用记录 ----------

    override suspend fun logUsage(records: List<UsageRecord>) = withContext(ANDROID_DB_SINGLE_THREAD) {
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
        withContext(ANDROID_DB_SINGLE_THREAD) {
            memoryIds.forEach { db.memoriesQueries.touchUsage(now, it.value) }
        }

    override suspend fun getUsageHistory(memoryId: MemoryId, limit: Int): List<UsageRecord> =
        withContext(ANDROID_DB_SINGLE_THREAD) {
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

    // ---------- 冲突仲裁标注（M2-A） ----------

    override suspend fun markConflictPair(memoryIdA: MemoryId, memoryIdB: MemoryId, now: Long) =
        withContext(ANDROID_DB_SINGLE_THREAD) {
            if (memoryIdA == memoryIdB) return@withContext
            db.memory_entitiesQueries.insertMemoryEntity(memoryIdA.value, memoryIdB.value, ROLE_CONTRADICTS)
            db.memory_entitiesQueries.insertMemoryEntity(memoryIdB.value, memoryIdA.value, ROLE_CONTRADICTS)
        }

    override suspend fun findConflictingIds(memoryId: MemoryId): List<MemoryId> =
        withContext(ANDROID_DB_SINGLE_THREAD) {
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
        withContext(ANDROID_DB_SINGLE_THREAD) {
            db.memory_entitiesQueries.selectMemoryEntitiesForMemory(memoryId.value).executeAsList().map {
                MemoryEntityRef(
                    memoryId = MemoryId(it.memory_id),
                    entityId = it.entity_id,
                    role = it.role,
                )
            }
        }

    override suspend fun findConflictPairs(peerId: CorePeerId): List<Pair<MemoryId, MemoryId>> =
        withContext(ANDROID_DB_SINGLE_THREAD) {
            db.memory_entitiesQueries.selectConflictPairsByPeer(peerId.value, peerId.value)
                .executeAsList()
                .map { MemoryId(it.memory_id) to MemoryId(it.entity_id) }
                .distinctBy { (a, b) -> listOf(a.value, b.value).sorted() }
        }

    // ---------- 记忆维护（M3-C） ----------

    override suspend fun findArchiveCandidates(cutoffMs: Long, maxImportance: Float, limit: Int): List<Memory> =
        withContext(ANDROID_DB_SINGLE_THREAD) {
            db.memoriesQueries.selectArchiveCandidates(
                importance = maxImportance.toDouble(),
                updated_at = cutoffMs,
                last_used_at = cutoffMs,
                value_ = limit.toLong(),
            ).executeAsList().map { it.toModel() }
        }

    /**
     * 自动归档（事务）：status→archived + updated_at 刷新 + 版本链追加。
     * change_kind='maintenance'、actor='maintenance'；
     * FTS 词条保留（status 变化不同步 FTS，§2.3），last_used_at/use_count 不动。
     */
    override suspend fun archiveMemory(id: MemoryId, changeNote: String?, now: Long) =
        withContext(ANDROID_DB_SINGLE_THREAD) {
            db.transaction {
                val row = db.memoriesQueries.selectMemory(id.value).executeAsOneOrNull()
                    ?: throw IllegalArgumentException("memory not found: $id")
                db.memoriesQueries.markArchived(now, id.value)
                appendVersionLocked(id, row.content, row.confidence, "maintenance", changeNote, now, ACTOR_MAINTENANCE)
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
}