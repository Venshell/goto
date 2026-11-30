package com.goto.memory.retriever

import com.goto.memory.llm.EmbeddingClient
import com.goto.memory.model.Confidence
import com.goto.memory.model.CorePeerId
import com.goto.memory.model.Memory
import com.goto.memory.model.MemoryId
import com.goto.memory.model.MemoryKind
import com.goto.memory.model.MemoryStatus
import com.goto.memory.model.RetrievalQuery
import com.goto.memory.model.UsageRecord
import com.goto.memory.store.ports.MemoryStore
import com.goto.memory.store.ports.SearchIndexStore
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** HybridRetriever 逻辑测试（fake S 端口；SQL 实现不在本测试范围）。 */
class HybridRetrieverTest {

    private val peer = CorePeerId("peer-1")
    private val now = 1_753_600_000_000L   // 固定时间基准

    // ---- fake ports（对齐 S 的 store/ports 签名）----

    private class FakeMemoryStore(
        private val memories: List<Memory>,
        private val tags: Map<String, Set<String>> = emptyMap(),
    ) : MemoryStore {
        val loggedIds = mutableListOf<String>()
        val touchedIds = mutableListOf<String>()

        override suspend fun getMemories(ids: Collection<MemoryId>): List<Memory> =
            memories.filter { it.id in ids }

        override suspend fun getTags(memoryIds: Collection<MemoryId>): Map<MemoryId, Set<String>> =
            tags.filterKeys { key -> memoryIds.any { it.value == key } }
                .mapKeys { MemoryId(it.key) }

        override suspend fun findHighImportance(peerId: CorePeerId, minImportance: Float, limit: Int): List<Memory> =
            memories.filter { it.peerId == peerId && it.importance >= minImportance }
                .sortedByDescending { it.updatedAt }
                .take(limit)

        override suspend fun logUsage(records: List<UsageRecord>) {
            loggedIds.addAll(records.map { it.memoryId.value })
        }

        override suspend fun touchUsage(memoryIds: Collection<MemoryId>, now: Long) {
            touchedIds.addAll(memoryIds.map { it.value })
        }

        // 其余方法与本测试无关：硬失败以暴露误用
        private fun unused(): Nothing = throw UnsupportedOperationException()
        override suspend fun createMemory(draft: com.goto.memory.model.MemoryDraft, peerId: CorePeerId, sourceSession: com.goto.memory.model.SessionId?, actor: String, now: Long): MemoryId = unused()
        override suspend fun editMemoryContent(id: MemoryId, newContent: String, actor: String, changeKind: String, changeNote: String?, now: Long) = unused()
        override suspend fun updateConfidence(id: MemoryId, confidence: Confidence, actor: String, changeNote: String?, now: Long) = unused()
        override suspend fun appendSources(id: MemoryId, messageIds: List<com.goto.memory.model.MessageId>) = unused()
        override suspend fun supersede(id: MemoryId, supersededBy: MemoryId, actor: String, changeNote: String?, now: Long) = unused()
        override suspend fun softDelete(id: MemoryId, actor: String, changeNote: String?, now: Long) = unused()
        override suspend fun hardDelete(id: MemoryId) = unused()
        override suspend fun markEmbedded(id: MemoryId, embeddedAt: Long) = unused()
        override suspend fun findUnembedded(limit: Int): List<Memory> = unused()
        override suspend fun getMemory(id: MemoryId): Memory? = unused()
        override suspend fun getSources(memoryId: MemoryId): List<com.goto.memory.model.SourceRef> = unused()
        override suspend fun getVersions(memoryId: MemoryId): List<com.goto.memory.model.VersionRecord> = unused()
        override suspend fun listMemories(peerId: CorePeerId, status: MemoryStatus?, kind: MemoryKind?): List<Memory> = unused()
        override suspend fun findByTags(peerId: CorePeerId, tags: Collection<String>, limit: Int): List<Memory> = unused()
        override suspend fun getUsageHistory(memoryId: MemoryId, limit: Int): List<UsageRecord> = unused()
    }

    private class FakeSearchIndex(
        private val ftsHits: List<SearchIndexStore.FtsHit> = emptyList(),
        private val vecHits: List<SearchIndexStore.VecHit> = emptyList(),
        private val vecAvailable: Boolean = false,
        private val failFts: Boolean = false,
    ) : SearchIndexStore {
        override val vectorAvailable: Boolean = vecAvailable
        override suspend fun searchFts(peerId: CorePeerId, query: String, kind: MemoryKind?, limit: Int): List<SearchIndexStore.FtsHit> {
            if (failFts) error("fts broken")
            return ftsHits.take(limit)
        }
        override suspend fun lastFtsQueryWasFallback(): Boolean = false
        override suspend fun knn(peerId: CorePeerId, queryEmbedding: FloatArray, k: Int): List<SearchIndexStore.VecHit> = vecHits.take(k)
        override suspend fun upsertVector(memoryId: MemoryId, peerId: CorePeerId, embedding: FloatArray) = Unit
        override suspend fun deleteVector(memoryId: MemoryId) = Unit
        override suspend fun vectorDim(): Int = -1
        override suspend fun rebuildFts() = Unit
    }

    private class FakeEmbedding : EmbeddingClient {
        override suspend fun embed(texts: List<String>): List<FloatArray> = texts.map { FloatArray(8) { 0.1f } }
    }

    private class FailingEmbedding : EmbeddingClient {
        override suspend fun embed(texts: List<String>): List<FloatArray> = error("endpoint down")
    }

    private class FakeConflicts(private val conflicts: Map<String, List<String>>) : ConflictLookupPort {
        override suspend fun findConflictIds(memoryId: String): List<String> = conflicts[memoryId] ?: emptyList()
    }

    // ---- 构造工具 ----

    private fun memory(
        id: String,
        importance: Float = 0.5f,
        updatedAt: Long = now,
        content: String = "内容 $id",
        confidence: Confidence = Confidence.USER_STATED,
        kind: MemoryKind = MemoryKind.SEMANTIC,
    ): Memory = Memory(
        id = MemoryId(id),
        peerId = peer,
        kind = kind,
        content = content,
        confidence = confidence,
        status = MemoryStatus.ACTIVE,
        importance = importance,
        createdAt = updatedAt,
        updatedAt = updatedAt,
        lastUsedAt = null,
        useCount = 0,
        supersededBy = null,
        sourceSession = null,
        embeddedAt = null,
    )

    // ---- 测试 ----

    @Test
    fun threeChannels_union_dedup_topN() = runTest {
        val mA = memory("A", importance = 0.5f)
        val mB = memory("B", importance = 0.5f)
        val mPool = memory("P", importance = 0.9f)   // 只在保底通道出现
        val store = FakeMemoryStore(listOf(mA, mB, mPool), tags = mapOf("A" to setOf("健康")))
        val retriever = HybridRetriever(
            store = store,
            searchIndex = FakeSearchIndex(
                ftsHits = listOf(
                    SearchIndexStore.FtsHit(MemoryId("A"), rank = 5f / 6f, snippet = ""),
                    SearchIndexStore.FtsHit(MemoryId("B"), rank = 0.5f, snippet = ""),
                ),
                vecHits = listOf(SearchIndexStore.VecHit(MemoryId("A"), distance = 0.1f)),
                vecAvailable = true,
            ),
            embedding = FakeEmbedding(),
            conflictLookup = null,
        )
        val result = retriever.retrieve(
            RetrievalQuery(peerId = peer, queryText = "花生", topN = 3),
            usedIn = "injection",
            sessionId = "s1",
            nowMs = now,
        )
        // A：向量+FTS 双命中；B：仅 FTS；P：仅保底——并集三条全出
        assertEquals(setOf("A", "B", "P"), result.map { it.memory.id.value }.toSet())
        // A 双通道证据合并应排第一（s_sem=0.9 + s_fts≈0.83）
        assertEquals("A", result.first().memory.id.value)
        assertEquals(setOf("健康"), result.first().tags)
        // usage log 每条结果一笔 + touch 同步执行（无 scope）
        assertEquals(setOf("A", "B", "P"), store.loggedIds.toSet())
        assertEquals(setOf("A", "B", "P"), store.touchedIds.toSet())
    }

    @Test
    fun topN_respected() = runTest {
        val memories = (1..20).map { memory("M$it", updatedAt = now - it * 86_400_000L) }
        val retriever = HybridRetriever(
            store = FakeMemoryStore(memories),
            searchIndex = FakeSearchIndex(ftsHits = memories.map { SearchIndexStore.FtsHit(it.id, rank = 0.5f, snippet = "") }),
            embedding = null,
            conflictLookup = null,
        )
        val result = retriever.retrieve(
            RetrievalQuery(peerId = peer, queryText = "关键词", topN = 8),
            usedIn = "injection",
            nowMs = now,
        )
        assertEquals(8, result.size)
    }

    @Test
    fun degradedWeights_whenVectorUnavailable() = runTest {
        // vec 扩展不可用 → vectorAvailable=false → 本次查询 L1 降级评分
        val m = memory("A", importance = 1f)
        val retriever = HybridRetriever(
            store = FakeMemoryStore(listOf(m)),
            searchIndex = FakeSearchIndex(ftsHits = listOf(SearchIndexStore.FtsHit(MemoryId("A"), rank = 0.75f, snippet = "")), vecAvailable = false),
            embedding = FakeEmbedding(),
            conflictLookup = null,
        )
        val result = retriever.retrieve(
            RetrievalQuery(peerId = peer, queryText = "查询", topN = 5),
            usedIn = "tool_query",
            nowMs = now,
        )
        assertEquals(1, result.size)
        val b = result.first().breakdown
        // 无向量证据：s_sem 分量为 0
        assertEquals(0f, b.semantic, 1e-6f)
        assertEquals(0.75f, b.fts, 1e-6f)
        assertEquals(1f, b.time, 1e-4f)
        // 降级总分 = (0.25/0.55)·0.75 + (0.15/0.55)·1 + (0.15/0.55)·1
        val expected = (0.25f / 0.55f) * 0.75f + (0.15f / 0.55f) + (0.15f / 0.55f)
        assertEquals(expected, result.first().score, 1e-4f)
    }

    @Test
    fun embeddingFailure_fallsBackToL1() = runTest {
        val m = memory("A")
        val retriever = HybridRetriever(
            store = FakeMemoryStore(listOf(m)),
            searchIndex = FakeSearchIndex(
                ftsHits = listOf(SearchIndexStore.FtsHit(MemoryId("A"), rank = 0.5f, snippet = "")),
                vecHits = listOf(SearchIndexStore.VecHit(MemoryId("A"), distance = 0.2f)),
                vecAvailable = true,
            ),
            embedding = FailingEmbedding(),
            conflictLookup = null,
        )
        val result = retriever.retrieve(
            RetrievalQuery(peerId = peer, queryText = "查询", topN = 5),
            usedIn = "injection",
            nowMs = now,
        )
        // 嵌入失败 → 本查询 L1：s_sem=0，仅 FTS 证据参与
        assertEquals(listOf("A"), result.map { it.memory.id.value })
        assertEquals(0f, result.first().breakdown.semantic, 1e-6f)
    }

    @Test
    fun conflictPair_adjacent_orderedByUpdatedAt() = runTest {
        // C1 旧，C2 新，互相 mark_conflict；都进候选池但只有 C2 进 top
        val c1 = memory("C1", updatedAt = now - 100L * 86_400_000L, content = "旧观点")
        val c2 = memory("C2", updatedAt = now - 1L * 86_400_000L, content = "新观点")
        val store = FakeMemoryStore(listOf(c1, c2))
        val retriever = HybridRetriever(
            store = store,
            searchIndex = FakeSearchIndex(
                ftsHits = listOf(
                    SearchIndexStore.FtsHit(MemoryId("C2"), rank = 0.8f, snippet = ""),
                    SearchIndexStore.FtsHit(MemoryId("D"), rank = 0.3f, snippet = ""),
                ),
            ),
            embedding = null,
            conflictLookup = FakeConflicts(mapOf("C2" to listOf("C1"), "C1" to listOf("C2"))),
        )
        val result = retriever.retrieve(
            RetrievalQuery(peerId = peer, queryText = "观点", topN = 2),
            usedIn = "injection",
            nowMs = now,
        )
        // C2 在 top（唯一 FTS 命中）；其冲突方 C1 不在候选池也必须成对相邻插入
        val ids = result.map { it.memory.id.value }
        assertTrue("C2" in ids && "C1" in ids)
        // §4：冲突对相邻、按 updated_at 排序（旧 C1 在前，紧邻新 C2）
        assertEquals(ids.indexOf("C2") - 1, ids.indexOf("C1"))
        // usage log 覆盖扩展进来的冲突方
        assertTrue("C1" in store.loggedIds.toSet())
    }

    @Test
    fun blankQuery_returnsEmpty() = runTest {
        val retriever = HybridRetriever(
            store = FakeMemoryStore(emptyList()),
            searchIndex = FakeSearchIndex(),
            embedding = null,
            conflictLookup = null,
        )
        val result = retriever.retrieve(
            RetrievalQuery(peerId = peer, queryText = "   "),
            usedIn = "injection",
            nowMs = now,
        )
        assertTrue(result.isEmpty())
    }

    @Test
    fun ftsFailure_poolChannelStillRecalls() = runTest {
        // FTS 通道挂掉：保底通道仍能召回 importance≥0.8 的核心记忆
        val low = memory("L", importance = 0.5f)
        val high = memory("H", importance = 0.9f)
        val retriever = HybridRetriever(
            store = FakeMemoryStore(listOf(low, high)),
            searchIndex = FakeSearchIndex(failFts = true),
            embedding = null,
            conflictLookup = null,
        )
        val result = retriever.retrieve(
            RetrievalQuery(peerId = peer, queryText = "查询", topN = 5),
            usedIn = "injection",
            nowMs = now,
        )
        assertEquals(listOf("H"), result.map { it.memory.id.value })
    }

    @Test
    fun poolChannel_respectsThresholdAndKindFilter() = runTest {
        val high = memory("H", importance = 0.85f, kind = MemoryKind.EPISODIC)
        val low = memory("L", importance = 0.5f)
        val highOtherKind = memory("K", importance = 0.9f, kind = MemoryKind.USER_MODEL)
        val retriever = HybridRetriever(
            store = FakeMemoryStore(listOf(high, low, highOtherKind)),
            searchIndex = FakeSearchIndex(),
            embedding = null,
            conflictLookup = null,
        )
        val result = retriever.retrieve(
            RetrievalQuery(peerId = peer, queryText = "任意", kind = MemoryKind.EPISODIC, topN = 5),
            usedIn = "injection",
            nowMs = now,
        )
        // kind 过滤 + importance≥0.8：只有 H
        assertEquals(listOf("H"), result.map { it.memory.id.value })
    }
}
