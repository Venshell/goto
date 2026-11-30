package com.goto.memory.tools

import com.goto.memory.model.Confidence
import com.goto.memory.model.CorePeerId
import com.goto.memory.model.MemoryDraft
import com.goto.memory.model.MemoryId
import com.goto.memory.model.MemoryKind
import com.goto.memory.model.RetrievalQuery
import com.goto.memory.model.RetrievedMemory
import com.goto.memory.model.ScoreBreakdown
import com.goto.memory.model.SourceRef
import com.goto.memory.model.VersionRecord
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** ToolExecutor 参数校验与统一信封测试（MEMORY-DESIGN §6）。 */
class ToolExecutorTest {

    private val peer = CorePeerId("peer-1")

    /** 记录调用参数的 fake 引擎。 */
    private class FakeEngine : MemoryEnginePort {
        val savedDrafts = mutableListOf<MemoryDraft>()
        val queries = mutableListOf<RetrievalQuery>()
        val aspects = mutableListOf<String?>()
        val provenanceIds = mutableListOf<MemoryId>()

        var retrieveResult: List<RetrievedMemory> = emptyList()
        var saveOutcome = MemoryEnginePort.SaveOutcome(MemoryId("new-1"), "created")
        var provenance = MemoryEnginePort.MemoryProvenanceData(
            memoryId = MemoryId("m-1"),
            sources = listOf(SourceRef(messageId = com.goto.memory.model.MessageId("msg-9"), sessionId = null, ts = 111L, excerpt = "我对花生过敏")),
            versions = listOf(
                VersionRecord(
                    id = "v-1", memoryId = MemoryId("m-1"), versionNo = 1,
                    content = "旧内容", confidence = Confidence.USER_STATED,
                    changeKind = "created", changeNote = null, createdAt = 100L, actor = "processor",
                ),
            ),
            conflictWith = listOf(MemoryId("m-2")),
        )
        var sourceCountMap: Map<String, Int> = mapOf("m-1" to 3)
        var failOnSave: Boolean = false

        override suspend fun retrieve(query: RetrievalQuery): List<RetrievedMemory> {
            queries.add(query)
            return retrieveResult
        }

        override suspend fun saveFromTool(peerId: CorePeerId, draft: MemoryDraft): MemoryEnginePort.SaveOutcome {
            if (failOnSave) error("engine exploded")
            savedDrafts.add(draft)
            return saveOutcome
        }

        override suspend fun aboutUser(peerId: CorePeerId, aspect: String?): List<RetrievedMemory> {
            aspects.add(aspect)
            return retrieveResult
        }

        override suspend fun sourceCounts(ids: List<MemoryId>): Map<String, Int> =
            sourceCountMap.filterKeys { it in ids.map { id -> id.value } }

        override suspend fun explainMemory(id: MemoryId): MemoryEnginePort.MemoryProvenanceData = provenance.also { provenanceIds.add(id) }
    }

    private fun sampleRetrieved(id: String) = RetrievedMemory(
        memory = com.goto.memory.model.Memory(
            id = MemoryId(id),
            peerId = peer,
            kind = MemoryKind.SEMANTIC,
            content = "用户对花生过敏",
            confidence = Confidence.USER_STATED,
            status = com.goto.memory.model.MemoryStatus.ACTIVE,
            importance = 0.9f,
            createdAt = 1L, updatedAt = 2L,
            lastUsedAt = null, useCount = 0,
            supersededBy = null, sourceSession = null, embeddedAt = null,
        ),
        score = 0.87f,
        breakdown = ScoreBreakdown(0f, 0f, 0f, 0f),
        tags = setOf("健康"),
    )

    // ---- memory_save ----

    @Test
    fun save_validArgs_returnsOkWithAction() = runTest {
        val engine = FakeEngine()
        val executor = ToolExecutor(engine)
        val envelope = executor.execute(
            peer,
            "memory_save",
            """{"content":"用户对花生过敏","kind":"semantic","tags":["健康","饮食"]}""",
        )
        assertTrue(envelope["ok"]!!.jsonPrimitive.booleanValueCompat())
        val data = envelope["data"]!!.jsonObject
        assertEquals("new-1", data["memory_id"]!!.jsonPrimitive.content)
        assertEquals("created", data["action"]!!.jsonPrimitive.content)
        // confidence 固定 user_stated；draft 进校验管线（fake 引擎收到）
        val draft = engine.savedDrafts.single()
        assertEquals(Confidence.USER_STATED, draft.confidence)
        assertEquals(MemoryKind.SEMANTIC, draft.kind)
        assertEquals(listOf("健康", "饮食"), draft.tags)
    }

    @Test
    fun save_missingRequiredFields_rejected() = runTest {
        val executor = ToolExecutor(FakeEngine())
        // 缺 tags
        var envelope = executor.execute(peer, "memory_save", """{"content":"x的记录","kind":"semantic"}""")
        assertFalse(envelope["ok"]!!.jsonPrimitive.booleanValueCompat())
        assertTrue(envelope["error"]!!.jsonPrimitive.content.contains("tags"))
        // 缺 content
        envelope = executor.execute(peer, "memory_save", """{"kind":"semantic","tags":["a"]}""")
        assertFalse(envelope["ok"]!!.jsonPrimitive.booleanValueCompat())
        // 缺 kind
        envelope = executor.execute(peer, "memory_save", """{"content":"x的记录","tags":["a"]}""")
        assertFalse(envelope["ok"]!!.jsonPrimitive.booleanValueCompat())
    }

    @Test
    fun save_lengthAndEnumViolations_rejected() = runTest {
        val executor = ToolExecutor(FakeEngine())
        // content < 2
        var envelope = executor.execute(peer, "memory_save", """{"content":"a","kind":"semantic","tags":["t"]}""")
        assertFalse(envelope["ok"]!!.jsonPrimitive.booleanValueCompat())
        // content > 120
        envelope = executor.execute(peer, "memory_save", """{"content":"${"长".repeat(121)}","kind":"semantic","tags":["t"]}""")
        assertFalse(envelope["ok"]!!.jsonPrimitive.booleanValueCompat())
        // kind 非法枚举
        envelope = executor.execute(peer, "memory_save", """{"content":"合法内容","kind":"secret","tags":["t"]}""")
        assertFalse(envelope["ok"]!!.jsonPrimitive.booleanValueCompat())
        // tags 空数组（minItems 1）
        envelope = executor.execute(peer, "memory_save", """{"content":"合法内容","kind":"semantic","tags":[]}""")
        assertFalse(envelope["ok"]!!.jsonPrimitive.booleanValueCompat())
        // tags 超量（maxItems 5）
        envelope = executor.execute(peer, "memory_save", """{"content":"合法内容","kind":"semantic","tags":["a","b","c","d","e","f"]}""")
        assertFalse(envelope["ok"]!!.jsonPrimitive.booleanValueCompat())
    }

    @Test
    fun save_unknownProperty_rejected() = runTest {
        val executor = ToolExecutor(FakeEngine())
        // additionalProperties: false：携带 confidence 参数越权
        val envelope = executor.execute(
            peer,
            "memory_save",
            """{"content":"合法内容","kind":"semantic","tags":["t"],"confidence":"inferred"}""",
        )
        assertFalse(envelope["ok"]!!.jsonPrimitive.booleanValueCompat())
        assertTrue(envelope["error"]!!.jsonPrimitive.content.contains("confidence"))
    }

    // ---- memory_search ----

    @Test
    fun search_returnsEntriesWithProvenanceHint() = runTest {
        val engine = FakeEngine()
        engine.retrieveResult = listOf(sampleRetrieved("m-1"))
        val executor = ToolExecutor(engine)
        val envelope = executor.execute(peer, "memory_search", """{"query":"花生","limit":3}""")
        assertTrue(envelope["ok"]!!.jsonPrimitive.booleanValueCompat())
        val data = envelope["data"]!!.jsonArray
        assertEquals(1, data.size)
        val entry = data[0].jsonObject
        assertEquals("m-1", entry["id"]!!.jsonPrimitive.content)
        assertEquals("user_stated", entry["confidence"]!!.jsonPrimitive.content)
        assertEquals("semantic", entry["kind"]!!.jsonPrimitive.content)
        assertEquals(3, entry["provenance_hint"]!!.jsonPrimitive.intCompat())
        // 查询参数透传
        assertEquals("花生", engine.queries.single().queryText)
        assertEquals(3, engine.queries.single().topN)
    }

    @Test
    fun search_defaultsAndKinds() = runTest {
        val engine = FakeEngine()
        val executor = ToolExecutor(engine)
        executor.execute(peer, "memory_search", """{"query":"咖啡"}""")
        // limit 缺省 → 5
        assertEquals(5, engine.queries.single().topN)
        // kind 缺省 → null
        assertEquals(null, engine.queries.single().kind)

        executor.execute(peer, "memory_search", """{"query":"咖啡","kind":"episodic"}""")
        assertEquals(MemoryKind.EPISODIC, engine.queries.last().kind)
    }

    @Test
    fun search_limitOutOfRange_rejected() = runTest {
        val executor = ToolExecutor(FakeEngine())
        val envelope = executor.execute(peer, "memory_search", """{"query":"q","limit":25}""")
        assertFalse(envelope["ok"]!!.jsonPrimitive.booleanValueCompat())
    }

    // ---- memory_about_user ----

    @Test
    fun aboutUser_withAndWithoutAspect() = runTest {
        val engine = FakeEngine()
        engine.retrieveResult = listOf(sampleRetrieved("m-1"))
        val executor = ToolExecutor(engine)
        // 无参数 → 整体画像（arguments 为空对象）
        var envelope = executor.execute(peer, "memory_about_user", "{}")
        assertTrue(envelope["ok"]!!.jsonPrimitive.booleanValueCompat())
        assertEquals(null, engine.aspects.last())
        // 带 aspect
        envelope = executor.execute(peer, "memory_about_user", """{"aspect":"兴趣偏好"}""")
        assertTrue(envelope["ok"]!!.jsonPrimitive.booleanValueCompat())
        assertEquals("兴趣偏好", engine.aspects.last())
        // aspect 超 50 字
        envelope = executor.execute(peer, "memory_about_user", """{"aspect":"${"长".repeat(51)}"}""")
        assertFalse(envelope["ok"]!!.jsonPrimitive.booleanValueCompat())
    }

    // ---- memory_provenance ----

    @Test
    fun provenance_returnsSourcesVersionsConflicts() = runTest {
        val executor = ToolExecutor(FakeEngine())
        val envelope = executor.execute(peer, "memory_provenance", """{"memory_id":"m-1"}""")
        assertTrue(envelope["ok"]!!.jsonPrimitive.booleanValueCompat())
        val data = envelope["data"]!!.jsonObject
        assertEquals("m-1", data["memory_id"]!!.jsonPrimitive.content)
        assertEquals(1, data["sources"]!!.jsonArray.size)
        assertEquals(1, data["versions"]!!.jsonArray.size)
        val conflicts = data["conflict_with"]!!.jsonArray
        assertEquals("m-2", conflicts[0].jsonPrimitive.content)
    }

    @Test
    fun provenance_missingMemoryId_rejected() = runTest {
        val executor = ToolExecutor(FakeEngine())
        val envelope = executor.execute(peer, "memory_provenance", "{}")
        assertFalse(envelope["ok"]!!.jsonPrimitive.booleanValueCompat())
        assertTrue(envelope["error"]!!.jsonPrimitive.content.contains("memory_id"))
    }

    // ---- 分发与异常 ----

    @Test
    fun unknownTool_returnsError() = runTest {
        val executor = ToolExecutor(FakeEngine())
        val envelope = executor.execute(peer, "memory_delete", "{}")
        assertFalse(envelope["ok"]!!.jsonPrimitive.booleanValueCompat())
        assertTrue(envelope["error"]!!.jsonPrimitive.content.contains("unknown tool"))
    }

    @Test
    fun invalidJsonArguments_returnsError() = runTest {
        val executor = ToolExecutor(FakeEngine())
        val envelope = executor.execute(peer, "memory_search", """{query: 未加引号}""")
        assertFalse(envelope["ok"]!!.jsonPrimitive.booleanValueCompat())
    }

    @Test
    fun engineException_returnsErrorEnvelope() = runTest {
        val engine = FakeEngine().apply { failOnSave = true }
        val executor = ToolExecutor(engine)
        val envelope = executor.execute(peer, "memory_save", """{"content":"合法内容","kind":"semantic","tags":["t"]}""")
        assertFalse(envelope["ok"]!!.jsonPrimitive.booleanValueCompat())
        assertTrue(envelope["error"]!!.jsonPrimitive.content.contains("failed"))
    }

    @Test
    fun supportedTools_matchesMemoryToolsConstants() {
        val executor = ToolExecutor(FakeEngine())
        assertEquals(setOf("memory_save", "memory_search", "memory_about_user", "memory_provenance"), executor.supportedTools)
        // schema JSON 均可解析
        MemoryTools.ALL.forEach { def ->
            assertEquals("function", def.type)
            Json.parseToJsonElement(def.function.parametersJson)
        }
    }

    // ---- 兼容辅助 ----

    private fun kotlinx.serialization.json.JsonPrimitive.booleanValueCompat(): Boolean =
        content == "true" || content == "1"

    private fun kotlinx.serialization.json.JsonPrimitive.intCompat(): Int = content.toInt()
}
