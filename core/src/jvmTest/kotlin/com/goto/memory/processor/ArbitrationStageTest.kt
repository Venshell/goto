package com.goto.memory.processor

import com.goto.memory.llm.ChatDelta
import com.goto.memory.llm.ChatRequest
import com.goto.memory.llm.ChatResponse
import com.goto.memory.llm.LlmClient
import com.goto.memory.model.Confidence
import com.goto.memory.model.CorePeerId
import com.goto.memory.model.Memory
import com.goto.memory.model.MemoryDraft
import com.goto.memory.model.MemoryId
import com.goto.memory.model.MemoryKind
import com.goto.memory.model.MessageId
import com.goto.memory.model.SessionId
import com.goto.memory.model.SourceRef
import com.goto.memory.model.UsageRecord
import com.goto.memory.model.VersionRecord
import com.goto.memory.model.newUlid
import com.goto.memory.store.ports.MemoryEntityRef
import com.goto.memory.store.ports.MemoryStore
import com.goto.memory.store.ports.SearchIndexStore
import com.goto.memory.store.ports.SearchIndexStore.FtsHit
import com.goto.memory.store.ports.SearchIndexStore.VecHit
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * M2-A 仲裁与冲突检测单测（fake LLM + fake stores，M1-CONTRACT 公共约定 2 的 fake 模式）。
 * 覆盖（M2-CONTRACT M2-A 测试清单）：
 * 1. 仲裁四判定 fake-LLM 表驱动（merge_into / supersede / mark_conflict / create_new）；
 * 2. §3.4 确定性守卫：episodic 永不合并、target 不匹配、merged_content 空、坏 action 兜底；
 * 3. 时间窗规则：窗外候选不改旧记忆（新建+标注），窗内允许 merge/supersede；
 * 4. 中间带委托：arbitration=null 保持 M1 行为；非 null 走仲裁且不重复落库；
 * 5. 冲突双向查询（fake store 双向对称断言；真实 SQL 覆盖在 JdbcConflictStoreTest）。
 */
class ArbitrationStageTest {

    // ============================ fakes ============================

    /** 固定脚本输出的 LLM。responses 依次消费，耗尽后返回 defaultResponse。 */
    private class FakeLlmClient(
        private val responses: MutableList<String> = mutableListOf(),
        private val defaultResponse: String = "{}",
    ) : LlmClient {
        val requests = mutableListOf<ChatRequest>()

        override suspend fun chat(req: ChatRequest): ChatResponse {
            requests.add(req)
            return ChatResponse(
                content = responses.removeFirstOrNull() ?: defaultResponse,
                toolCalls = emptyList(),
                finishReason = "stop",
                usageTokens = null,
            )
        }

        override fun stream(req: ChatRequest): Flow<ChatDelta> = emptyFlow()
    }

    /** 按 S 的 MemoryStore 签名实现，覆盖 M2-A 用到的全部方法（冲突行为双向对称）。 */
    private class FakeMemoryStore : MemoryStore {
        val memories = LinkedHashMap<MemoryId, Memory>()
        val tagsByMemory = HashMap<MemoryId, Set<String>>()
        val versions = HashMap<MemoryId, MutableList<VersionRecord>>()
        val created = mutableListOf<MemoryDraft>()
        val superseded = mutableListOf<Triple<MemoryId, MemoryId, String?>>()
        val edited = mutableListOf<Pair<MemoryId, String>>()
        val appendedSources = mutableListOf<Pair<MemoryId, List<MessageId>>>()
        /** 双向冲突边（对称存储）；查询按「from=memoryId OR to=memoryId」语义展开。 */
        val conflictEdges = LinkedHashSet<Pair<String, String>>()

        override suspend fun createMemory(
            draft: MemoryDraft,
            peerId: CorePeerId,
            sourceSession: SessionId?,
            actor: String,
            now: Long,
        ): MemoryId {
            created.add(draft)
            val id = MemoryId.generate()
            memories[id] = com.goto.memory.model.Memory(
                id = id, peerId = peerId, kind = draft.kind, content = draft.content,
                confidence = draft.confidence,
                status = com.goto.memory.model.MemoryStatus.ACTIVE,
                importance = draft.importance, createdAt = now, updatedAt = now,
                lastUsedAt = null, useCount = 0, supersededBy = null,
                sourceSession = sourceSession, embeddedAt = null,
            )
            tagsByMemory[id] = draft.tags.toSet()
            versions[id] = mutableListOf(
                VersionRecord(newUlid(), id, 1, draft.content, draft.confidence, "created", draft.draftReason, now, actor),
            )
            return id
        }

        override suspend fun editMemoryContent(
            id: MemoryId, newContent: String, actor: String, changeKind: String, changeNote: String?, now: Long,
        ) {
            val m = memories.getValue(id)
            memories[id] = m.copy(content = newContent, updatedAt = now)
            edited.add(id to changeKind)
            val list = versions.getOrPut(id) { mutableListOf() }
            val nextNo = (list.maxOfOrNull { it.versionNo } ?: 0) + 1
            list.add(
                VersionRecord(newUlid(), id, nextNo, newContent, m.confidence, changeKind, changeNote, now, actor),
            )
        }

        override suspend fun updateConfidence(
            id: MemoryId, confidence: Confidence, actor: String, changeNote: String?, now: Long,
        ) {
            memories[id] = memories.getValue(id).copy(confidence = confidence, updatedAt = now)
        }

        override suspend fun appendSources(id: MemoryId, messageIds: List<MessageId>) {
            appendedSources.add(id to messageIds)
        }

        override suspend fun supersede(id: MemoryId, supersededBy: MemoryId, actor: String, changeNote: String?, now: Long) {
            val m = memories.getValue(id)
            memories[id] = m.copy(
                status = com.goto.memory.model.MemoryStatus.SUPERSEDED,
                supersededBy = supersededBy, updatedAt = now,
            )
            superseded.add(Triple(id, supersededBy, changeNote))
        }

        override suspend fun softDelete(id: MemoryId, actor: String, changeNote: String?, now: Long) {
            memories[id] = memories.getValue(id).copy(
                status = com.goto.memory.model.MemoryStatus.DELETED, updatedAt = now,
            )
        }

        override suspend fun hardDelete(id: MemoryId) {
            memories.remove(id)
            conflictEdges.removeAll { it.first == id.value || it.second == id.value }
        }

        override suspend fun markEmbedded(id: MemoryId, embeddedAt: Long) = Unit
        override suspend fun findUnembedded(limit: Int): List<Memory> = emptyList()

        override suspend fun markConflictPair(memoryIdA: MemoryId, memoryIdB: MemoryId, now: Long) {
            if (memoryIdA == memoryIdB) return
            conflictEdges.add(memoryIdA.value to memoryIdB.value)
            conflictEdges.add(memoryIdB.value to memoryIdA.value)
        }

        override suspend fun findConflictingIds(memoryId: MemoryId): List<MemoryId> =
            conflictEdges
                .filter { (a, b) -> a == memoryId.value || b == memoryId.value }
                .map { (a, b) -> if (a == memoryId.value) b else a }
                .filter { it != memoryId.value }
                .distinct()
                .filter { other -> memories[MemoryId(other)] != null }
                .map(::MemoryId)
                .sortedBy { it.value }

        override suspend fun getMemoryEntities(memoryId: MemoryId): List<MemoryEntityRef> =
            conflictEdges.filter { it.first == memoryId.value }.map {
                MemoryEntityRef(MemoryId(it.first), it.second, "contradicts")
            }

        override suspend fun findConflictPairs(peerId: CorePeerId): List<Pair<MemoryId, MemoryId>> =
            conflictEdges.map { MemoryId(it.first) to MemoryId(it.second) }
                .distinctBy { (a, b) -> listOf(a.value, b.value).sorted() }

        override suspend fun getMemory(id: MemoryId): Memory? = memories[id]

        override suspend fun getMemories(ids: Collection<MemoryId>): List<Memory> = ids.mapNotNull { memories[it] }

        override suspend fun getTags(memoryIds: Collection<MemoryId>): Map<MemoryId, Set<String>> =
            memoryIds.mapNotNull { id -> tagsByMemory[id]?.let { id to it } }.toMap()

        override suspend fun getSources(memoryId: MemoryId): List<SourceRef> = emptyList()

        override suspend fun getVersions(memoryId: MemoryId): List<VersionRecord> =
            versions[memoryId] ?: emptyList()

        override suspend fun listMemories(
            peerId: CorePeerId, status: com.goto.memory.model.MemoryStatus?, kind: MemoryKind?,
        ): List<Memory> = memories.values.filter { it.peerId == peerId }

        override suspend fun findByTags(peerId: CorePeerId, tags: Collection<String>, limit: Int): List<Memory> =
            memories.values.filter { m -> (tagsByMemory[m.id] ?: emptySet()).any { it in tags } }

        override suspend fun findHighImportance(peerId: CorePeerId, minImportance: Float, limit: Int): List<Memory> = emptyList()

        override suspend fun logUsage(records: List<UsageRecord>) = Unit
        override suspend fun touchUsage(memoryIds: Collection<MemoryId>, now: Long) = Unit
        override suspend fun getUsageHistory(memoryId: MemoryId, limit: Int): List<UsageRecord> = emptyList()
    }

    private class FakeSearchIndexStore(
        private val ftsByQuery: MutableMap<String, List<FtsHit>> = mutableMapOf(),
        private var vecAvailable: Boolean = false,
    ) : SearchIndexStore {
        override val vectorAvailable: Boolean get() = vecAvailable
        override suspend fun searchFts(
            peerId: CorePeerId, query: String, kind: MemoryKind?, limit: Int,
        ): List<FtsHit> = ftsByQuery[query] ?: emptyList()
        override suspend fun lastFtsQueryWasFallback(): Boolean = false
        override suspend fun knn(peerId: CorePeerId, queryEmbedding: FloatArray, k: Int): List<VecHit> = emptyList()
        override suspend fun upsertVector(memoryId: MemoryId, peerId: CorePeerId, embedding: FloatArray) = Unit
        override suspend fun deleteVector(memoryId: MemoryId) = Unit
        override suspend fun vectorDim(): Int = if (vecAvailable) 768 else -1
        override suspend fun rebuildFts() = Unit
    }

    // ============================ fixtures ============================

    private val peer = CorePeerId("peer1")
    private val session = SessionId("s1")
    private val now = 1_800_000_000_000L

    private fun draft(
        content: String,
        kind: MemoryKind = MemoryKind.SEMANTIC,
        confidence: Confidence = Confidence.INFERRED,
        tags: List<String> = listOf("健康"),
    ) = MemoryDraft(
        content = content, kind = kind, confidence = confidence,
        importance = 0.6f, tags = tags, sourceMessageIds = listOf(MessageId("m1")),
        draftReason = "仲裁测试",
    )

    private fun candidate(
        id: String,
        content: String,
        kind: MemoryKind = MemoryKind.SEMANTIC,
        updatedAt: Long = now - 10L * 24 * 60 * 60 * 1000, // 默认 10 天前（窗内）
    ) = Memory(
        id = MemoryId(id), peerId = peer, kind = kind, content = content,
        confidence = Confidence.INFERRED,
        status = com.goto.memory.model.MemoryStatus.ACTIVE,
        importance = 0.6f, createdAt = updatedAt, updatedAt = updatedAt,
        lastUsedAt = null, useCount = 0, supersededBy = null,
        sourceSession = null, embeddedAt = null,
    )

    /**
     * 种子候选（含 v1 created 版本行——与真实 createMemory 行为一致；
     * 直接塞 memories map 的候选没有版本链，merge/conflict 断言会失真）。
     */
    private fun FakeMemoryStore.seed(
        content: String,
        id: String = "mem1",
        kind: MemoryKind = MemoryKind.SEMANTIC,
        updatedAt: Long = now - 10L * 24 * 60 * 60 * 1000,
    ): Memory {
        val m = candidate(id, content, kind, updatedAt)
        memories[m.id] = m
        versions[m.id] = mutableListOf(
            VersionRecord(newUlid(), m.id, 1, content, m.confidence, "created", "种子候选", m.createdAt, "processor"),
        )
        return m
    }

    private fun verdictJson(action: String, target: String?, merged: String? = null, note: String? = null): String =
        buildString {
            append("{")
            append("\"action\":\"$action\"")
            if (target != null) append(",\"target_memory_id\":\"$target\"")
            if (merged != null) append(",\"merged_content\":\"$merged\"")
            if (note != null) append(",\"change_note\":\"$note\"")
            append("}")
        }

    private fun stage(memStore: FakeMemoryStore, llm: FakeLlmClient, windowDays: Int = 180) =
        ArbitrationStage(memStore, PromptRunner(llm, model = "test-model"), windowDays = windowDays)

    /** 中间带装配：mem1 在 FTS 以 sim=0.85 命中（T_upd ≤ 0.85 < T_dup）。 */
    private fun consolidationWith(
        memStore: FakeMemoryStore,
        arbitrationStage: ArbitrationStage?,
        ftsQuery: String = "用户对花生过敏",
    ): ConsolidationStage {
        val search = FakeSearchIndexStore(
            ftsByQuery = mutableMapOf(ftsQuery to listOf(FtsHit(MemoryId("mem1"), 0.85f, ""))),
        )
        return ConsolidationStage(memStore, search, arbitration = arbitrationStage)
    }

    // ============================ 1. 四判定表驱动 ============================

    @Test
    fun `仲裁 - 四判定表驱动（merge_into supersede mark_conflict create_new）`() = runTest {
        val cases = listOf(
            // (LLM 输出, 期望 report.action, 期望 supersedes 次数, 期望 conflicts 行数, 期望 created 条数)
            Triple(
                verdictJson("merge_into", "mem1", "用户对花生过敏且每次吃都起疹子", "同一事实局部补充"),
                "merged" to 1,
                0 to 1,
            ),
            Triple(
                verdictJson("supersede", "mem1", null, "用户明确改主意了"),
                "superseded" to 1,
                0 to 1,
            ),
            Triple(
                verdictJson("mark_conflict", "mem1", null, "内容矛盾用户未否定"),
                "marked_conflict" to 0,
                2 to 1,
            ),
            Triple(
                verdictJson("create_new", null, null, "独立新记忆"),
                "created" to 0,
                0 to 1,
            ),
        )

        for ((idx, case) in cases.withIndex()) {
            val json = case.first
            val expectAction = case.second.first
            val expectSupersedes = case.second.second
            val expectConflictRows = case.third.first
            val expectCreated = case.third.second
            val memStore = FakeMemoryStore()
            memStore.seed("用户对花生过敏")
            val llm = FakeLlmClient(mutableListOf(json))
            val report = consolidationWith(memStore, stage(memStore, llm))
                .processOne(draft("用户对花生过敏"), peer, session, now)

            assertEquals(expectAction, report.action, "case#$idx action")
            assertEquals(expectSupersedes, memStore.superseded.size, "case#$idx supersede 次数")
            assertEquals(expectConflictRows, memStore.conflictEdges.size, "case#$idx 冲突双向行数")
            assertEquals(expectCreated, memStore.created.size, "case#$idx 新建条数（不重复落库）")
            // 报告 target 必须指向已落库的新记忆
            assertTrue(
                memStore.memories.containsKey(report.targetMemoryId),
                "case#$idx report.targetMemoryId 应为已落库的新记忆",
            )
            // 草稿来源：supersede/mark_conflict 显式并入新记忆，merge_into 并入旧记忆；
            // create_new 的来源随 createMemory 单事务落库（draft.sourceMessageIds），无显式 append
            if (expectAction != "created") {
                assertTrue(
                    memStore.appendedSources.any { it.second == listOf(MessageId("m1")) },
                    "case#$idx 草稿来源应显式并入（$expectAction）",
                )
            }
            // 中间带确实调用了 LLM（JSON mode 强制开启）
            assertTrue(llm.requests.single().responseFormatJson, "case#$idx 仲裁必须 JSON mode")
            // 模板原文被使用（骨架逐字）
            val prompt = llm.requests.single().messages.single().content!!
            assertTrue("记忆整理仲裁器" in prompt && "episodic 永不合并" in prompt, "case#$idx §3.4 骨架原文")
            assertTrue("target_memory_id" in prompt && "禁止" in prompt, "case#$idx 输出 schema 与禁止事项")
            // 旧记忆版本链：merge/conflict 时旧记忆有追加版本（merged/conflict_resolved）
            if (report.action == "merged" || report.action == "marked_conflict") {
                val oldVersions = memStore.getVersions(MemoryId("mem1"))
                assertTrue(oldVersions.size >= 2, "case#$idx 旧记忆应追加版本（只追加不覆盖）")
            }
        }
    }

    @Test
    fun `仲裁 - merge_into 落库形态（新记忆承载来源、旧记忆 merged 版本 + supersede）`() = runTest {
        val memStore = FakeMemoryStore()
        memStore.seed("用户对花生过敏")
        val llm = FakeLlmClient(
            mutableListOf(verdictJson("merge_into", "mem1", "用户对花生过敏且每次吃都起疹子", "局部补充")),
        )
        val report = consolidationWith(memStore, stage(memStore, llm))
            .processOne(draft("用户对花生过敏"), peer, session, now)

        assertEquals("merged", report.action)
        val newId = report.targetMemoryId!!
        // 旧记忆：内容 = merged_content，status=superseded，superseded_by=新 id
        val old = memStore.memories.getValue(MemoryId("mem1"))
        assertEquals("用户对花生过敏且每次吃都起疹子", old.content)
        assertEquals(com.goto.memory.model.MemoryStatus.SUPERSEDED, old.status)
        assertEquals(newId.value, old.supersededBy?.value)
        // 旧记忆版本链保留旧内容（v1=旧内容 created，v2=合并内容 merged）
        val versions = memStore.getVersions(MemoryId("mem1"))
        assertEquals("用户对花生过敏", versions[0].content)
        assertEquals("merged", versions[1].changeKind)
        assertEquals("用户对花生过敏且每次吃都起疹子", versions[1].content)
        // 新记忆为 active 且承载草稿来源（merge 时来源并入旧记忆再随 supersede 保留）
        assertEquals(com.goto.memory.model.MemoryStatus.ACTIVE, memStore.memories.getValue(newId).status)
        assertEquals(listOf(MemoryId("mem1") to listOf(MessageId("m1"))), memStore.appendedSources)
    }

    @Test
    fun `仲裁 - supersede 落库形态（旧内容留版本链、新记忆 active）`() = runTest {
        val memStore = FakeMemoryStore()
        memStore.seed("用户认为 Kotlin 学习成本高")
        val llm = FakeLlmClient(mutableListOf(verdictJson("supersede", "mem1", null, "用户改主意了")))
        // FTS 以 draft.content 命中（processOne 用 draft.content 召回候选）
        val report = consolidationWith(memStore, stage(memStore, llm), ftsQuery = "用户认为 Kotlin 适合长期项目")
            .processOne(draft("用户认为 Kotlin 适合长期项目"), peer, session, now)

        assertEquals("superseded", report.action)
        val newId = report.targetMemoryId!!
        val old = memStore.memories.getValue(MemoryId("mem1"))
        assertEquals(com.goto.memory.model.MemoryStatus.SUPERSEDED, old.status)
        assertEquals(newId.value, old.supersededBy?.value)
        assertEquals("用户认为 Kotlin 学习成本高", old.content) // 旧内容原样保留
        val versions = memStore.getVersions(MemoryId("mem1"))
        assertEquals("用户认为 Kotlin 学习成本高", versions[0].content)
        assertEquals("用户改主意了", memStore.superseded.single().third) // change_note 透传
        assertEquals(com.goto.memory.model.MemoryStatus.ACTIVE, memStore.memories.getValue(newId).status)
    }

    @Test
    fun `仲裁 - mark_conflict 落库形态（双 active + contradicts 双向 + conflict_resolved 版本）`() = runTest {
        val memStore = FakeMemoryStore()
        memStore.seed("用户认为远程办公更高效")
        val llm = FakeLlmClient(mutableListOf(verdictJson("mark_conflict", "mem1", null, "矛盾未否定")))
        val report = consolidationWith(memStore, stage(memStore, llm), ftsQuery = "用户认为坐班通勤更高效")
            .processOne(draft("用户认为坐班通勤更高效"), peer, session, now)

        assertEquals("marked_conflict", report.action)
        val newId = report.targetMemoryId!!
        // 双 active 共存
        assertEquals(com.goto.memory.model.MemoryStatus.ACTIVE, memStore.memories.getValue(MemoryId("mem1")).status)
        assertEquals(com.goto.memory.model.MemoryStatus.ACTIVE, memStore.memories.getValue(newId).status)
        // 双向两行（(old,new) 与 (new,old)）
        assertEquals(2, memStore.conflictEdges.size)
        assertTrue(memStore.conflictEdges.contains("mem1" to newId.value))
        assertTrue(memStore.conflictEdges.contains(newId.value to "mem1"))
        // 旧记忆追加 conflict_resolved 版本行（内容不变）
        val versions = memStore.getVersions(MemoryId("mem1"))
        assertEquals("conflict_resolved", versions[1].changeKind)
        assertTrue("contradicts" in versions[1].changeNote!!)
        assertEquals("用户认为远程办公更高效", memStore.memories.getValue(MemoryId("mem1")).content)
    }

    // ============================ 2. 确定性守卫 ============================

    @Test
    fun `守卫 - episodic 永不合并（draft 或候选任一为 episodic 都拒绝）`() = runTest {
        for (candidateKind in listOf(MemoryKind.EPISODIC, MemoryKind.SEMANTIC)) {
            val draftKind = if (candidateKind == MemoryKind.EPISODIC) MemoryKind.SEMANTIC else MemoryKind.EPISODIC
            val memStore = FakeMemoryStore()
            memStore.seed("用户去年去了一次西藏", kind = candidateKind)
            val llm = FakeLlmClient(
                mutableListOf(verdictJson("merge_into", "mem1", "任意合并文本", "LLM 想合并")),
            )
            val report = consolidationWith(memStore, stage(memStore, llm), ftsQuery = "用户去年去了一次西藏")
                .processOne(draft("用户去年去了一次西藏", kind = draftKind), peer, session, now)

            assertEquals("created", report.action, "episodic 参与合并必须被守卫拒绝")
            assertTrue("守卫" in report.rationale, "rationale 应写明守卫拒绝：${report.rationale}")
            assertEquals(0, memStore.superseded.size)
            // 草稿不丢：独立新建
            assertEquals(1, memStore.created.size)
        }
    }

    @Test
    fun `守卫 - target_memory_id 与候选不匹配时拒绝执行`() = runTest {
        val memStore = FakeMemoryStore()
        memStore.seed("用户对花生过敏")
        val llm = FakeLlmClient(
            mutableListOf(verdictJson("supersede", "mem-hallucination", null, "幻觉 target")),
        )
        val report = consolidationWith(memStore, stage(memStore, llm))
            .processOne(draft("用户对花生过敏"), peer, session, now)

        assertEquals("created", report.action)
        assertEquals(0, memStore.superseded.size, "幻觉 target 不得改任何旧记忆")
        assertTrue(memStore.memories.getValue(MemoryId("mem1")).status == com.goto.memory.model.MemoryStatus.ACTIVE)
    }

    @Test
    fun `守卫 - merged_content 为空时拒绝合并`() = runTest {
        val memStore = FakeMemoryStore()
        memStore.seed("用户对花生过敏")
        val llm = FakeLlmClient(mutableListOf(verdictJson("merge_into", "mem1", null, null)))
        val report = consolidationWith(memStore, stage(memStore, llm))
            .processOne(draft("用户对花生过敏"), peer, session, now)
        assertEquals("created", report.action)
        assertEquals(0, memStore.superseded.size)
    }

    @Test
    fun `守卫 - 坏 action 与两次解析失败均兜底独立新建`() = runTest {
        // 坏 action 白名单外 → 兜底 create_new
        val memStore = FakeMemoryStore()
        memStore.seed("用户对花生过敏")
        val llmBad = FakeLlmClient(mutableListOf("""{"action":"delete_everything"}"""))
        val reportBad = consolidationWith(memStore, stage(memStore, llmBad))
            .processOne(draft("用户对花生过敏"), peer, session, now)
        assertEquals("created", reportBad.action)
        assertEquals(1, memStore.created.size)

        // 两次均不可解析（重试 1 次后）→ 兜底独立新建，共 2 次 LLM 调用
        val memStore2 = FakeMemoryStore()
        memStore2.seed("用户对花生过敏")
        val llmGarbage = FakeLlmClient(mutableListOf("垃圾1", "垃圾2"))
        val reportG = consolidationWith(memStore2, stage(memStore2, llmGarbage))
            .processOne(draft("用户对花生过敏"), peer, session, now)
        assertEquals("created", reportG.action)
        assertEquals(2, llmGarbage.requests.size)
        assertEquals(1, memStore2.created.size)
    }

    // ============================ 3. 时间窗规则 ============================

    @Test
    fun `时间窗 - 窗外候选不改旧记忆且不调 LLM（新建+标注演化）`() = runTest {
        val memStore = FakeMemoryStore()
        val halfYearAgo = now - 181L * 24 * 60 * 60 * 1000 // 181 天前 > window_days=180
        memStore.seed("用户对花生过敏", updatedAt = halfYearAgo)
        val llm = FakeLlmClient(mutableListOf(verdictJson("supersede", "mem1", null, "不许执行")))
        val report = consolidationWith(memStore, stage(memStore, llm))
            .processOne(draft("用户对花生过敏"), peer, session, now)

        assertEquals("created", report.action)
        assertTrue("时间窗外" in report.rationale, "rationale 应写明时间窗外：${report.rationale}")
        assertTrue("可能演化自旧观点" in memStore.created.single().draftReason, "新建草稿须标注演化")
        assertEquals(0, llm.requests.size, "窗外候选不得调用 LLM")
        assertEquals(0, memStore.superseded.size, "窗外不改旧记忆")
        assertEquals(com.goto.memory.model.MemoryStatus.ACTIVE, memStore.memories.getValue(MemoryId("mem1")).status)
        val newId = report.targetMemoryId!!
        // 双向无冲突标注（窗外只新建+标注）
        assertEquals(0, memStore.conflictEdges.size)
        // 新记忆 active 共存
        assertEquals(com.goto.memory.model.MemoryStatus.ACTIVE, memStore.memories.getValue(newId).status)
    }

    @Test
    fun `时间窗 - 窗内候选允许 merge 与 supersede（边界 180 天整在窗内）`() = runTest {
        // 恰好 180 天：≤ window_days → 允许仲裁（调 LLM）
        val memStore = FakeMemoryStore()
        val exactlyWindow = now - 180L * 24 * 60 * 60 * 1000
        memStore.seed("用户对花生过敏", updatedAt = exactlyWindow)
        val llm = FakeLlmClient(mutableListOf(verdictJson("supersede", "mem1", null, "用户改主意了")))
        val report = consolidationWith(memStore, stage(memStore, llm))
            .processOne(draft("用户对花生过敏"), peer, session, now)
        assertEquals("superseded", report.action)
        assertEquals(1, llm.requests.size, "窗内候选进入 LLM 仲裁")
    }

    @Test
    fun `时间窗 - windowDays 可配（windowDays=0 时任何旧候选都窗外）`() = runTest {
        val memStore = FakeMemoryStore()
        memStore.seed("用户对花生过敏", updatedAt = now - 1_000)
        val llm = FakeLlmClient(mutableListOf(verdictJson("supersede", "mem1")))
        val report = consolidationWith(memStore, stage(memStore, llm, windowDays = 0))
            .processOne(draft("用户对花生过敏"), peer, session, now)
        assertEquals("created", report.action)
        assertEquals(0, llm.requests.size)
    }

    // ============================ 4. 中间带委托（ConsolidationStage 集成） ============================

    @Test
    fun `中间带 - arbitration 为 null 保持 M1 行为（新建 + rationale 原文）`() = runTest {
        val memStore = FakeMemoryStore()
        memStore.seed("用户对花生过敏")
        val report = consolidationWith(memStore, arbitrationStage = null)
            .processOne(draft("用户对花生过敏"), peer, session, now)
        assertEquals("created", report.action)
        assertTrue("中间带" in report.rationale && "M1 按新建" in report.rationale)
        assertEquals(1, memStore.created.size)
    }

    @Test
    fun `中间带 - arbitration 非 null 走仲裁且 ConsolidationStage 不重复落库`() = runTest {
        val memStore = FakeMemoryStore()
        memStore.seed("用户对花生过敏")
        val llm = FakeLlmClient(mutableListOf(verdictJson("create_new", null, null, "独立新记忆")))
        val arb = stage(memStore, llm)
        val report = consolidationWith(memStore, arb).processOne(draft("用户对花生过敏"), peer, session, now)

        assertEquals("created", report.action)
        assertEquals(1, memStore.created.size, "落库只发生一次（由 ArbitrationStage 完成）")
        assertEquals(report.targetMemoryId, memStore.created.size.let { memStore.memories.keys.last() })
        assertTrue("仲裁" in report.rationale)
    }

    @Test
    fun `中间带 - 高于 T_dup 与低于 T_upd 的区间不受仲裁影响`() = runTest {
        // sim=0.96 ≥ T_dup(L1=0.95)：判重丢弃（仲裁不介入）
        val memStore = FakeMemoryStore()
        memStore.seed("用户对花生过敏")
        val searchDup = FakeSearchIndexStore(
            ftsByQuery = mutableMapOf("用户对花生过敏" to listOf(FtsHit(MemoryId("mem1"), 0.96f, ""))),
        )
        val llm = FakeLlmClient()
        val stageDup = ConsolidationStage(
            memStore, searchDup,
            arbitration = stage(memStore, llm),
        )
        val rDup = stageDup.processOne(draft("用户对花生过敏", confidence = Confidence.USER_STATED), peer, session, now)
        assertEquals("duplicate_dropped", rDup.action)
        assertEquals(0, llm.requests.size, "判重区间不得调用仲裁")

        // sim=0.50 < T_upd：直接新建（仲裁不介入）
        val memStore2 = FakeMemoryStore()
        memStore2.seed("用户对花生过敏")
        val searchLow = FakeSearchIndexStore(
            ftsByQuery = mutableMapOf("用户在成都工作" to listOf(FtsHit(MemoryId("mem1"), 0.50f, ""))),
        )
        val stageLow = ConsolidationStage(memStore2, searchLow, arbitration = stage(memStore2, llm))
        val rLow = stageLow.processOne(draft("用户在成都工作"), peer, session, now)
        assertEquals("created", rLow.action)
        assertTrue("独立新建" in rLow.rationale, "低相似区间 rationale 应含「独立新建」：${rLow.rationale}")
        assertEquals(0, llm.requests.size, "低相似区间不得调用仲裁")
    }

    // ============================ 5. 冲突双向查询（fake 端口语义） ============================

    @Test
    fun `冲突查询 - findConflictingIds 双向语义与硬删过滤`() = runTest {
        val memStore = FakeMemoryStore()
        val a = memStore.createMemory(draft("用户喜欢咖啡"), peer, session, "processor", now)
        val b = memStore.createMemory(draft("用户从不喝咖啡"), peer, session, "processor", now + 1)
        val c = memStore.createMemory(draft("用户只喝茶"), peer, session, "processor", now + 2)

        memStore.markConflictPair(a, b, now)
        memStore.markConflictPair(a, c, now)

        // 双向：从 a 与从 b/c 查都能看到彼此（from=memoryId OR to=memoryId；无序集合断言）
        assertEquals(setOf(b.value, c.value), memStore.findConflictingIds(a).map { it.value }.toSet())
        assertEquals(setOf(a.value), memStore.findConflictingIds(b).map { it.value }.toSet())
        assertEquals(setOf(a.value), memStore.findConflictingIds(c).map { it.value }.toSet())

        // 幂等：重复标注无副作用（集合语义，插入序不敏感）
        memStore.markConflictPair(a, b, now)
        assertEquals(setOf(b.value, c.value), memStore.findConflictingIds(a).map { it.value }.toSet())

        // 自查不出现自身
        assertTrue(a.value !in memStore.findConflictingIds(a).map { it.value })

        // 硬删一方后孤行不外泄（单元素，顺序无关）
        memStore.hardDelete(b)
        assertEquals(setOf(c.value), memStore.findConflictingIds(a).map { it.value }.toSet())

        // peer 维度成对清单（审计用）
        val pairs = memStore.findConflictPairs(peer).map { (x, y) -> listOf(x.value, y.value).sorted() }
        assertEquals(setOf(setOf(a.value, c.value)), pairs.distinct().toSet().map { it.toSet() }.toSet())
    }

    // ============================ helpers ============================

    private companion object {
        /** ULID 生成（fake 版本链 id 用）。 */
        fun newUlid(): String = com.goto.memory.model.newUlid()
    }
}
