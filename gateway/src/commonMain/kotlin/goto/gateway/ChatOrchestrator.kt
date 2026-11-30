package goto.gateway

import com.goto.memory.MemoryEngine
import com.goto.memory.model.ChatMessage
import com.goto.memory.model.CorePeerId
import com.goto.memory.model.MessageId
import com.goto.memory.model.RetrievalQuery
import com.goto.memory.model.SessionId
import com.goto.memory.llm.ChatDelta
import com.goto.memory.llm.ChatMessageDto
import com.goto.memory.llm.ChatRequest
import com.goto.memory.llm.ChatResponse
import com.goto.memory.llm.LlmClient
import com.goto.memory.llm.ToolCall
import goto.channel.ChannelAdapter
import goto.channel.ContentPart
import goto.channel.InboundListener
import goto.channel.InboundMessage
import goto.channel.OutboundMessage
import goto.channel.PeerId
import goto.channel.SendReceipt
import co.touchlab.kermit.Logger
import com.goto.memory.model.newUlid
import kotlinx.coroutines.flow.Flow
import kotlinx.serialization.json.put

/**
 * 单轮编排（DESIGN.md §5 ChatOrchestrator；GATEWAY-DESIGN 流程）：
 * 入站 → 落库 → Q11 会话判定 → 检索注入 → LLM（tools 循环）→ 回复 → 落库 → compact。
 */
class ChatOrchestrator(
    private val engine: MemoryEngine,
    private val llm: LlmClient,
    private val tools: MemoryToolHandlers,
    private val config: GatewayConfig = GatewayConfig(),
    private val persona: Persona = Persona(),
) {
    private val log = Logger.withTag("gateway")

    /**
     * 处理一条入站消息，返回完整回复文本（gateway 由 EchoBot/服务器调用）。
     * 每个步骤的失败语义：原始消息已落库（只追加），LLM 失败向上抛由调用方决定重试/致歉。
     */
    suspend fun runTurn(
        inbound: InboundMessage,
        session: SessionId,
        peerDisplayName: String?,
        sendMessage: suspend (OutboundMessage) -> List<SendReceipt>,
    ): String {
        val peer = CorePeerId(inbound.peerId.value)
        val now = System.currentTimeMillis()
        val userText = inbound.parts.filterIsInstance<ContentPart.Text>().joinToString("\n") { it.text }
            .ifBlank { "[非文本消息]" }

        // 1) 原始消息落库（只追加，channel 消息 id 做幂等键）
        engine.messageStore.appendMessage(
            ChatMessage(
                id = inbound.id?.let { MessageId(it.value) } ?: MessageId(newUlid()),
                sessionId = session,
                peerId = peer,
                direction = "inbound",
                msgType = "text",
                content = userText,
                ts = inbound.timestampMs ?: now,
            ),
            rawJson = inbound.raw.toString(),
        )

        // 2) 检索注入（Q8 通道 1：自动注入）
        val query = RetrievalQuery(
            peerId = peer,
            queryText = userText,
            topN = config.retrievalTopN,
        )
        val hits = runCatching { engine.retrieve(query, usedIn = "injection", sessionId = session) }
            .getOrElse { log.w { "retrieve failed: ${it.message}" }; emptyList() }
        val memoryBlock = runCatching {
            engine.buildContextBlock(hits, currentSessionText = userText, contextWindowTokens = config.contextWindowTokens)
        }.getOrElse { log.w { "context build failed: ${it.message}" }; null }

        // 3) 组装 messages：人格 + 记忆块 + 原文窗口
        val systemPrompt = persona.systemPrompt
            .replace("{bot_name}", persona.name) +
            (memoryBlock?.let { "\n\n$it" } ?: "")
        val recent = engine.messageStore.getSessionMessages(session)
            .takeLast(config.recentWindowMessages)
        val history = recent.dropLast(1).map { msg ->
            ChatMessageDto(
                role = if (msg.direction == "inbound") "user" else "assistant",
                content = msg.content ?: "",
            )
        }
        val messages = ArrayList<ChatMessageDto>()
        messages.add(ChatMessageDto("system", systemPrompt))
        messages.addAll(history)
        messages.add(ChatMessageDto("user", userText))

        // 4) LLM 循环（tools 往返，最多 4 轮）
        val replyText = runToolLoop(messages, peer, session)

        // 5) 回复落库 + 发送
        engine.messageStore.appendMessage(
            ChatMessage(
                id = MessageId(newUlid()),
                sessionId = session,
                peerId = peer,
                direction = "outbound",
                msgType = "text",
                content = replyText,
                ts = now,
            ),
            null,
        )
        sendMessage(OutboundMessage(parts = listOf(ContentPart.Text(replyText)), replyTicket = inbound.replyTicket))

        // 6) compact 检查（Q11：滚动压缩，独立于分段）
        maybeCompact(session)

        return replyText
    }

    /** tools 循环：模型调用 memory 工具 → 执行 → 回填 → 直到纯文本回复或轮次上限。 */
    private suspend fun runToolLoop(
        messages: ArrayList<ChatMessageDto>,
        peer: CorePeerId,
        session: SessionId,
        maxRounds: Int = 4,
    ): String {
        var round = 0
        while (true) {
            round += 1
            val resp = llm.chat(
                ChatRequest(
                    model = config.model,
                    messages = messages,
                    temperature = config.temperature,
                    tools = tools.definitions,
                ),
            )
            if (resp.toolCalls.isEmpty()) {
                return resp.content ?: ""
            }
            // 记录 assistant 的 tool_calls
            messages.add(
                ChatMessageDto(
                    role = "assistant",
                    content = resp.content,
                    toolCallsJson = kotlinx.serialization.json.Json.encodeToString(
                        kotlinx.serialization.serializer(),
                        resp.toolCalls.map { tc ->
                            kotlinx.serialization.json.buildJsonObject {
                                put("id", tc.id)
                                put("name", tc.name)
                                put("arguments", tc.argumentsJson)
                            }
                        },
                    ),
                ),
            )
            // 执行每个 tool 并回填 tool 消息
            for (tc in resp.toolCalls) {
                val result = runCatching {
                    tools.execute(tc.name, tc.argumentsJson, peer, session)
                }.getOrElse { """{"ok":false,"error":"${it.message?.replace("\"", "'")}"}""" }
                messages.add(ChatMessageDto(role = "tool", content = result, toolCallId = tc.id, name = tc.name))
            }
            if (round >= maxRounds) {
                log.w { "tool loop hit max rounds ($maxRounds)" }
                // 最后一次不带 tools 强制收口
                return llm.chat(ChatRequest(model = config.model, messages = messages, temperature = config.temperature))
                    .content ?: ""
            }
        }
    }

    /**
     * Q11 compact：会话原文超过阈值时压最旧轮次为摘要（M1 简化版：
     * 机械拼接最旧消息的前 N 字为摘要存 sessions.summary，M2 换 LLM 压缩）。
     */
    private suspend fun maybeCompact(session: SessionId) {
        val msgs = engine.messageStore.getSessionMessages(session)
        if (msgs.size <= config.compactThresholdMessages) return
        val toCompact = msgs.dropLast(config.compactKeepRecent)
        if (toCompact.isEmpty()) return
        val summary = toCompact.joinToString("；") { m ->
            "${if (m.direction == "inbound") "用户" else "我"}：${m.content?.take(60) ?: "[媒体]"}"
        }.take(1000)
        engine.messageStore.updateSessionSummary(session, summary)
    }
}

