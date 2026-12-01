package com.goto.memory.entity

import com.goto.memory.llm.ChatDelta
import com.goto.memory.llm.ChatRequest
import com.goto.memory.llm.ChatResponse
import com.goto.memory.llm.LlmClient
import com.goto.memory.model.Confidence
import com.goto.memory.model.CorePeerId
import com.goto.memory.model.MemoryDraft
import com.goto.memory.model.MemoryId
import com.goto.memory.model.MemoryKind
import com.goto.memory.model.SessionId
import com.goto.memory.store.DriverFactory
import com.goto.memory.store.FtsSupport
import com.goto.memory.store.JdbcFtsSupport
import com.goto.memory.store.JdbcMemoryStore
import com.goto.memory.store.JdbcMessageStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * EntityExtractor 单测（M2-CONTRACT 实现者 B）。
 * fake LLM 脚本输出 + 真实内存库 JdbcEntityStore：覆盖复用不新建 / 围栏宽容解析 /
 * 白名单过滤 / null LLM 开关 / 关系边落库。
 * memory_entities/entity_edges 有 FK → memories，测试种真实记忆行。
 */
class EntityExtractorTest {

    private val peer = CorePeerId("wx-user-test")

    /** 固定脚本输出的 LLM。 */
    private class FakeLlmClient(
        private val responses: MutableList<String>,
    ) : LlmClient {
        val requests = mutableListOf<ChatRequest>()
        var throwOnChat = false

        override suspend fun chat(req: ChatRequest): ChatResponse {
            requests.add(req)
            if (throwOnChat) throw RuntimeException("llm down")
            return ChatResponse(
                content = responses.removeFirstOrNull() ?: "{}",
                toolCalls = emptyList(),
                finishReason = "stop",
                usageTokens = null,
            )
        }

        override fun stream(req: ChatRequest): Flow<ChatDelta> = emptyFlow()
    }

    /** 内存库 fixture：真实记忆种子（FK 目标）+ entity store。 */
    private class Bundle(val handles: DriverFactory.Handles, val peer: CorePeerId) {
        val messages = JdbcMessageStore(handles.database)
        val memories = JdbcMemoryStore(handles.database, handles.connection, JdbcFtsSupport(handles.connection))
        val store = JdbcEntityStore(handles.database)
        var session: SessionId? = null

        suspend fun seedMemory(content: String, now: Long = 1000L): MemoryId {
            if (session == null) {
                messages.ensurePeer(peer, "测试用户", isSelf = false, now = 100L)
                session = messages.createSession(peer, now = 100L)
            }
            return memories.createMemory(
                draft = MemoryDraft(
                    content = content,
                    kind = MemoryKind.SEMANTIC,
                    confidence = Confidence.USER_STATED,
                    importance = 0.5f,
                    tags = emptyList(),
                    sourceMessageIds = emptyList(),
                    draftReason = "实体抽取测试",
                ),
                peerId = peer,
                sourceSession = session,
                actor = "test",
                now = now,
            )
        }
    }

    private fun bundle() = Bundle(DriverFactory().create(DriverFactory.Config(dbPath = "jdbc:sqlite::memory:")), peer)

    private fun draft(content: String) = MemoryDraft(
        content = content,
        kind = MemoryKind.SEMANTIC,
        confidence = Confidence.USER_STATED,
        importance = 0.7f,
        tags = emptyList(),
        sourceMessageIds = emptyList(),
        draftReason = "测试",
    )

    // ---------- 抽取 + 落库 ----------

    @Test
    fun extractsEntitiesAndLinks() = runTest {
        val b = bundle()
        val extractor = EntityExtractor(
            b.store,
            FakeLlmClient(mutableListOf(
                """{"entities":[{"name":"张三","type":"person","aliases":["老张"]},
                    {"name":"goto","type":"project","aliases":[]}],
                    "relations":[{"from":"张三","to":"goto","relation":"works_on"}]}""",
            )),
            model = "fake-model",
        )
        val m = b.seedMemory("张三在 goto 项目上干活")
        val linked = extractor.extractAndLink(draft("张三在 goto 项目上干活"), peer, m, now = 1000L)

        assertEquals(2, linked.size)
        val entities = b.store.entitiesOfMemory(m)
        assertEquals(2, entities.size)
        assertEquals(setOf("张三", "goto"), entities.map { it.name }.toSet())
        // 关系边带佐证记忆
        val edges = b.store.edgesOfPeer(peer)
        assertEquals(1, edges.size)
        assertEquals("works_on", edges.single().relation)
        assertEquals(m, edges.single().evidenceMemory)
    }

    @Test
    fun reusesExistingEntityByNameCaseInsensitive() = runTest {
        val b = bundle()
        val first = EntityExtractor(
            b.store,
            FakeLlmClient(mutableListOf("""{"entities":[{"name":"goto","type":"project","aliases":[]}]}""")),
            model = "fake-model",
        )
        val m1 = b.seedMemory("goto 项目启动", now = 1000L)
        first.extractAndLink(draft("goto 项目启动"), peer, m1, now = 1000L)
        val originalId = b.store.findByName(peer, "goto").single().id

        // 第二条记忆用 "GOTO" → 大小写不敏感复用，不新建
        val second = EntityExtractor(
            b.store,
            FakeLlmClient(mutableListOf("""{"entities":[{"name":"GOTO","type":"project","aliases":[]}]}""")),
            model = "fake-model",
        )
        val m2 = b.seedMemory("GOTO 进展顺利", now = 2000L)
        second.extractAndLink(draft("GOTO 进展顺利"), peer, m2, now = 2000L)

        assertEquals(1, b.store.findByName(peer, "").size)
        assertEquals(originalId, b.store.findByName(peer, "").single().id)
        // 两条记忆都关联到同一实体
        assertEquals(2, b.store.memoriesOfEntity(originalId).size)
    }

    @Test
    fun reusesExistingEntityByAlias() = runTest {
        val b = bundle()
        val first = EntityExtractor(
            b.store,
            FakeLlmClient(mutableListOf("""{"entities":[{"name":"张三","type":"person","aliases":["老张"]}]}""")),
            model = "fake-model",
        )
        val m1 = b.seedMemory("老张说的", now = 1000L)
        first.extractAndLink(draft("老张说的"), peer, m1, now = 1000L)
        val id = b.store.findByName(peer, "张三").single().id

        // 第二条用别名命中 → 复用
        val second = EntityExtractor(
            b.store,
            FakeLlmClient(mutableListOf("""{"entities":[{"name":"老张","type":"person","aliases":[]}]}""")),
            model = "fake-model",
        )
        val m2 = b.seedMemory("老张又来了", now = 2000L)
        second.extractAndLink(draft("老张又来了"), peer, m2, now = 2000L)

        assertEquals(1, b.store.findByName(peer, "").size)
        assertEquals(id, b.store.findByName(peer, "").single().id)
        assertEquals(2, b.store.memoriesOfEntity(id).size)
    }

    // ---------- 解析容错 ----------

    @Test
    fun parsesFencedJson() = runTest {
        val b = bundle()
        val extractor = EntityExtractor(
            b.store,
            FakeLlmClient(mutableListOf("```json\n{\"entities\":[{\"name\":\"张三\",\"type\":\"person\",\"aliases\":[]}]}\n```")),
            model = "fake-model",
        )
        val m = b.seedMemory("张三", now = 1000L)
        val linked = extractor.extractAndLink(draft("张三"), peer, m, now = 1000L)
        assertEquals(1, linked.size)
        assertEquals(1, b.store.findByName(peer, "").size)
    }

    @Test
    fun filtersIllegalTypesAndBlankNames() = runTest {
        val b = bundle()
        val extractor = EntityExtractor(
            b.store,
            FakeLlmClient(mutableListOf(
                """{"entities":[
                    {"name":"合法","type":"person","aliases":[]},
                    {"name":"坏类型","type":"animal","aliases":[]},
                    {"name":"","type":"person","aliases":[]},
                    {"type":"concept","aliases":[]}
                ]}""",
            )),
            model = "fake-model",
        )
        val m = b.seedMemory("内容", now = 1000L)
        val linked = extractor.extractAndLink(draft("内容"), peer, m, now = 1000L)
        // 只保留白名单类型 + 有名字的
        assertEquals(1, linked.size)
        assertEquals(listOf("合法"), b.store.findByName(peer, "").map { it.name })
    }

    @Test
    fun dropsEdgesWithUnknownEndpoints() = runTest {
        val b = bundle()
        val extractor = EntityExtractor(
            b.store,
            FakeLlmClient(mutableListOf(
                """{"entities":[{"name":"张三","type":"person","aliases":[]}],
                    "relations":[{"from":"张三","to":"不存在的人","relation":"likes"},
                                 {"from":"张三","to":"张三","relation":"self"},
                                 {"from":"张三","to":"goto","relation":"works_on"}]}""",
            )),
            model = "fake-model",
        )
        val m = b.seedMemory("张三", now = 1000L)
        extractor.extractAndLink(draft("张三"), peer, m, now = 1000L)
        // 只有 from/to 都识别到的边落库；自环丢弃
        assertTrue(b.store.edgesOfPeer(peer).isEmpty())
    }

    // ---------- 开关与降级 ----------

    @Test
    fun nullLlmSkipsEntirely() = runTest {
        val b = bundle()
        val extractor = EntityExtractor(b.store, llm = null, model = "fake")
        val m = b.seedMemory("张三", now = 1000L)
        val linked = extractor.extractAndLink(draft("张三"), peer, m, now = 1000L)
        assertTrue(linked.isEmpty())
        assertTrue(b.store.findByName(peer, "").isEmpty())
    }

    @Test
    fun llmFailureReturnsEmptyWithoutThrowing() = runTest {
        val b = bundle()
        val fake = FakeLlmClient(mutableListOf())
        fake.throwOnChat = true
        val extractor = EntityExtractor(b.store, fake, model = "fake")
        val m = b.seedMemory("张三", now = 1000L)
        val linked = extractor.extractAndLink(draft("张三"), peer, m, now = 1000L)
        assertTrue(linked.isEmpty())
        assertTrue(b.store.findByName(peer, "").isEmpty())
    }

    @Test
    fun malformedJsonReturnsEmptyWithoutThrowing() = runTest {
        val b = bundle()
        val extractor = EntityExtractor(
            b.store,
            FakeLlmClient(mutableListOf("这不是 JSON")),
            model = "fake-model",
        )
        val m = b.seedMemory("张三", now = 1000L)
        val linked = extractor.extractAndLink(draft("张三"), peer, m, now = 1000L)
        assertTrue(linked.isEmpty())
        assertTrue(b.store.findByName(peer, "").isEmpty())
    }

    @Test
    fun emptyContentSkipsLlmCall() = runTest {
        val b = bundle()
        val fake = FakeLlmClient(mutableListOf())
        val extractor = EntityExtractor(b.store, fake, model = "fake")
        val m = b.seedMemory("占位", now = 1000L)
        val linked = extractor.extractAndLink(draft("   "), peer, m, now = 1000L)
        assertTrue(linked.isEmpty())
        assertEquals(0, fake.requests.size, "空内容不应发起 LLM 调用")
    }

    // ---------- prompt/parse 内部契约 ----------

    @Test
    fun parseHandlesMalformedFieldShapes() = runTest {
        val b = bundle()
        val extractor = EntityExtractor(b.store, FakeLlmClient(mutableListOf()), model = "fake")
        // entities 字段不是数组 → 空结果不抛异常
        val parsed = extractor.parse("""{"entities":"oops"}""")
        assertTrue(parsed.entities.isEmpty())
        assertTrue(parsed.relations.isEmpty())
        // 顶层不是对象 → 空结果
        val parsed2 = extractor.parse("null")
        assertTrue(parsed2.entities.isEmpty())
    }
}
