package com.goto.memory.store.android

import com.goto.memory.db.AppDatabase
import com.goto.memory.model.ChatMessage
import com.goto.memory.model.CorePeerId
import com.goto.memory.model.SessionId
import com.goto.memory.store.ANDROID_DB_SINGLE_THREAD
import com.goto.memory.store.ports.MessageStore
import com.goto.memory.store.toInfo
import com.goto.memory.store.toModel
import kotlinx.coroutines.withContext

/**
 * MessageStore 的 Android 实现（gateway 落库 + processor 批次组装/游标）。
 *
 * 与 jvmMain `JdbcMessageStore` 逻辑逐方法等价：SQLDelight 生成代码在 commonMain，
 * Queries 的调用方式与 JVM 完全相同，差异只在下发的 driver（AndroidSqliteDriver）。
 * 因此这里不做任何 SQL 改写，只把调度器换成 Android 的单线程调度器。
 *
 * 事务边界（MEMORY-DESIGN §2.6）：
 * - 单条消息落库 = 单个小事务（高频写入）；
 * - 会话状态迁移与提取游标更新 = 单条 UPDATE 自带幂等条件，无需显式事务。
 */
class AndroidMessageStore(
    private val db: AppDatabase,
) : MessageStore {

    override suspend fun ensurePeer(peerId: CorePeerId, displayName: String?, isSelf: Boolean, now: Long) =
        withContext(ANDROID_DB_SINGLE_THREAD) {
            db.peersQueries.insertPeer(peerId.value, displayName, now, if (isSelf) 1L else 0L)
            Unit
        }

    override suspend fun createSession(peerId: CorePeerId, now: Long): SessionId =
        withContext(ANDROID_DB_SINGLE_THREAD) {
            val id = SessionId.generate()
            db.sessionsQueries.insertSession(id.value, peerId.value, now, now)
            id
        }

    override suspend fun getOrCreateSession(peerId: CorePeerId, now: Long): SessionId =
        withContext(ANDROID_DB_SINGLE_THREAD) {
            // 仅复用非 archived 的最新会话（archived = 冷启动归档，Q11：新对话开新会话）
            val latest = db.sessionsQueries.selectLatestForPeer(peerId.value).executeAsOneOrNull()
            if (latest != null && latest.state != "archived") {
                return@withContext SessionId(latest.id)
            }
            val id = SessionId.generate()
            db.sessionsQueries.insertSession(id.value, peerId.value, now, now)
            id
        }

    override suspend fun appendMessage(message: ChatMessage, rawJson: String?) =
        withContext(ANDROID_DB_SINGLE_THREAD) {
            db.transaction {
                db.messagesQueries.insertMessage(
                    id = message.id.value,
                    session_id = message.sessionId.value,
                    peer_id = message.peerId.value,
                    direction = message.direction,
                    msg_type = message.msgType,
                    content = message.content,
                    media_ref = null,
                    ts = message.ts,
                    raw_json = rawJson,
                )
                // 会话活跃时间单调推进（Q11 状态机 / T2 兜底扫描基准）
                db.sessionsQueries.touchSession(message.ts, message.sessionId.value, message.ts)
            }
        }

    override suspend fun appendMessages(messages: List<ChatMessage>) {
        // 只追加层，允许重试续传（每条独立小事务 §2.6）
        messages.forEach { appendMessage(it, null) }
    }

    override suspend fun getMessages(sessionId: SessionId, fromTs: Long, uptoTs: Long): List<ChatMessage> =
        withContext(ANDROID_DB_SINGLE_THREAD) {
            db.messagesQueries.selectBySessionRange(sessionId.value, fromTs, uptoTs)
                .executeAsList().map { it.toModel() }
        }

    override suspend fun getSessionMessages(sessionId: SessionId): List<ChatMessage> =
        withContext(ANDROID_DB_SINGLE_THREAD) {
            db.messagesQueries.selectBySession(sessionId.value).executeAsList().map { it.toModel() }
        }

    override suspend fun getSession(sessionId: SessionId): MessageStore.SessionInfo? =
        withContext(ANDROID_DB_SINGLE_THREAD) {
            db.sessionsQueries.selectSession(sessionId.value).executeAsOneOrNull()?.toInfo()
        }

    override suspend fun listSessions(state: String?): List<MessageStore.SessionInfo> =
        withContext(ANDROID_DB_SINGLE_THREAD) {
            if (state == null) {
                db.sessionsQueries.selectAllSessions().executeAsList().map { it.toInfo() }
            } else {
                db.sessionsQueries.selectSessionsByState(state).executeAsList().map { it.toInfo() }
            }
        }

    override suspend fun findExpiredActiveSessions(nowMs: Long, warmGapMs: Long): List<MessageStore.SessionInfo> =
        withContext(ANDROID_DB_SINGLE_THREAD) {
            db.sessionsQueries.selectExpiredActive(nowMs - warmGapMs).executeAsList().map { it.toInfo() }
        }

    override suspend fun updateSessionState(sessionId: SessionId, state: String, lastMsgAt: Long?) =
        withContext(ANDROID_DB_SINGLE_THREAD) {
            db.sessionsQueries.updateSessionState(state, lastMsgAt, sessionId.value)
            Unit
        }

    override suspend fun updateSessionSummary(sessionId: SessionId, summary: String) =
        withContext(ANDROID_DB_SINGLE_THREAD) {
            db.sessionsQueries.updateSessionSummary(summary, sessionId.value)
            Unit
        }

    override suspend fun advanceExtractionCursor(sessionId: SessionId, uptoTs: Long, now: Long): Boolean =
        withContext(ANDROID_DB_SINGLE_THREAD) {
            db.transactionWithResult {
                val before = db.sessionsQueries.selectSession(sessionId.value).executeAsOneOrNull()
                    ?.extracted_upto_ts
                db.sessionsQueries.advanceExtractionCursor(uptoTs, now, sessionId.value, uptoTs)
                // 幂等：仅当游标确实前移（before 为 NULL 或更小）才算推进（§3.5）
                (before == null || before < uptoTs)
            }
        }
}