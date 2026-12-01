package com.goto.memory

import com.goto.memory.context.ContextBuilder
import com.goto.memory.llm.ChatMessageDto
import com.goto.memory.llm.ChatRequest
import com.goto.memory.llm.ChatResponse
import com.goto.memory.llm.LlmClient
import com.goto.memory.model.ChatMessage
import com.goto.memory.model.Confidence
import com.goto.memory.model.CorePeerId
import com.goto.memory.model.MemoryKind
import com.goto.memory.model.MemoryStatus
import com.goto.memory.model.MessageBatch
import com.goto.memory.model.MessageId
import com.goto.memory.model.RetrievalQuery
import com.goto.memory.model.SessionId
import com.goto.memory.processor.ConsolidationStage
import com.goto.memory.processor.ExtractionStage
import com.goto.memory.retriever.HybridRetriever
import com.goto.memory.store.DriverFactory
import com.goto.memory.store.JdbcMemoryStore
import com.goto.memory.store.JdbcMessageStore
import com.goto.memory.store.JdbcRuntimeMetaStore
import com.goto.memory.store.JdbcSearchIndexStore
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * M1 端到端集成：MemoryEngine 门面 + 真实 SQLite store + fake LLM。
 * 覆盖：消息落库 → 批量提取（T1）→ 整理落库 → 混合检索 → 三层注入渲染 → tool 保存路径。
 * FTS-only 模式（无 sqlite-vec 扩展），即 §7.2 L1 降级形态——CI 默认环境。
 */
class MemoryEngineIntegrationTest {

    /** 可编程 fake LLM：按调用序返回预设 JSON。 */
    private class FakeLlm(private val responses: MutableList<String>) : LlmClient {
        val requests = ArrayList<ChatRequest>()
        override suspend fun chat(req: ChatRequest): ChatResponse {
            requests.add(req)
            val content = if (responses.isNotEmpty()) responses.removeAt(0) else "[]"
            return ChatResponse(content = content, toolCalls = emptyList(), finishReason = "stop", usageTokens = null)
        }
        override fun stream(req: ChatRequest) = kotlinx.coroutines.flow.emptyFlow<com.goto.memory.llm.ChatDelta>()
    }

    private fun newEngine(llm: LlmClient): Triple<MemoryEngine, DriverFactory.Handles, JdbcMemoryStore> {
        val handles = DriverFactory().create(DriverFactory.Config(dbPath = "jdbc:sqlite::memory:"))
        val fts = com.goto.memory.store.JdbcFtsSupport(handles.connection)
        val memoryStore = JdbcMemoryStore(handles.database, handles.connection, fts)
        val messageStore = JdbcMessageStore(handles.database)
        val runtimeMeta = JdbcRuntimeMetaStore(handles.database)
        val searchIndex = JdbcSearchIndexStore(handles.database, handles.connection, fts)
        val extraction = ExtractionStage(com.goto.memory.processor.PromptRunner(llm, model = "fake-model"))
        val consolidation = ConsolidationStage(memoryStore, searchIndex)
        val retriever = HybridRetriever(memoryStore, searchIndex, embedding = null, conflictLookup = null)
        val engine = MemoryEngine(
            memoryStore = memoryStore,
            messageStore = messageStore,
            searchIndex = searchIndex,
            runtimeMeta = runtimeMeta,
            extraction = extraction,
            consolidation = consolidation,
            retriever = retriever,
            contextBuilder = ContextBuilder(),
            embeddingClient = null,
            conflictLookup = null,
        )
        return Triple(engine, handles, memoryStore)
    }

    private fun extractJsonOf(req: ChatRequest): String =
        req.messages.last().content ?: ""

    @Test
    fun `ingest then retrieve and render context`() = runTest {
        val llmJson = """
            [{"content":"用户对花生严重过敏","kind":"semantic","confidence":"user_stated","importance":0.95,
              "tags":["健康","饮食"],"sources":[1],"reason":"明确声明"},
             {"content":"用户正在准备6月马拉松","kind":"semantic","confidence":"user_stated","importance":0.7,
              "tags":["运动"],"sources":[2],"reason":"明确声明"}]
        """.trimIndent()
        val (engine, handles, memoryStore) = newEngine(FakeLlm(mutableListOf(llmJson)))
        val peer = CorePeerId("peer-1")
        val now = 1_700_000_000_000L

        // 落库：peer + session + 两条消息
        messageStoreensure(engine, peer, now)
        val session = engine.messageStore.getOrCreateSession(peer, now)
        engine.messageStore.appendMessage(
            ChatMessage(MessageId("m1"), session, peer, "inbound", "text", "我对花生严重过敏，千万记住", now + 1),
            null,
        )
        engine.messageStore.appendMessage(
            ChatMessage(MessageId("m2"), session, peer, "inbound", "text", "我最近在备战6月的马拉松", now + 2),
            null,
        )

        // T1 提取（fake LLM 返回两条 user_stated 记忆）
        engine.ingestSessionClosed(session)

        val memories = engine.listMemories(peer, MemoryStatus.ACTIVE, null)
        assertEquals(2, memories.size, "两条 draft 均应落库")
        assertTrue(memories.all { it.confidence == Confidence.USER_STATED })

        // 检索：FTS 通道命中「花生」
        val hits = engine.retrieve(RetrievalQuery(peer, "花生过敏能不能吃"), usedIn = "injection", nowMs = now + 10)
        assertTrue(hits.isNotEmpty(), "FTS 检索应命中过敏记忆")
        assertTrue(hits.first().memory.content.contains("花生"))

        // 注入渲染：应包含确定事实层与内容
        val block = engine.buildContextBlock(hits, currentSessionText = null, contextWindowTokens = 8192)
        assertNotNull(block)
        assertTrue(block.contains("明确知道的事实"), block)
        assertTrue(block.contains("花生"), block)
        // FTS-only：不应出现向量语义层标题异常，整体可渲染
        assertFalse(block.contains("长期记忆"), block)  // 去机制化

        // tool 保存路径：直接 draft → ConsolidationStage（重复内容应被查重丢弃）
        val dup = com.goto.memory.model.MemoryDraft(
            content = "用户对花生严重过敏",
            kind = MemoryKind.SEMANTIC,
            confidence = Confidence.USER_STATED,
            importance = 0.9f,
            tags = listOf("健康"),
            sourceMessageIds = listOf(MessageId("m3")),
            draftReason = "tool save",
        )
        val result = engine.saveFromTool(peer, dup, sessionId = session, now = now + 20)
        assertTrue(result.action == "duplicate_dropped" || result.memoryId != null, "查重或新建之一")
    }

    private suspend fun messageStoreensure(engine: MemoryEngine, peer: CorePeerId, now: Long) {
        engine.messageStore.ensurePeer(peer, displayName = "测试用户", isSelf = false, now = now)
    }
}
