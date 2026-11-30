package com.goto.memory.store.ports

import com.goto.memory.model.ChatMessage
import com.goto.memory.model.CorePeerId
import com.goto.memory.model.MessageId
import com.goto.memory.model.SessionId

/**
 * 消息/会话写入（gateway 落库用 + processor 批次组装与游标推进）。
 *
 * 事务边界（MEMORY-DESIGN §2.6）：
 * - 单条消息落库 = 单个小事务（高频写入）；
 * - 会话状态迁移与提取游标更新 = 单事务（同一 update 完成，避免中途重启读到不一致）。
 */
interface MessageStore {

    // ---------- peers / sessions ----------

    /** 创建 peer（INSERT OR IGNORE 幂等，单人库重复创建无副作用）。 */
    suspend fun ensurePeer(peerId: CorePeerId, displayName: String?, isSelf: Boolean, now: Long)

    /**
     * 开启会话（active），返回 [SessionId]。
     * 先 ensurePeer 再插入 sessions（FK 约束要求 peer 存在）。
     */
    suspend fun createSession(peerId: CorePeerId, now: Long): SessionId

    /** 会话存在则原样返回，否则创建。 */
    suspend fun getOrCreateSession(peerId: CorePeerId, now: Long): SessionId

    // ---------- 消息落库 ----------

    /** 写入一条消息（单条小事务）；同 id 重复写入幂等忽略。 */
    suspend fun appendMessage(message: ChatMessage, rawJson: String?)

    /** 批量写入（逐条小事务，任一条失败不回滚已写入的——原始记录层只追加，允许重试续传）。 */
    suspend fun appendMessages(messages: List<ChatMessage>)

    // ---------- 读取（processor 组装 MessageBatch / gateway 回放） ----------

    /** 会话内消息（ts 升序），[fromTs, uptoTs] 闭区间。 */
    suspend fun getMessages(sessionId: SessionId, fromTs: Long, uptoTs: Long): List<ChatMessage>

    /** 会话全部消息（ts 升序）。 */
    suspend fun getSessionMessages(sessionId: SessionId): List<ChatMessage>

    /** 会话元数据。 */
    data class SessionInfo(
        val id: SessionId,
        val peerId: CorePeerId,
        val startedAt: Long,
        val lastMsgAt: Long,
        val state: String,          // active|warm|archived
        val summary: String?,
        val extractedUptoTs: Long?, // 幂等游标：已提取消息上界（NULL=从未提取）
        val extractedAt: Long?,     // 最近一次提取完成时间
    )

    suspend fun getSession(sessionId: SessionId): SessionInfo?

    /** 按状态过滤的会话列表（last_msg_at 降序），T2 定时兜底扫描用。 */
    suspend fun listSessions(state: String? = null): List<SessionInfo>

    /** T2 兜底扫描（§3.5）：state='active' 且静默超过 warmGapMs 的会话。 */
    suspend fun findExpiredActiveSessions(nowMs: Long, warmGapMs: Long): List<SessionInfo>

    // ---------- 状态机与提取游标（Q11 / §3.5） ----------

    /**
     * 状态迁移 active→warm→archived（不校验迁移动作合法性——状态机规则归 gateway，
     * 这里只落库）。落 last_msg_at 可选更新（回归保温时 gateway 顺手推进）。
     */
    suspend fun updateSessionState(sessionId: SessionId, state: String, lastMsgAt: Long?)

    /** 归档摘要写入（compact/归档时生成）。 */
    suspend fun updateSessionSummary(sessionId: SessionId, summary: String)

    /**
     * 提取游标推进（§3.5 幂等）：extracted_upto_ts=uptoTs、extracted_at=now。
     * 仅当新游标 > 现有游标才推进（防旧批次乱序回写）；无既有游标（NULL）直接写。
     * 返回是否实际推进。
     */
    suspend fun advanceExtractionCursor(sessionId: SessionId, uptoTs: Long, now: Long): Boolean
}
