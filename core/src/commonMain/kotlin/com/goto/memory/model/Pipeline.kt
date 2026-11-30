package com.goto.memory.model

/** 消息（gateway 落库后供 processor 提取，DESIGN.md §3.1 messages 表）。 */
data class ChatMessage(
    val id: MessageId,
    val sessionId: SessionId,
    val peerId: CorePeerId,
    val direction: String,      // inbound|outbound
    val msgType: String,        // text|image|voice|file|system
    val content: String?,       // 文本内容或 ASR 转写
    val ts: Long,
)

/** 提取批次的输入（MEMORY-DESIGN §3.2 MessageBatch）。 */
data class MessageBatch(
    val sessionId: SessionId,
    val peerId: CorePeerId,
    val fromTs: Long,
    val uptoTs: Long,
    val messages: List<ChatMessage>,
    /** 上一会话摘要（仅供理解上下文，禁止从中提取）。 */
    val prevSummary: String?,
    val peerDisplayName: String?,
    val botName: String = "助手",
)

/** 整理报告：每条 draft 的处理结果（§3.4 落库与报告）。 */
data class ConsolidationReport(
    val draft: MemoryDraft,
    val action: String,          // created|merged|superseded|duplicate_dropped|marked_conflict|rejected
    val targetMemoryId: MemoryId?,
    val rationale: String,
)
