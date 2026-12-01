package com.goto.memory.store

import com.goto.memory.db.AppDatabase
import com.goto.memory.model.ChatMessage
import com.goto.memory.model.CorePeerId
import com.goto.memory.model.MessageId
import com.goto.memory.model.SessionId
import com.goto.memory.store.ports.MessageStore
import com.goto.memory.store.DB_SINGLE_THREAD
import kotlinx.coroutines.withContext

/**
 * MessageStore JVM 实现（gateway 落库 + processor 批次组装/游标）。
 * 事务边界（§2.6）：单条消息=小事务；游标推进=单条 UPDATE 自带幂等条件。
 */
class JdbcMessageStore(private val db: AppDatabase) : MessageStore {

    override suspend fun ensurePeer(peerId: CorePeerId, displayName: String?, isSelf: Boolean, now: Long) =
        withContext(DB_SINGLE_THREAD) {
            db.peersQueries.insertPeer(peerId.value, displayName, now, if (isSelf) 1L else 0L)
        }

    override suspend fun createSession(peerId: CorePeerId, now: Long): SessionId =
        withContext(DB_SINGLE_THREAD) {
            val id = SessionId.generate()
            db.sessionsQueries.insertSession(id.value, peerId.value, now, now)
            id
        }

    override suspend fun getOrCreateSession(peerId: CorePeerId, now: Long): SessionId =
        withContext(DB_SINGLE_THREAD) {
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
        withContext(DB_SINGLE_THREAD) {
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
        messages.forEach { appendMessage(it, null) } // 只追加层，允许重试续传（每条独立小事务 §2.6）
    }

    override suspend fun getMessages(sessionId: SessionId, fromTs: Long, uptoTs: Long): List<ChatMessage> =
        withContext(DB_SINGLE_THREAD) {
            db.messagesQueries.selectBySessionRange(sessionId.value, fromTs, uptoTs)
                .executeAsList().map { it.toModel() }
        }

    override suspend fun getSessionMessages(sessionId: SessionId): List<ChatMessage> =
        withContext(DB_SINGLE_THREAD) {
            db.messagesQueries.selectBySession(sessionId.value).executeAsList().map { it.toModel() }
        }

    override suspend fun getSession(sessionId: SessionId): MessageStore.SessionInfo? =
        withContext(DB_SINGLE_THREAD) {
            db.sessionsQueries.selectSession(sessionId.value).executeAsOneOrNull()?.toInfo()
        }

    override suspend fun listSessions(state: String?): List<MessageStore.SessionInfo> =
        withContext(DB_SINGLE_THREAD) {
            if (state == null) {
                db.sessionsQueries.selectAllSessions().executeAsList().map { it.toInfo() }
            } else {
                db.sessionsQueries.selectSessionsByState(state).executeAsList().map { it.toInfo() }
            }
        }

    override suspend fun findExpiredActiveSessions(nowMs: Long, warmGapMs: Long): List<MessageStore.SessionInfo> =
        withContext(DB_SINGLE_THREAD) {
            db.sessionsQueries.selectExpiredActive(nowMs - warmGapMs).executeAsList().map { it.toInfo() }
        }

    override suspend fun updateSessionState(sessionId: SessionId, state: String, lastMsgAt: Long?) =
        withContext(DB_SINGLE_THREAD) {
            db.sessionsQueries.updateSessionState(state, lastMsgAt, sessionId.value)
        }

    override suspend fun updateSessionSummary(sessionId: SessionId, summary: String) =
        withContext(DB_SINGLE_THREAD) {
            db.sessionsQueries.updateSessionSummary(summary, sessionId.value)
        }

    override suspend fun advanceExtractionCursor(sessionId: SessionId, uptoTs: Long, now: Long): Boolean =
        withContext(DB_SINGLE_THREAD) {
            db.transactionWithResult {
                val before = db.sessionsQueries.selectSession(sessionId.value).executeAsOneOrNull()
                    ?.extracted_upto_ts
                db.sessionsQueries.advanceExtractionCursor(uptoTs, now, sessionId.value, uptoTs)
                // 幂等：仅当游标确实前移（before 为 NULL 或更小）才算推进（§3.5）
                (before == null || before < uptoTs)
            }
        }
}

internal fun com.goto.memory.db.Messages.toModel() = ChatMessage(
    id = MessageId(id),
    sessionId = SessionId(session_id),
    peerId = CorePeerId(peer_id),
    direction = direction,
    msgType = msg_type,
    content = content,
    ts = ts,
)

internal fun com.goto.memory.db.Sessions.toInfo() = MessageStore.SessionInfo(
    id = SessionId(id),
    peerId = CorePeerId(peer_id),
    startedAt = started_at,
    lastMsgAt = last_msg_at,
    state = state,
    summary = summary,
    extractedUptoTs = extracted_upto_ts,
    extractedAt = extracted_at,
)
