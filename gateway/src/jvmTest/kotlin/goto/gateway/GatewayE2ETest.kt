package goto.gateway

import com.goto.memory.MemoryEngine
import com.goto.memory.context.ContextBuilder
import com.goto.memory.llm.ChatDelta
import com.goto.memory.llm.ChatMessageDto
import com.goto.memory.llm.ChatRequest
import com.goto.memory.llm.ChatResponse
import com.goto.memory.llm.LlmClient
import com.goto.memory.model.ChatMessage
import com.goto.memory.model.CorePeerId
import com.goto.memory.model.MessageId
import com.goto.memory.model.SessionId
import com.goto.memory.model.newUlid
import com.goto.memory.processor.ConsolidationStage
import com.goto.memory.processor.ExtractionStage
import com.goto.memory.processor.PromptRunner
import com.goto.memory.retriever.HybridRetriever
import com.goto.memory.store.DriverFactory
import com.goto.memory.store.JdbcMemoryStore
import com.goto.memory.store.JdbcMessageStore
import com.goto.memory.store.JdbcRuntimeMetaStore
import com.goto.memory.store.JdbcSearchIndexStore
import goto.channel.ContentPart
import goto.channel.InboundMessage
import goto.channel.OutboundMessage
import goto.channel.PeerId
import goto.channel.ProviderMessageId
import goto.channel.SendReceipt
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Gateway 端到端：fake 渠道消息 + 可编程 fake LLM（tools 往返脚本）+ 真实 SQLite 存储。
 * 覆盖：runTurn 全链路（落库→检索注入→tools 循环→回复→落库）、Q11 SessionRules 表驱动、compact。
 */
class GatewayE2ETest {

    /** 可编程 LLM：按调用序吐出预设响应（纯文本或 tool_calls）。 */
    private class ScriptedLlm(private val script: MutableList<ChatResponse>) : LlmClient {
        val requests = ArrayList<ChatRequest>()
        override suspend fun chat(req: ChatRequest): ChatResponse {
            requests.add(req)
            return if (script.isNotEmpty()) script.removeAt(0)
            else ChatResponse(content = "（默认回复）", toolCalls = emptyList(), finishReason = "stop", usageTokens = null)
        }
        override fun stream(req: ChatRequest) = kotlinx.coroutines.flow.emptyFlow<ChatDelta>()

        companion object {
            fun text(s: String) = ChatResponse(content = s, toolCalls = emptyList(), finishReason = "stop", usageTokens = null)
            fun toolCall(id: String, name: String, argsJson: String) = ChatResponse(
                content = null,
                toolCalls = listOf(com.goto.memory.llm.ToolCall(id, name, argsJson)),
                finishReason = "tool_calls",
                usageTokens = null,
            )
        }
    }

    private fun newAssembly(llm: LlmClient): Quad<MemoryEngine, ChatOrchestrator, JdbcMessageStore, DriverFactory.Handles> {
        val handles = DriverFactory().create(DriverFactory.Config(dbPath = "jdbc:sqlite::memory:"))
        val fts = com.goto.memory.store.JdbcFtsSupport(handles.connection)
        val memoryStore = JdbcMemoryStore(handles.database, handles.connection, fts)
        val messageStore = JdbcMessageStore(handles.database)
        val runtimeMeta = JdbcRuntimeMetaStore(handles.database)
        val searchIndex = JdbcSearchIndexStore(handles.database, handles.connection, fts)
        val engine = MemoryEngine(
            memoryStore = memoryStore,
            messageStore = messageStore,
            searchIndex = searchIndex,
            runtimeMeta = runtimeMeta,
            extraction = ExtractionStage(PromptRunner(llm, model = "fake")),
            consolidation = ConsolidationStage(memoryStore, searchIndex),
            retriever = HybridRetriever(memoryStore, searchIndex, embedding = null, conflictLookup = null),
            contextBuilder = ContextBuilder(),
            embeddingClient = null,
            conflictLookup = null,
        )
        val orchestrator = ChatOrchestrator(
            engine = engine,
            llm = llm,
            tools = MemoryToolHandlers(engine),
            config = GatewayConfig(model = "fake", compactThresholdMessages = 6, compactKeepRecent = 4),
        )
        return Quad(engine, orchestrator, messageStore, handles)
    }

    private data class Quad<A, B, C, D>(val a: A, val b: B, val c: C, val d: D)

    private fun inbound(text: String, peer: PeerId = PeerId("wx-user-1")) = InboundMessage(
        id = ProviderMessageId(newUlid()),
        peerId = peer,
        providerSessionId = null,
        timestampMs = System.currentTimeMillis(),
        receivedAtMs = System.currentTimeMillis(),
        parts = listOf(ContentPart.Text(text)),
        replyTicket = "ticket-123",
        raw = buildJsonObject { put("stub", true) },
    )

    @Test
    fun `runTurn full loop with memory_save tool roundtrip`() = runTest {
        val llm = ScriptedLlm(mutableListOf(
            // 第一轮：模型决定保存记忆
            ScriptedLlm.toolCall("t1", "memory_save", """{"content":"用户对花生过敏","kind":"semantic","tags":["健康"]}"""),
            // 第二轮：拿到 tool 结果后给纯文本回复
            ScriptedLlm.text("好的，我记住了：你对花生过敏。"),
        ))
        val (engine, orchestrator, messageStore, _) = newAssembly(llm)
        val peer = CorePeerId("wx-user-1")
        val now = System.currentTimeMillis()
        engine.messageStore.ensurePeer(peer, "测试用户", isSelf = false, now)
        val session = messageStore.createSession(peer, now)

        val sent = ArrayList<OutboundMessage>()
        val reply = orchestrator.runTurn(
            inbound = inbound("我对花生过敏"),
            session = session,
            peerDisplayName = "测试用户",
        ) { msg -> sent.add(msg); listOf(SendReceipt("c1", null)) }

        assertEquals("好的，我记住了：你对花生过敏。", reply)
        assertEquals(1, sent.size, "回复应经 sendMessage 发出")
        assertEquals("ticket-123", sent.first().replyTicket, "replyTicket 应回传")

        // 落库验证：inbound + assistant tool_call 轮 + outbound
        val msgs = messageStore.getSessionMessages(session)
        assertEquals(2, msgs.size, "入站+出站各一条落库")
        assertEquals("inbound", msgs.first().direction)
        assertEquals("outbound", msgs.last().direction)

        // memory_save 真实落库（经 ConsolidationStage）
        val memories = engine.listMemories(peer, status = null, kind = null)
        assertTrue(memories.any { it.content.contains("花生") }, "tool 保存的记忆应落库")

        // 第二轮 LLM 请求应包含 tool 结果回填（role=tool）
        val secondReq = llm.requests[1]
        assertTrue(secondReq.messages.any { it.role == "tool" && it.content!!.contains("\"ok\"") }, "tool 结果应回填")
    }

    @Test
    fun `memory_search tool returns stored memory`() = runTest {
        val llm = ScriptedLlm(mutableListOf(
            ScriptedLlm.toolCall("t1", "memory_search", """{"query":"花生"}"""),
            ScriptedLlm.text("我记得你说过对花生过敏。"),
        ))
        val (engine, orchestrator, messageStore, _) = newAssembly(llm)
        val peer = CorePeerId("wx-user-1")
        val now = System.currentTimeMillis()
        engine.messageStore.ensurePeer(peer, "测试用户", isSelf = false, now)
        val session = messageStore.createSession(peer, now)

        // 预置一条记忆
        engine.saveFromTool(
            peer,
            com.goto.memory.model.MemoryDraft(
                content = "用户对花生严重过敏",
                kind = com.goto.memory.model.MemoryKind.SEMANTIC,
                confidence = com.goto.memory.model.Confidence.USER_STATED,
                importance = 0.95f,
                tags = listOf("健康"),
                sourceMessageIds = emptyList(),
                draftReason = "test",
            ),
            sessionId = session,
            now = now,
        )

        orchestrator.runTurn(inbound("我能吃什么坚果？"), session, "测试用户") { emptyList() }

        val secondReq = llm.requests[1]
        val toolMsg = secondReq.messages.first { it.role == "tool" }
        assertTrue(toolMsg.content!!.contains("花生"), "search 结果应含预置记忆内容")
    }

    @Test
    fun `session rules table driven`() {
        val cfg = GatewayConfig(warmGapMs = 5 * 60 * 1000, archiveGapMs = 60 * 60 * 1000)
        val sid = SessionId(newUlid())
        val now = 1_000_000_000L

        // 活跃：gap ≤ warm_gap
        assertTrue(SessionRules.decide(sid, now - 60_000, now, cfg) is SessionRules.TouchDecision.Continue)
        // 保温回归：warm < gap ≤ archive
        val reopen = SessionRules.decide(sid, now - 30 * 60_000, now, cfg)
        assertTrue(reopen is SessionRules.TouchDecision.ReopenAfterGap && reopen.closedForExtraction)
        // 冷启动：gap > archive
        val cold = SessionRules.decide(sid, now - 2 * 60 * 60 * 1000, now, cfg)
        assertTrue(cold is SessionRules.TouchDecision.ColdStart && cold.archivedSessionId == sid)
        // 无会话：冷启动
        val fresh = SessionRules.decide(null, null, now, cfg)
        assertTrue(fresh is SessionRules.TouchDecision.ColdStart && fresh.archivedSessionId == null)
    }

    @Test
    fun `compact compresses old messages beyond threshold`() = runTest {
        val llm = ScriptedLlm(mutableListOf(ScriptedLlm.text("收到")))
        val (engine, orchestrator, messageStore, _) = newAssembly(llm)
        val peer = CorePeerId("wx-user-1")
        val now = System.currentTimeMillis()
        engine.messageStore.ensurePeer(peer, "测试用户", isSelf = false, now)
        val session = messageStore.createSession(peer, now)

        // 预置 6 条消息（超过 compactThresholdMessages=6 触发）
        repeat(6) { i ->
            messageStore.appendMessage(
                ChatMessage(MessageId(newUlid()), session, peer, "inbound", "text", "历史消息$i", now + i),
                null,
            )
        }
        orchestrator.runTurn(inbound("第7条"), session, "测试用户") { emptyList() }

        val sessionInfo = messageStore.getSession(session)!!
        assertTrue(sessionInfo.summary != null, "超阈值应生成 compact 摘要")
        assertTrue(sessionInfo.summary!!.contains("历史消息"), "摘要应包含被压缩的旧消息内容")
    }
}
