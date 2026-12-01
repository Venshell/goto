package com.goto.memory.maintenance

import com.goto.memory.MemoryEngine
import com.goto.memory.context.ContextBuilder
import com.goto.memory.model.ChatMessage
import com.goto.memory.model.Confidence
import com.goto.memory.model.CorePeerId
import com.goto.memory.model.MemoryDraft
import com.goto.memory.model.MemoryKind
import com.goto.memory.model.MemoryStatus
import com.goto.memory.model.MessageId
import com.goto.memory.model.SessionId
import com.goto.memory.model.newUlid
import com.goto.memory.llm.ChatRequest
import com.goto.memory.llm.ChatResponse
import com.goto.memory.llm.EmbeddingClient
import com.goto.memory.processor.ConsolidationStage
import com.goto.memory.processor.ExtractionStage
import com.goto.memory.processor.PromptRunner
import com.goto.memory.retriever.HybridRetriever
import com.goto.memory.store.DriverFactory
import com.goto.memory.store.FtsSupport
import com.goto.memory.store.JdbcFtsSupport
import com.goto.memory.store.JdbcMemoryStore
import com.goto.memory.store.JdbcMessageStore
import com.goto.memory.store.JdbcRuntimeMetaStore
import com.goto.memory.store.JdbcSearchIndexStore
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * M3-C 维护作业测试：归档候选边界、归档版本链、检索过滤、unembedded 回填计数、FTS 节流。
 * 真实 SQLite 内存库（与 JdbcMemoryStoreTest 同 fixture 风格）。
 */
class MaintenanceJobTest {

    private val peer = CorePeerId("wx-user-maint")
    private val day = 24 * 60 * 60 * 1000L

    /** 计数 fake embedding（回填计数验证用）。 */
    private class CountingEmbedding : EmbeddingClient {
        var calls = 0
        override suspend fun embed(texts: List<String>): List<FloatArray> {
            calls += texts.size
            return texts.map { FloatArray(768) { 0.1f } }
        }
    }

    /** 可编程 fake LLM（提取管线占位，维护测试不触发提取）。 */
    private class FakeLlm : com.goto.memory.llm.LlmClient {
        override suspend fun chat(req: ChatRequest) =
            ChatResponse(content = "[]", toolCalls = emptyList(), finishReason = "stop", usageTokens = null)
        override fun stream(req: ChatRequest) = kotlinx.coroutines.flow.emptyFlow<com.goto.memory.llm.ChatDelta>()
    }

    private class Bundle(
        val handles: DriverFactory.Handles,
        val engine: MemoryEngine,
        val memories: JdbcMemoryStore,
        val messages: JdbcMessageStore,
        val search: JdbcSearchIndexStore,
        val embedding: CountingEmbedding,
    )

    private fun fixture(withEmbedding: Boolean = false): Bundle {
        val handles = DriverFactory().create(DriverFactory.Config(dbPath = "jdbc:sqlite::memory:"))
        val fts = JdbcFtsSupport(handles.connection)
        val memories = JdbcMemoryStore(handles.database, handles.connection, fts)
        val messages = JdbcMessageStore(handles.database)
        val runtimeMeta = JdbcRuntimeMetaStore(handles.database)
        val search = JdbcSearchIndexStore(handles.database, handles.connection, fts)
        val embedding = CountingEmbedding()
        val engine = MemoryEngine(
            memoryStore = memories,
            messageStore = messages,
            searchIndex = search,
            runtimeMeta = runtimeMeta,
            extraction = ExtractionStage(PromptRunner(FakeLlm(), model = "fake-model")),
            consolidation = ConsolidationStage(memories, search),
            retriever = HybridRetriever(memories, search, embedding = null, conflictLookup = null),
            contextBuilder = ContextBuilder(),
            embeddingClient = if (withEmbedding) embedding else null,
            conflictLookup = null,
        )
        return Bundle(handles, engine, memories, messages, search, embedding)
    }

    private suspend fun Bundle.seed(): SessionId {
        messages.ensurePeer(peer, "维护测试用户", isSelf = false, now = 100L)
        return messages.createSession(peer, now = 100L)
    }

    private fun draft(
        content: String,
        importance: Float,
        confidence: Confidence = Confidence.USER_STATED,
    ) = MemoryDraft(
        content = content,
        kind = MemoryKind.SEMANTIC,
        confidence = confidence,
        importance = importance,
        tags = emptyList(),
        sourceMessageIds = emptyList(),
        draftReason = "维护测试",
    )

    // ---------- 归档候选边界 ----------

    @Test
    fun archiveCandidateBoundaryConditions() = runTest {
        val b = fixture()
        val session = b.seed()
        val now = 1_000_000_000_000L
        // 四条边界记忆：超过 idle / 刚好压线 idle / 低于阈值 / 高于阈值（默认阈值 0.5）
        val beyondIdle = b.memories.createMemory(draft("边界-闲置181天", importance = 0.2f), peer, session, "processor", now - 181 * day)
        val justIdle = b.memories.createMemory(draft("边界-刚好闲置180天", importance = 0.2f), peer, session, "processor", now - 180 * day)
        val lowImportance = b.memories.createMemory(draft("边界-闲置且低重要度", importance = 0.1f), peer, session, "processor", now - 400 * day)
        val highImportance = b.memories.createMemory(draft("边界-闲置但高重要度", importance = 0.9f), peer, session, "processor", now - 400 * day)

        val cutoff = now - 180 * day
        val candidates = b.memories.findArchiveCandidates(cutoffMs = cutoff, maxImportance = 0.5f, limit = 100)
        val ids = candidates.map { it.id.value }.toSet()

        assertTrue(beyondIdle.value in ids, "闲置 >180 天应入选")
        assertTrue(justIdle.value !in ids, "最后活跃恰好等于 cutoff（180 天整）不入选——口径为严格大于 archiveDays")
        assertTrue(lowImportance.value in ids, "低于 importance 上限应入选")
        assertTrue(highImportance.value !in ids, "importance 高于上限不得入选（核心记忆保护）")
        assertTrue(candidates.all { it.status == MemoryStatus.ACTIVE }, "候选只来自 active")
        b.handles.driver.close()
    }

    @Test
    fun lastUsedAtFallbackAndExactBoundary() = runTest {
        val b = fixture()
        val session = b.seed()
        val now = 1_000_000_000_000L
        // last_used_at 优先于 updated_at：记忆较新但最近一次使用在 200 天前 → 应入选
        val oldUse = b.memories.createMemory(draft("很久没用但内容较新", importance = 0.2f), peer, session, "processor", now - 5 * day)
        b.memories.touchUsage(listOf(oldUse), now = now - 200 * day)

        // last_used_at 恰好等于 cutoff → 边界不入选（< cutoff 才算超期）
        val exact = b.memories.createMemory(draft("最近使用恰好压线", importance = 0.2f), peer, session, "processor", now - 5 * day)
        b.memories.touchUsage(listOf(exact), now = now - 180 * day)

        val candidates = b.memories.findArchiveCandidates(cutoffMs = now - 180 * day, maxImportance = 0.5f, limit = 100)
        val ids = candidates.map { it.id.value }.toSet()
        assertTrue(oldUse.value in ids, "last_used_at 距今 >180d 应入选（即使 updated_at 很新）")
        assertTrue(exact.value !in ids, "last_used_at 恰好等于 cutoff 不入选")
        b.handles.driver.close()
    }

    @Test
    fun limitAndOrderingOldestFirst() = runTest {
        val b = fixture()
        val session = b.seed()
        val base = 1_000_000_000_000L
        // 三条都满足条件，created_at 不同
        val a = b.memories.createMemory(draft("最早创建", importance = 0.1f), peer, session, "processor", base - 300 * day)
        val c = b.memories.createMemory(draft("最晚创建", importance = 0.1f), peer, session, "processor", base - 200 * day)
        val bb = b.memories.createMemory(draft("中间创建", importance = 0.1f), peer, session, "processor", base - 250 * day)

        val candidates = b.memories.findArchiveCandidates(cutoffMs = base - 180 * day, maxImportance = 0.5f, limit = 2)
        assertEquals(2, candidates.size, "limit 截断生效")
        assertEquals(listOf(a.value, bb.value), candidates.map { it.id.value }, "updated_at 升序（最久未用优先）")
        b.handles.driver.close()
    }

    // ---------- 归档动作：状态 + 版本链 ----------

    @Test
    fun archiveMemorySetsStatusAndAppendsMaintenanceVersion() = runTest {
        val b = fixture()
        val session = b.seed()
        val now = 1_000_000_000_000L
        val id = b.memories.createMemory(draft("将被自动归档的记忆", importance = 0.3f), peer, session, "processor", now - 200 * day)

        b.memories.archiveMemory(id, changeNote = "auto-archive: idle>180d", now = now)

        val mem = b.memories.getMemory(id)!!
        assertEquals(MemoryStatus.ARCHIVED, mem.status, "归档后 status=archived")
        assertEquals(now, mem.updatedAt, "updated_at 刷新为归档时间")

        // 版本链追加：v1 created + v2 maintenance（只追加不覆盖）
        val versions = b.memories.getVersions(id)
        assertEquals(2, versions.size)
        assertEquals("created", versions[0].changeKind)
        assertEquals("maintenance", versions[1].changeKind, "change_kind=maintenance（S8 白名单）")
        assertEquals("maintenance", versions[1].actor, "actor=maintenance")
        assertEquals("将被自动归档的记忆", versions[1].content, "归档不改内容")
        b.handles.driver.close()
    }

    @Test
    fun archivedMemoryExcludedFromCandidatesAndActiveFilters() = runTest {
        val b = fixture()
        val session = b.seed()
        val now = 1_000_000_000_000L
        val id = b.memories.createMemory(draft("归档后不再重复入选", importance = 0.1f), peer, session, "processor", now - 200 * day)
        b.memories.archiveMemory(id, changeNote = null, now = now)

        // 候选查询不再返回（status != active）
        val candidates = b.memories.findArchiveCandidates(cutoffMs = now - 180 * day, maxImportance = 0.5f, limit = 100)
        assertTrue(candidates.none { it.id == id }, "archived 记忆不得再次进入归档候选")

        // 管理端 active 过滤不再返回
        val activeList = b.memories.listMemories(peer, status = MemoryStatus.ACTIVE, kind = null)
        assertTrue(activeList.none { it.id == id })
        // 无过滤列表仍包含（archived 不是删除，管理端可见）
        assertTrue(b.memories.listMemories(peer).any { it.id == id })
        b.handles.driver.close()
    }

    @Test
    fun archiveFtsEntryKeptButFilteredFromSearch() = runTest {
        val b = fixture()
        val session = b.seed()
        val now = 1_000_000_000_000L
        val id = b.memories.createMemory(draft("用户喜欢收藏黑胶唱片", importance = 0.1f), peer, session, "processor", now - 200 * day)
        assertEquals(1, b.search.searchFts(peer, "黑胶唱片").size, "归档前可检索")

        b.memories.archiveMemory(id, changeNote = null, now = now)

        // FTS 词条保留（§2.3 status 变化不同步 FTS），检索侧过滤
        val ftsCount = b.handles.connection.createStatement().use { st ->
            st.executeQuery("SELECT count(*) FROM memory_fts").use { rs -> rs.next(); rs.getLong(1) }
        }
        assertEquals(1L, ftsCount, "归档不删 FTS 词条")
        assertEquals(0, b.search.searchFts(peer, "黑胶唱片").size, "archived 不出现在全文检索")
        assertEquals(0, b.search.searchFts(peer, "黑胶").size, "LIKE 回退通道同样过滤")
        b.handles.driver.close()
    }

    // ---------- runFullMaintenance 端到端 ----------

    @Test
    fun runFullMaintenanceArchivesCandidatesAndSkipsBackfillWithoutEmbedding() = runTest {
        val b = fixture(withEmbedding = false)
        val session = b.seed()
        val now = 1_000_000_000_000L
        val toArchive = b.memories.createMemory(draft("闲置低价值记忆A", importance = 0.1f), peer, session, "processor", now - 300 * day)
        val keep = b.memories.createMemory(draft("高价值记忆B", importance = 0.8f), peer, session, "processor", now - 300 * day)
        val fresh = b.memories.createMemory(draft("新鲜记忆C", importance = 0.1f), peer, session, "processor", now - 3 * day)

        val job = MaintenanceJob(engine = b.engine, searchIndex = b.search, config = MaintenanceConfig())
        val report = job.runFullMaintenance(nowMs = now)

        assertEquals(1, report.archived, "只归档闲置低重要度那条")
        assertEquals(MemoryStatus.ARCHIVED, b.memories.getMemory(toArchive)?.status)
        assertEquals(MemoryStatus.ACTIVE, b.memories.getMemory(keep)?.status, "高重要度保留")
        assertEquals(MemoryStatus.ACTIVE, b.memories.getMemory(fresh)?.status, "未满 idle 保留")
        // 无 embedding 配置：backfill no-op，实际回填数 = 0
        assertEquals(0, report.backfilled)
        assertTrue(report.ftsChecked, "首轮（round#1）即执行 FTS 自检")
        b.handles.driver.close()
    }

    @Test
    fun runFullMaintenanceBackfillsUnembeddedWithFakeEmbedding() = runTest {
        val b = fixture(withEmbedding = true)
        val session = b.seed()
        val now = 1_000_000_000_000L
        val m1 = b.memories.createMemory(draft("待回填记忆一", importance = 0.1f), peer, session, "processor", now - 300 * day)
        val m2 = b.memories.createMemory(draft("待回填记忆二", importance = 0.1f), peer, session, "processor", now - 3 * day)

        val job = MaintenanceJob(engine = b.engine, searchIndex = b.search, config = MaintenanceConfig())
        val report = job.runFullMaintenance(nowMs = now)

        assertEquals(2, report.backfilled, "回填处理量 = 回填前 pending 数")
        assertEquals(2, b.embedding.calls, "fake embedding 被调用（两条各一次 embed）")
        assertNotNull2(b.memories.getMemory(m1)?.embeddedAt, "回填后 embedded_at 落库")
        assertNotNull2(b.memories.getMemory(m2)?.embeddedAt, "回填后 embedded_at 落库")
        // 两条都满足归档条件吗？m1 是（闲置低价值），m2 否（新鲜）
        assertEquals(1, report.archived)
        assertEquals(MemoryStatus.ARCHIVED, b.memories.getMemory(m1)?.status)
        assertEquals(MemoryStatus.ACTIVE, b.memories.getMemory(m2)?.status)
        b.handles.driver.close()
    }

    @Test
    fun ftsRebuildThrottledAcrossRounds() = runTest {
        val b = fixture()
        val session = b.seed()
        val job = MaintenanceJob(engine = b.engine, searchIndex = b.search, config = MaintenanceConfig(), ftsIntervalRounds = 3)

        assertTrue(job.runFullMaintenance(nowMs = 1000L).ftsChecked, "round#1 执行")
        assertTrue(!job.runFullMaintenance(nowMs = 2000L).ftsChecked, "round#2 跳过")
        assertTrue(!job.runFullMaintenance(nowMs = 3000L).ftsChecked, "round#3 跳过")
        assertTrue(job.runFullMaintenance(nowMs = 4000L).ftsChecked, "round#4（%3==1）再执行")
        b.handles.driver.close()
    }

    @Test
    fun archivedNotDeletedIsRecoverableInVersionChain() = runTest {
        val b = fixture()
        val session = b.seed()
        val now = 1_000_000_000_000L
        val id = b.memories.createMemory(draft("遗忘≠删除", importance = 0.2f), peer, session, "processor", now - 200 * day)
        b.memories.archiveMemory(id, changeNote = "auto-archive", now = now)

        // 遗忘不删除：getMemory 仍可读、版本链完整（provenance 可追溯 §6.5）
        val mem = b.memories.getMemory(id)!!
        assertEquals("遗忘≠删除", mem.content)
        assertEquals(now - 200 * day, mem.createdAt)
        assertEquals(2, b.memories.getVersions(id).size)
        b.handles.driver.close()
    }

    private fun assertNotNull2(actual: Long?, message: String) {
        assertTrue(actual != null, message)
    }
}
