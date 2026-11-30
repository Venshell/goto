package com.goto.memory.processor

import com.goto.memory.llm.ChatDelta
import com.goto.memory.llm.ChatRequest
import com.goto.memory.llm.ChatResponse
import com.goto.memory.llm.LlmClient
import com.goto.memory.model.ChatMessage
import com.goto.memory.model.Confidence
import com.goto.memory.model.CorePeerId
import com.goto.memory.model.Memory
import com.goto.memory.model.MemoryDraft
import com.goto.memory.model.MemoryId
import com.goto.memory.model.MemoryKind
import com.goto.memory.model.MemoryStatus
import com.goto.memory.model.MessageBatch
import com.goto.memory.model.MessageId
import com.goto.memory.model.SessionId
import com.goto.memory.store.ports.MessageStore
import com.goto.memory.store.ports.MemoryStore as CoreMemoryStore
import com.goto.memory.store.ports.RuntimeMetaPort
import com.goto.memory.store.ports.SearchIndexStore
import com.goto.memory.store.ports.SearchIndexStore.FtsHit
import com.goto.memory.store.ports.SearchIndexStore.VecHit
import com.goto.memory.model.SourceRef
import com.goto.memory.model.UsageRecord
import com.goto.memory.model.VersionRecord
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * processor 管线单测（fake LlmClient + fake stores，M1-CONTRACT 公共约定 2）。
 * 覆盖：提取解析与校验 / 分块重叠 / 阈值分流三区间 / 游标幂等 / 失败不推进游标。
 * fake 严格按 S 的 store.ports 签名实现。
 */
class ProcessorTest {

    // ============================ fakes ============================

    /** 固定脚本输出的 LLM。responses 依次消费，耗尽后返回 defaultResponse。 */
    private class FakeLlmClient(
        private val responses: MutableList<String> = mutableListOf(),
        private val defaultResponse: String = "[]",
    ) : LlmClient {
        val requests = mutableListOf<ChatRequest>()
        var throwOnChat = false

        override suspend fun chat(req: ChatRequest): ChatResponse {
            requests.add(req)
            if (throwOnChat) throw RuntimeException("llm down")
            return ChatResponse(
                content = responses.removeFirstOrNull() ?: defaultResponse,
                toolCalls = emptyList(),
                finishReason = "stop",
                usageTokens = null,
            )
        }

        override fun stream(req: ChatRequest): Flow<ChatDelta> = emptyFlow()
    }

    /** 按 S 的 MessageStore 签名实现。 */
    private class FakeMessageStore : MessageStore {
        var session: MessageStore.SessionInfo? = null
        val messages = mutableListOf<ChatMessage>()
        var failGetMessages = false
        var cursorAdvances = 0
        var cursorValue = 0L

        override suspend fun ensurePeer(peerId: CorePeerId, displayName: String?, isSelf: Boolean, now: Long) {}
        override suspend fun createSession(peerId: CorePeerId, now: Long): SessionId =
            throw UnsupportedOperationException()
        override suspend fun getOrCreateSession(peerId: CorePeerId, now: Long): SessionId =
            throw UnsupportedOperationException()

        override suspend fun appendMessage(message: ChatMessage, rawJson: String?) {}
        override suspend fun appendMessages(messages: List<ChatMessage>) {}

        override suspend fun getMessages(sessionId: SessionId, fromTs: Long, uptoTs: Long): List<ChatMessage> {
            if (failGetMessages) throw RuntimeException("read failed")
            return messages.filter { it.ts in fromTs..uptoTs }.sortedBy { it.ts }
        }

        override suspend fun getSessionMessages(sessionId: SessionId): List<ChatMessage> = messages

        override suspend fun getSession(sessionId: SessionId): MessageStore.SessionInfo? = session

        override suspend fun listSessions(state: String?): List<MessageStore.SessionInfo> =
            listOfNotNull(session).filter { state == null || it.state == state }

        override suspend fun findExpiredActiveSessions(nowMs: Long, warmGapMs: Long): List<MessageStore.SessionInfo> =
            listOfNotNull(session).filter { it.state == "active" && it.lastMsgAt < nowMs - warmGapMs }

        override suspend fun updateSessionState(sessionId: SessionId, state: String, lastMsgAt: Long?) {
            session = session?.copy(state = state)
        }

        override suspend fun updateSessionSummary(sessionId: SessionId, summary: String) {
            session = session?.copy(summary = summary)
        }

        override suspend fun advanceExtractionCursor(sessionId: SessionId, uptoTs: Long, now: Long): Boolean {
            val cur = session?.extractedUptoTs
            if (cur != null && uptoTs <= cur) return false // S 的单调语义
            cursorAdvances++
            cursorValue = uptoTs
            session = session?.copy(extractedUptoTs = uptoTs, extractedAt = now)
            return true
        }
    }

    /** 按 S 的 MemoryStore 签名实现（仅覆盖 processor 用到的方法）。 */
    private class FakeMemoryStore : CoreMemoryStore {
        val memories = LinkedHashMap<MemoryId, Memory>()
        val tagsByMemory = HashMap<MemoryId, Set<String>>()
        val created = mutableListOf<MemoryDraft>()
        val confidenceUpdates = mutableListOf<Pair<MemoryId, Confidence>>()
        val appendedSources = mutableListOf<Pair<MemoryId, List<com.goto.memory.model.MessageId>>>()
        var failCreate = false

        override suspend fun createMemory(
            draft: MemoryDraft,
            peerId: CorePeerId,
            sourceSession: SessionId?,
            actor: String,
            now: Long,
        ): MemoryId {
            if (failCreate) throw RuntimeException("create failed")
            created.add(draft)
            val id = MemoryId.generate()
            memories[id] = Memory(
                id = id, peerId = peerId, kind = draft.kind, content = draft.content,
                confidence = draft.confidence, status = MemoryStatus.ACTIVE, importance = draft.importance,
                createdAt = now, updatedAt = now, lastUsedAt = null, useCount = 0,
                supersededBy = null, sourceSession = sourceSession, embeddedAt = null,
            )
            tagsByMemory[id] = draft.tags.toSet()
            return id
        }

        override suspend fun editMemoryContent(
            id: MemoryId, newContent: String, actor: String, changeKind: String, changeNote: String?, now: Long,
        ) = throw UnsupportedOperationException()

        override suspend fun updateConfidence(id: MemoryId, confidence: Confidence, actor: String, changeNote: String?, now: Long) {
            val m = memories.getValue(id)
            memories[id] = m.copy(confidence = confidence, updatedAt = now)
            confidenceUpdates.add(id to confidence)
        }

        override suspend fun appendSources(id: MemoryId, messageIds: List<com.goto.memory.model.MessageId>) {
            appendedSources.add(id to messageIds)
        }

        override suspend fun supersede(id: MemoryId, supersededBy: MemoryId, actor: String, changeNote: String?, now: Long) =
            throw UnsupportedOperationException()

        override suspend fun softDelete(id: MemoryId, actor: String, changeNote: String?, now: Long) =
            throw UnsupportedOperationException()

        override suspend fun hardDelete(id: MemoryId) = throw UnsupportedOperationException()

        override suspend fun markEmbedded(id: MemoryId, embeddedAt: Long) = throw UnsupportedOperationException()

        override suspend fun findUnembedded(limit: Int): List<Memory> = emptyList()

        override suspend fun getMemory(id: MemoryId): Memory? = memories[id]

        override suspend fun getMemories(ids: Collection<MemoryId>): List<Memory> =
            ids.mapNotNull { memories[it] }

        override suspend fun getTags(memoryIds: Collection<MemoryId>): Map<MemoryId, Set<String>> =
            memoryIds.mapNotNull { id -> tagsByMemory[id]?.let { id to it } }.toMap()

        override suspend fun getSources(memoryId: MemoryId): List<SourceRef> = emptyList()

        override suspend fun getVersions(memoryId: MemoryId): List<VersionRecord> = emptyList()

        override suspend fun listMemories(
            peerId: CorePeerId, status: MemoryStatus?, kind: MemoryKind?,
        ): List<Memory> = memories.values.filter { it.peerId == peerId }

        override suspend fun findByTags(peerId: CorePeerId, tags: Collection<String>, limit: Int): List<Memory> =
            memories.values.filter { m ->
                val t = tagsByMemory[m.id] ?: emptySet()
                tags.any { it in t }
            }

        override suspend fun findHighImportance(peerId: CorePeerId, minImportance: Float, limit: Int): List<Memory> = emptyList()

        override suspend fun logUsage(records: List<UsageRecord>) = throw UnsupportedOperationException()

        override suspend fun touchUsage(memoryIds: Collection<MemoryId>, now: Long) =
            throw UnsupportedOperationException()

        override suspend fun getUsageHistory(memoryId: MemoryId, limit: Int): List<UsageRecord> = emptyList()
    }

    /** 按 S 的 SearchIndexStore 签名实现；FTS 按 draft.content 精确脚本命中。 */
    private class FakeSearchIndexStore(
        private val ftsByQuery: MutableMap<String, List<FtsHit>> = mutableMapOf(),
        private var vecAvailable: Boolean = false,
    ) : SearchIndexStore {
        override val vectorAvailable: Boolean get() = vecAvailable

        override suspend fun searchFts(peerId: CorePeerId, query: String, kind: MemoryKind?, limit: Int): List<FtsHit> =
            ftsByQuery[query] ?: emptyList()

        override suspend fun lastFtsQueryWasFallback(): Boolean = false

        override suspend fun knn(peerId: CorePeerId, queryEmbedding: FloatArray, k: Int): List<VecHit> = emptyList()

        override suspend fun upsertVector(memoryId: MemoryId, peerId: CorePeerId, embedding: FloatArray) {}

        override suspend fun deleteVector(memoryId: MemoryId) {}

        override suspend fun vectorDim(): Int = if (vecAvailable) 768 else -1

        override suspend fun rebuildFts() {}
    }

    /** 按 S 的 RuntimeMetaPort 签名实现。 */
    private class FakeRuntimeMeta : RuntimeMetaPort {
        val map = mutableMapOf<String, String>()
        override suspend fun get(key: String): String? = map[key]
        override suspend fun put(key: String, value: String) { map[key] = value }
    }

    // ============================ fixtures ============================

    private val peer = CorePeerId("peer1")
    private val session = SessionId("s1")

    private fun msg(n: Int, ts: Long, content: String = "消息$n", direction: String = "inbound") =
        ChatMessage(
            id = MessageId("m$n"), sessionId = session, peerId = peer,
            direction = direction, msgType = "text", content = content, ts = ts,
        )

    private fun batch(messages: List<ChatMessage>, uptoTs: Long = 1_000) = MessageBatch(
        sessionId = session, peerId = peer, fromTs = 0, uptoTs = uptoTs,
        messages = messages, prevSummary = "上一段：聊过天气", peerDisplayName = "小明",
    )

    private fun sessionInfo(
        cursor: Long? = 0, state: String = "warm", lastMsgAt: Long = 1_000, peerId: CorePeerId = peer,
    ) = MessageStore.SessionInfo(
        id = session, peerId = peerId, startedAt = 0, lastMsgAt = lastMsgAt,
        state = state, summary = "上一段：聊过天气", extractedUptoTs = cursor, extractedAt = null,
    )

    private fun existingMemory(
        id: String, content: String, confidence: Confidence = Confidence.INFERRED, tags: Set<String> = emptySet(),
    ) = Memory(
        id = MemoryId(id), peerId = peer, kind = MemoryKind.SEMANTIC, content = content,
        confidence = confidence, status = MemoryStatus.ACTIVE, importance = 0.6f,
        createdAt = 100, updatedAt = 100, lastUsedAt = null, useCount = 0,
        supersededBy = null, sourceSession = null, embeddedAt = null,
    )

    // ============================ 1. 提取解析与校验 ============================

    @Test
    fun `提取 - 白名单与校验规则`() = runTest {
        val json = """
        [
          {"content":"用户对花生过敏","kind":"semantic","confidence":"user_stated","importance":0.95,"tags":["健康","饮食","饮食","其他标签1","其他标签2","超出的标签"],"sources":[1],"reason":"用户明确声明"},
          {"content":"坏 kind","kind":"wrong_kind","confidence":"user_stated","importance":0.5,"sources":[1],"reason":"x"},
          {"content":"坏 confidence","kind":"semantic","confidence":"guessing","importance":0.5,"sources":[1],"reason":"x"},
          {"content":"importance 越界","kind":"semantic","confidence":"inferred","importance":5.0,"sources":[2],"reason":"x"},
          {"content":"   ","kind":"semantic","confidence":"inferred","importance":0.5,"sources":[1],"reason":"x"},
          {"content":"无有效来源","kind":"semantic","confidence":"inferred","importance":0.5,"sources":[99],"reason":"x"},
          {"content":"用户对花生过敏","kind":"semantic","confidence":"user_stated","importance":0.9,"sources":[1],"reason":"完全重复"},
          {"content":"综合归纳不足两源","kind":"semantic","confidence":"synthesized","importance":0.6,"sources":[1],"reason":"x"},
          {"content":"综合归纳两源","kind":"semantic","confidence":"synthesized","importance":0.6,"sources":[1,2],"reason":"x"}
        ]
        """.trimIndent()
        val llm = FakeLlmClient(mutableListOf(json))
        val stage = ExtractionStage(PromptRunner(llm, model = "test-model"))
        val b = batch(listOf(msg(1, 500), msg(2, 900, direction = "outbound")))

        val outcome = stage.processWithReport(b)

        assertEquals(0, outcome.failedChunkCount)
        val drafts = outcome.drafts
        // 有效 4 条：花生过敏 / importance越界(钳制) / 综合归纳不足两源(降级inferred) / 综合归纳两源
        // — 坏 kind、坏 confidence、空内容、无效来源、完全重复 被剔除
        assertEquals(4, drafts.size)

        val first = drafts[0]
        assertEquals("用户对花生过敏", first.content)
        assertEquals(MemoryKind.SEMANTIC, first.kind)
        assertEquals(ValidationConfidence.USER_STATED, first.confidence)
        assertEquals(0.95f, first.importance)
        assertEquals(listOf(MessageId("m1")), first.sourceMessageIds)
        // tags 去重 + 截断到 5
        assertEquals(listOf("健康", "饮食", "其他标签1", "其他标签2", "超出的标签"), first.tags)

        // importance clamp 到 [0,1]
        assertEquals(1.0f, drafts[1].importance)
        assertEquals(MessageId("m2"), drafts[1].sourceMessageIds.single())

        // synthesized 单源 → 降级 inferred；两源 → 保持 synthesized
        assertEquals(ValidationConfidence.INFERRED, drafts[2].confidence)
        assertEquals("综合归纳不足两源", drafts[2].content)
        assertEquals(ValidationConfidence.SYNTHESIZED, drafts[3].confidence)
        assertEquals("综合归纳两源", drafts[3].content)

        // JSON mode 强制开启
        assertTrue(llm.requests.single().responseFormatJson)
    }

    @Test
    fun `提取 - JSON 解析失败重试 1 次后成功`() = runTest {
        val valid = """[{"content":"用户在学吉他","kind":"semantic","confidence":"user_stated","importance":0.6,"tags":["音乐"],"sources":[1],"reason":"明确声明"}]"""
        val llm = FakeLlmClient(mutableListOf("这不是 JSON", valid))
        val stage = ExtractionStage(PromptRunner(llm, model = "m"))
        val outcome = stage.processWithReport(batch(listOf(msg(1, 500))))
        assertEquals(0, outcome.failedChunkCount)
        assertEquals(1, outcome.drafts.size)
        assertEquals(2, llm.requests.size) // 首次失败 + 重试 1 次
    }

    @Test
    fun `提取 - 两次均失败则本块跳过并告警`() = runTest {
        val llm = FakeLlmClient(mutableListOf("垃圾输出1", "垃圾输出2"))
        val runner = PromptRunner(llm, model = "m")
        val outcome = ExtractionStage(runner).processWithReport(batch(listOf(msg(1, 500))))
        assertEquals(1, outcome.failedChunkCount)
        assertTrue(outcome.drafts.isEmpty())
        assertEquals(2, llm.requests.size)
    }

    @Test
    fun `提取 - 代码围栏与对象包裹的宽容解析`() {
        val runner = PromptRunner(FakeLlmClient(), model = "m")
        val fenced = runner.parseJsonArrayLenient("```json\n[{\"a\":1}]\n```")
        assertIs<PromptRunner.ParseOk>(fenced)
        assertEquals(1, fenced.array.size)

        val wrapped = runner.parseJsonArrayLenient("""{"data":[{"a":1}]}""")
        assertIs<PromptRunner.ParseOk>(wrapped)
        assertEquals(1, wrapped.array.size)

        val bare = runner.parseJsonArrayLenient("完全不是 JSON")
        assertIs<PromptRunner.ParseFail>(bare)
    }

    // ============================ 2. 分块与重叠 ============================

    @Test
    fun `分块 - 超长分块且块间重叠 2 条、全局编号一致`() = runTest {
        val llm = FakeLlmClient() // default "[]"
        val runner = PromptRunner(llm, model = "m", chunkTokens = 2_000, overlapMessages = 2)
        // 每条 100 个 CJK 字 → cost = 100 + 8 = 108；窗口预算 2000-600=1400 → 每窗 12 条
        val messages = (1..20).map { n -> msg(n, n * 100L, content = "记".repeat(100)) }
        val b = batch(messages)

        val windows = runner.chunkTranscript(messages)
        assertEquals(2, windows.size)
        assertEquals(0, windows[0].second)          // 第一窗起始下标
        assertEquals(10, windows[1].second)         // 12 - overlap 2
        assertEquals(listOf(messages[10].id, messages[11].id), windows[1].first.take(2).map { it.id })

        // 每窗一次 LLM 调用；重叠消息在两窗中携带相同全局编号 [11]
        val outcome = ExtractionStage(runner).processWithReport(b)
        assertEquals(0, outcome.failedChunkCount)
        assertEquals(2, llm.requests.size)
        val prompt1 = llm.requests[0].messages.single().content!!
        val prompt2 = llm.requests[1].messages.single().content!!
        assertTrue("[11] peer " in prompt1, "首窗应含全局编号 [11]")
        assertTrue("[11] peer " in prompt2, "次窗重叠消息应携带相同编号 [11]")
        assertTrue("小明" in prompt1 && "上一段：聊过天气" in prompt1, "模板变量应填充")
        assertTrue("[20] peer " in prompt2, "次窗应覆盖到末条消息")
    }

    @Test
    fun `分块 - 短批次不分块`() {
        val runner = PromptRunner(FakeLlmClient(), model = "m")
        val messages = (1..3).map { n -> msg(n, n * 100L) }
        val windows = runner.chunkTranscript(messages)
        assertEquals(1, windows.size)
        assertEquals(0, windows[0].second)
        assertEquals(3, windows[0].first.size)
    }

    @Test
    fun `TokenEstimator - CJK 1字1token 其他 4chars 1token`() {
        assertEquals(1, TokenEstimator.estimate("abcd"))
        assertEquals(4, TokenEstimator.estimate("中文测试"))
        // 4 CJK + 6 ASCII → 4 + ceil(6/4)=2 → 6
        assertEquals(6, TokenEstimator.estimate("中英混合abcdef"))
    }

    // ============================ 3. 阈值分流三区间 ============================

    private fun draft(
        content: String,
        confidence: Confidence = Confidence.INFERRED,
        tags: List<String> = emptyList(),
    ) = MemoryDraft(
        content = content, kind = MemoryKind.SEMANTIC, confidence = confidence,
        importance = 0.6f, tags = tags, sourceMessageIds = listOf(MessageId("m1")),
        draftReason = "test",
    )

    @Test
    fun `整理 - 三区间分流与 confidence 升级`() = runTest {
        val memStore = FakeMemoryStore()
        memStore.memories[MemoryId("mem1")] = existingMemory("mem1", "用户对花生过敏")
        memStore.tagsByMemory[MemoryId("mem1")] = setOf("健康", "饮食")
        val search = FakeSearchIndexStore(
            ftsByQuery = mutableMapOf(
                "用户对花生过敏" to listOf(FtsHit(MemoryId("mem1"), 0.95f, "")),
                "用户喜欢徒步" to listOf(FtsHit(MemoryId("mem1"), 0.80f, "")),
                "用户在成都工作" to listOf(FtsHit(MemoryId("mem1"), 0.50f, "")),
            ),
        )
        val stage = ConsolidationStage(memStore, search)

        val reports = stage.process(
            listOf(
                draft("用户对花生过敏", Confidence.USER_STATED),
                draft("用户喜欢徒步"),
                draft("用户在成都工作"),
            ),
            peerId = peer, sourceSession = session, now = 1_000L,
        )

        // 区间1 sim 0.95 ≥ T_dup(L1=0.95)：重复丢弃 + confidence 升级 + 来源并入
        assertEquals("duplicate_dropped", reports[0].action)
        assertEquals(MemoryId("mem1"), reports[0].targetMemoryId)
        assertEquals(1, memStore.confidenceUpdates.size)
        assertEquals(Confidence.USER_STATED, memStore.confidenceUpdates[0].second)
        assertEquals(1, memStore.appendedSources.size)

        // 区间2 0.75≤sim<0.95：M1 中间带按新建
        assertEquals("created", reports[1].action)
        // 区间3 sim<0.75：直接新建
        assertEquals("created", reports[2].action)
        assertEquals(2, memStore.created.size)
    }

    @Test
    fun `整理 - 重复但 confidence 不更高则仅丢弃`() = runTest {
        val memStore = FakeMemoryStore()
        memStore.memories[MemoryId("mem1")] = existingMemory("mem1", "用户对花生过敏", Confidence.USER_STATED)
        val search = FakeSearchIndexStore(
            ftsByQuery = mutableMapOf("用户对花生过敏" to listOf(FtsHit(MemoryId("mem1"), 0.97f, ""))),
        )
        val stage = ConsolidationStage(memStore, search)
        val report = stage.processOne(draft("用户对花生过敏", Confidence.INFERRED), peer, session, 1_000)

        assertEquals("duplicate_dropped", report.action)
        assertTrue(memStore.confidenceUpdates.isEmpty(), "不升级 → 无 updateConfidence")
        assertTrue(memStore.created.isEmpty(), "不升级 → 无 createMemory")
        assertTrue("不升级" in report.rationale)
    }

    @Test
    fun `整理 - 向量通道未 ready 时 T_dup 上调一档 L1 降级`() = runTest {
        val memStore = FakeMemoryStore()
        memStore.memories[MemoryId("mem1")] = existingMemory("mem1", "x")
        // vectorAvailable=false（未 ready）→ T_dup 0.92→0.95：0.93 不判重 → 中间带新建
        val search = FakeSearchIndexStore(
            ftsByQuery = mutableMapOf("q1" to listOf(FtsHit(MemoryId("mem1"), 0.93f, ""))),
            vecAvailable = false,
        )
        val stage = ConsolidationStage(memStore, search)
        val report = stage.processOne(draft("q1"), peer, session, 1_000)
        assertEquals("created", report.action)
        assertTrue("中间带" in report.rationale)

        // 向量通道可用 → T_dup 维持 0.92：0.93 判重丢弃
        val search2 = FakeSearchIndexStore(
            ftsByQuery = mutableMapOf("q1" to listOf(FtsHit(MemoryId("mem1"), 0.93f, ""))),
            vecAvailable = true,
        )
        val stage2 = ConsolidationStage(memStore, search2)
        val report2 = stage2.processOne(draft("q1"), peer, session, 1_000)
        assertEquals("duplicate_dropped", report2.action)
    }

    @Test
    fun `整理 - tag 通道命中参与并集、无候选直接新建`() = runTest {
        val memStore = FakeMemoryStore()
        memStore.memories[MemoryId("mem1")] = existingMemory("mem1", "用户对花生过敏", tags = setOf("健康", "饮食"))
        memStore.tagsByMemory[MemoryId("mem1")] = setOf("健康", "饮食")
        val stage = ConsolidationStage(memStore, FakeSearchIndexStore())

        // draft tags 全部重叠 → sim = 1.0 ≥ T_dup → 判重丢弃（tag 通道有效）
        val report = stage.processOne(draft("全新表述", tags = listOf("健康", "饮食")), peer, session, 1_000)
        assertEquals("duplicate_dropped", report.action)

        // 无候选 → 直接新建
        val stage2 = ConsolidationStage(memStore, FakeSearchIndexStore())
        val report2 = stage2.processOne(draft("全新记忆内容"), peer, session, 1_000)
        assertEquals("created", report2.action)
        val created = memStore.created.single()
        assertEquals("全新记忆内容", created.content)
        assertEquals(peer, memStore.memories.values.first { it.content == "全新记忆内容" }.peerId)
    }

    // ============================ 4. 游标幂等 ============================

    @Test
    fun `管线 - 成功后重复触发 no-op`() = runTest {
        val llm = FakeLlmClient(defaultResponse = "[]")
        val msgStore = FakeMessageStore().apply {
            session = sessionInfo(cursor = 0)
            messages.addAll(listOf(msg(1, 500), msg(2, 1_000)))
        }
        val pipeline = makePipeline(llm, msgStore)

        pipeline.ingestSessionClosed(session)
        assertEquals(1, llm.requests.size)
        assertEquals(1, msgStore.cursorAdvances)
        assertEquals(1_000L, msgStore.cursorValue) // 游标推进到 lastMsgAt

        // 重复触发：(1000,1000] 过滤后无新消息 → no-op，不调 LLM、不再推进
        pipeline.ingestSessionClosed(session)
        assertEquals(1, llm.requests.size)
        assertEquals(1, msgStore.cursorAdvances)
    }

    @Test
    fun `管线 - 会话不存在或无消息 no-op`() = runTest {
        val llm = FakeLlmClient()
        val msgStore = FakeMessageStore() // session = null
        makePipeline(llm, msgStore).ingestSessionClosed(session)
        assertEquals(0, llm.requests.size)

        val msgStore2 = FakeMessageStore().apply { session = sessionInfo(cursor = 1_000) } // 无新消息
        makePipeline(llm, msgStore2).ingestSessionClosed(session)
        assertEquals(0, llm.requests.size)
    }

    // ============================ 5. 失败不推进游标 ============================

    @Test
    fun `管线 - 读消息失败不推进游标并计数`() = runTest {
        val llm = FakeLlmClient()
        val msgStore = FakeMessageStore().apply {
            session = sessionInfo(cursor = 0)
            failGetMessages = true
        }
        val runtimeMeta = FakeRuntimeMeta()
        val pipeline = makePipeline(llm, msgStore, runtimeMeta)
        pipeline.ingestSessionClosed(session)

        assertTrue(msgStore.cursorAdvances == 0, "失败不推进游标")
        assertEquals("1", runtimeMeta.map["extract_fail_count:s1"])
        assertFalse(pipeline.isNeedsAttention(session))
        assertEquals(0, llm.requests.size)
    }

    @Test
    fun `管线 - 落库失败不推进游标，连续 3 次标记 needs_attention`() = runTest {
        val valid = """[{"content":"用户在学吉他","kind":"semantic","confidence":"user_stated","importance":0.6,"tags":["音乐"],"sources":[1],"reason":"x"}]"""
        val llm = FakeLlmClient(defaultResponse = valid)
        val msgStore = FakeMessageStore().apply {
            session = sessionInfo(cursor = 0)
            messages.add(msg(1, 500))
        }
        val memStore = FakeMemoryStore().apply { failCreate = true }
        val runtimeMeta = FakeRuntimeMeta()
        val pipeline = makePipeline(llm, msgStore, runtimeMeta, memStore)

        repeat(3) { pipeline.ingestSessionClosed(session) }

        assertEquals(0, msgStore.cursorAdvances)
        assertEquals("3", runtimeMeta.map["extract_fail_count:s1"])
        assertTrue(pipeline.isNeedsAttention(session))

        // T2 兜底对 needs_attention 会话跳过（LLM 不再被调用）
        val callsBefore = llm.requests.size
        msgStore.session = msgStore.session?.copy(state = "active", lastMsgAt = 100_000)
        pipeline.runSweep(now = 200_000)
        assertEquals(callsBefore, llm.requests.size)

        // 管理端确认后清除 → 恢复自动重试
        pipeline.clearNeedsAttention(session)
        assertFalse(pipeline.isNeedsAttention(session))
        assertEquals("0", runtimeMeta.map["extract_fail_count:s1"])
    }

    // ============================ 6. 触发器 T2 / T3 ============================

    @Test
    fun `管线 - T2 兜底扫描静默超 warm_gap 的 active 会话`() = runTest {
        val llm = FakeLlmClient(defaultResponse = "[]")
        val msgStore = FakeMessageStore().apply {
            session = sessionInfo(cursor = 0, state = "active", lastMsgAt = 300_000)
            messages.add(msg(1, 300_000))
        }
        val pipeline = makePipeline(llm, msgStore, warmGapMs = 5 * 60 * 1000)

        // 未超时（静默 10s < 5min）→ 不触发
        pipeline.runSweep(now = 310_000)
        assertEquals(0, llm.requests.size)

        // 超时（静默 ~6.7min > 5min warm_gap）→ 触发并推进游标
        pipeline.runSweep(now = 700_000)
        assertEquals(1, llm.requests.size)
        assertEquals(300_000L, msgStore.cursorValue)
    }

    @Test
    fun `管线 - T3 手动 force 全量重提`() = runTest {
        val llm = FakeLlmClient(defaultResponse = "[]")
        val msgStore = FakeMessageStore().apply {
            session = sessionInfo(cursor = 1_000)
            messages.addAll(listOf(msg(1, 500), msg(2, 1_000)))
        }
        val pipeline = makePipeline(llm, msgStore)

        // 不 force：游标已是 1000，(1000,1000] 无新消息 → no-op
        pipeline.triggerManual(session)
        assertEquals(0, llm.requests.size)

        // force：从 0 全量重提（闭区间读 [0,1000]，LLM 重新调用）
        pipeline.triggerManual(session, force = true)
        assertEquals(1, llm.requests.size)
        // 游标已在 1000：S 的单调推进语义下 same-value 不再写（幂等游标本就到位）
        assertEquals(0, msgStore.cursorAdvances)
    }

    // ============================ helpers ============================

    private fun makePipeline(
        llm: FakeLlmClient,
        msgStore: FakeMessageStore,
        runtimeMeta: FakeRuntimeMeta = FakeRuntimeMeta(),
        memStore: FakeMemoryStore = FakeMemoryStore(),
        warmGapMs: Long = 5 * 60 * 1000,
    ): Pipeline {
        val extraction = ExtractionStage(PromptRunner(llm, model = "test-model"))
        val consolidation = ConsolidationStage(memStore, FakeSearchIndexStore())
        return Pipeline(msgStore, extraction, consolidation, runtimeMeta, warmGapMs = warmGapMs)
    }
}

private typealias ValidationConfidence = Confidence
