package com.goto.memory.store

import com.goto.memory.model.ChatMessage
import com.goto.memory.model.Confidence
import com.goto.memory.model.CorePeerId
import com.goto.memory.model.MemoryDraft
import com.goto.memory.model.MemoryId
import com.goto.memory.model.MemoryKind
import com.goto.memory.model.MessageId
import com.goto.memory.model.SessionId
import com.goto.memory.model.newUlid
import com.goto.memory.store.ports.MessageStore
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * MemoryStore 内存 JDBC 真实 SQL 测试（契约第 2 条）。
 * 核心覆盖：四表单事务原子性（CHECK 违例全回滚）、FTS 三同步点、中文 trigram 检索、
 * bm25 归一、LIKE 短查询回退、软删后检索过滤（S1/S7/§2.3/§2.6）。
 */
class JdbcMemoryStoreTest {

    private val peer = CorePeerId("wx-user-test")

    private fun fixture(): StoreBundle {
        val handles = DriverFactory().create(DriverFactory.Config(dbPath = "jdbc:sqlite::memory:"))
        val fts = JdbcFtsSupport(handles.connection)
        val bundle = StoreBundle(
            handles = handles,
            messages = JdbcMessageStore(handles.database),
            memories = JdbcMemoryStore(handles.database, handles.connection, fts),
            search = JdbcSearchIndexStore(handles.database, handles.connection, fts),
            meta = JdbcRuntimeMetaStore(handles.database),
        )
        return bundle
    }

    class StoreBundle(
        val handles: DriverFactory.Handles,
        val messages: MessageStore,
        val memories: JdbcMemoryStore,
        val search: JdbcSearchIndexStore,
        val meta: JdbcRuntimeMetaStore,
    )

    private suspend fun StoreBundle.seedPeerAndSession(): SessionId {
        messages.ensurePeer(peer, "测试用户", isSelf = false, now = 100L)
        return messages.createSession(peer, now = 100L)
    }

    private fun draft(
        content: String,
        kind: MemoryKind = MemoryKind.SEMANTIC,
        confidence: Confidence = Confidence.USER_STATED,
        importance: Float = 0.7f,
        tags: List<String> = listOf("健康"),
        sources: List<MessageId> = emptyList(),
    ) = MemoryDraft(
        content = content,
        kind = kind,
        confidence = confidence,
        importance = importance,
        tags = tags,
        sourceMessageIds = sources,
        draftReason = "测试提取",
    )

    /** 落库用消息（先 append 再被记忆引用）。 */
    private fun msg(session: SessionId, ts: Long, content: String = "消息内容") = ChatMessage(
        id = MessageId(newUlid()),
        sessionId = session,
        peerId = peer,
        direction = "inbound",
        msgType = "text",
        content = content,
        ts = ts,
    )

    // ---------- 四表单事务原子性 ----------

    @Test
    fun createMemoryWritesAllFourTablesAtomically() = runTest {
        val b = fixture()
        val session = b.seedPeerAndSession()
        // 来源消息先落库（FK：memory_sources → messages）
        val m1 = msg(session, 800L)
        val m2 = msg(session, 900L)
        b.messages.appendMessage(m1, rawJson = null)
        b.messages.appendMessage(m2, rawJson = null)
        val now = 1000L

        val id = b.memories.createMemory(
            draft = draft("用户对花生严重过敏", tags = listOf("健康", "饮食"), sources = listOf(m1.id, m2.id)),
            peerId = peer,
            sourceSession = session,
            actor = "processor",
            now = now,
        )

        // memories 主表
        val mem = b.memories.getMemory(id)
        assertNotNull(mem)
        assertEquals("用户对花生严重过敏", mem.content)
        assertEquals(MemoryKind.SEMANTIC, mem.kind)
        assertEquals(Confidence.USER_STATED, mem.confidence)
        assertEquals(0.7f, mem.importance)
        assertEquals(session.value, mem.sourceSession?.value)
        assertNull(mem.embeddedAt) // S4：未嵌入

        // memory_tags
        val tags = b.memories.getTags(listOf(id))
        assertEquals(setOf("健康", "饮食"), tags[id])

        // memory_sources
        val sources = b.memories.getSources(id)
        assertEquals(listOf(m1.id, m2.id), sources.map { it.messageId })

        // memory_versions：version_no=1, change_kind=created
        val versions = b.memories.getVersions(id)
        assertEquals(1, versions.size)
        assertEquals(1, versions[0].versionNo)
        assertEquals("created", versions[0].changeKind)
        assertEquals("测试提取", versions[0].changeNote)
        assertEquals("processor", versions[0].actor)
        b.handles.driver.close()
    }

    @Test
    fun checkViolationRollsBackAllFourTables() = runTest {
        val b = fixture()
        val session = b.seedPeerAndSession()
        val srcMsg = msg(session, 800L)
        b.messages.appendMessage(srcMsg, rawJson = null)

        // importance 越界（S7 CHECK）→ createMemory 整体失败
        assertFailsWith<Exception> {
            b.memories.createMemory(
                draft = draft("脏数据", importance = 1.5f, tags = listOf("t"), sources = listOf(srcMsg.id)),
                peerId = peer,
                sourceSession = session,
                actor = "processor",
                now = 1000L,
            )
        }
        // 四表无残留（事务回滚）
        assertEquals(0, b.memories.listMemories(peer).size)
        val ftsCount = b.handles.connection.createStatement().use { st ->
            st.executeQuery("SELECT count(*) FROM memory_fts").use { rs -> rs.next(); rs.getLong(1) }
        }
        assertEquals(0L, ftsCount, "FTS 同步必须在同一事务内回滚")
        val verCount = b.handles.connection.createStatement().use { st ->
            st.executeQuery("SELECT count(*) FROM memory_versions").use { rs -> rs.next(); rs.getLong(1) }
        }
        assertEquals(0L, verCount)
        b.handles.driver.close()
    }

    @Test
    fun kindCheckViolationAlsoRollsBack() = runTest {
        val b = fixture()
        b.seedPeerAndSession()
        // 直接 SQL 注入非法 kind（LLM 脏值场景，S7 白名单）
        val err = runCatching {
            b.handles.connection.createStatement().use { st ->
                st.execute(
                    "INSERT INTO memories(id, peer_id, kind, content, confidence, created_at, updated_at) " +
                        "VALUES('x', '${peer.value}', 'gossip', '脏', 'inferred', 1, 1)"
                )
            }
        }
        assertTrue(err.isFailure, "kind CHECK 白名单必须拒绝非法枚举")
        b.handles.driver.close()
    }

    // ---------- FTS 三同步点 + 中文 trigram ----------

    @Test
    fun ftsInsertSyncPointEnablesChineseTrigramSearch() = runTest {
        val b = fixture()
        val session = b.seedPeerAndSession()
        b.memories.createMemory(draft("用户对花生严重过敏，每次吃都会起疹子"), peer, session, "processor", 1000L)
        b.memories.createMemory(draft("用户正在准备六月的马拉松", kind = MemoryKind.EPISODIC), peer, session, "processor", 1100L)
        b.memories.createMemory(draft("用户习惯深夜工作", confidence = Confidence.INFERRED), peer, session, "processor", 1200L)

        // 3+ 字符中文子串命中（trigram 短语 = 精确子串匹配；冒烟测试证实）
        val hits = b.search.searchFts(peer, "严重过敏", limit = 10)
        assertEquals(1, hits.size)
        assertEquals("用户对花生严重过敏，每次吃都会起疹子", contentOf(b, hits[0].memoryId))
        assertTrue(hits[0].rank in 0.0..1.0 && hits[0].rank > 0f, "bm25 归一必须在 (0,1]")
        assertTrue(hits[0].snippet.isNotBlank())

        // 非连续子串（「花生过敏」不是内容的连续子串）→ trigram 短语不命中（语义正确）
        assertEquals(0, b.search.searchFts(peer, "花生过敏").size)

        // 2 字符查询 → LIKE 回退（instr 子串匹配，§2.3 短查询回退）
        val fallback = b.search.searchFts(peer, "疹子")
        assertTrue(b.search.lastFtsQueryWasFallback())
        assertEquals(1, fallback.size)
        b.handles.driver.close()
    }

    @Test
    fun ftsEditSyncPointRemovesOldTermsAddsNew() = runTest {
        val b = fixture()
        val session = b.seedPeerAndSession()
        val id = b.memories.createMemory(draft("用户在学吉他"), peer, session, "processor", 1000L)

        // 编辑：旧词不再命中，新词命中（同步点 ③ delete+insert）
        b.memories.editMemoryContent(id, "用户改学钢琴了", actor = "user", changeKind = "updated", changeNote = "手动编辑", now = 2000L)

        assertEquals(0, b.search.searchFts(peer, "吉他").size)
        assertEquals(1, b.search.searchFts(peer, "钢琴").size)

        // 版本链追加（v1 保留旧内容、v2 记新内容——只追加不覆盖）
        val versions = b.memories.getVersions(id)
        assertEquals(2, versions.size)
        assertEquals("created", versions[0].changeKind)
        assertEquals("用户在学吉他", versions[0].content)
        assertEquals("updated", versions[1].changeKind)
        assertEquals("用户改学钢琴了", versions[1].content)

        // updated_at 刷新（§4 s_time 基准）
        assertEquals(2000L, b.memories.getMemory(id)?.updatedAt)
        b.handles.driver.close()
    }

    @Test
    fun ftsHardDeleteSyncPointRemovesEntry() = runTest {
        val b = fixture()
        val session = b.seedPeerAndSession()
        val id = b.memories.createMemory(draft("用户养了一只橘猫"), peer, session, "processor", 1000L)
        assertEquals(1, b.search.searchFts(peer, "橘猫").size)

        b.memories.hardDelete(id)
        // 向量清理走 search port（vec 不可用静默）
        b.search.deleteVector(id)

        assertEquals(0, b.search.searchFts(peer, "橘猫").size)
        assertEquals(null, b.memories.getMemory(id))
        // 子表级联清除
        val tagCount = b.handles.connection.createStatement().use { st ->
            st.executeQuery("SELECT count(*) FROM memory_tags").use { rs -> rs.next(); rs.getLong(1) }
        }
        assertEquals(0L, tagCount)
        b.handles.driver.close()
    }

    // ---------- 软删/软状态：FTS 保留 + 检索过滤 ----------

    @Test
    fun softDeleteKeepsFtsEntryButSearchFiltersItOut() = runTest {
        val b = fixture()
        val session = b.seedPeerAndSession()
        val id = b.memories.createMemory(draft("用户喜欢喝咖啡"), peer, session, "processor", 1000L)

        b.memories.softDelete(id, actor = "user", changeNote = "误提取", now = 2000L)

        // 软删不删 FTS 词条（§2.3：status 变化不同步 FTS）——FTS 行数不变
        val ftsCount = b.handles.connection.createStatement().use { st ->
            st.executeQuery("SELECT count(*) FROM memory_fts").use { rs -> rs.next(); rs.getLong(1) }
        }
        assertEquals(1L, ftsCount)

        // 但检索过滤掉（status='active' JOIN 条件）
        assertEquals(0, b.search.searchFts(peer, "咖啡").size)
        // LIKE 回退通道同样过滤
        val fb = b.search.searchFts(peer, "咖")
        assertEquals(0, fb.size)

        // 版本记录 retracted
        val versions = b.memories.getVersions(id)
        assertEquals(2, versions.size)
        assertEquals("retracted", versions[1].changeKind)
        assertEquals("deleted", b.memories.getMemory(id)?.status?.name?.lowercase())
        b.handles.driver.close()
    }

    @Test
    fun supersedeKeepsOldFtsButFilteredAndUpdatesPointer() = runTest {
        val b = fixture()
        val session = b.seedPeerAndSession()
        val oldId = b.memories.createMemory(draft("用户认为 Kotlin 学习成本高"), peer, session, "processor", 1000L)
        val newId = b.memories.createMemory(draft("用户认为 Kotlin 适合长期项目"), peer, session, "processor", 2000L)

        b.memories.supersede(oldId, supersededBy = newId, actor = "processor", changeNote = "观点更新", now = 3000L)

        val old = b.memories.getMemory(oldId)
        assertEquals("SUPERSEDED", old?.status?.name)
        assertEquals(newId.value, old?.supersededBy?.value)
        // FTS 词条保留但检索过滤（两条都会命中「Kotlin」，旧的那条必须消失）
        val hits = b.search.searchFts(peer, "Kotlin")
        assertEquals(1, hits.size)
        assertEquals(newId.value, hits[0].memoryId.value)
        b.handles.driver.close()
    }

    // ---------- bm25 归一 ----------

    @Test
    fun bm25NormalizedIntoUnitInterval() = runTest {
        val b = fixture()
        val session = b.seedPeerAndSession()
        // 多条含「工作」的记忆 → bm25 负值不同
        repeat(5) { i ->
            b.memories.createMemory(draft("用户工作日习惯第${i}种安排，工作节奏稳定"), peer, session, "processor", 1000L + i)
        }
        val hits = b.search.searchFts(peer, "工作", limit = 10)
        assertEquals(5, hits.size)
        // 全部落在 (0,1] 且单调一致（bm25 更负 → 归一更大）
        hits.forEach { assertTrue(it.rank > 0f && it.rank <= 1.0f, "rank=${it.rank}") }
        assertEquals(hits.map { it.rank }.sortedDescending(), hits.map { it.rank }, "按 rank 降序返回")
        b.handles.driver.close()
    }

    @Test
    fun normalizeBm25Formula() = runTest {
        val b = fixture()
        val search = b.search
        // |x|/(|x|+1)：0→0（无意义但定义一致）、小值→小、大值→趋近 1
        assertEquals(0f, search.normalizeBm25(0.0))
        assertTrue(search.normalizeBm25(-0.5) < search.normalizeBm25(-2.0))
        assertTrue(search.normalizeBm25(-100.0) > 0.99f)
        assertTrue(search.normalizeBm25(3.0) > 0f)
        // 映射对称：正负同幅同值（取绝对值）
        assertEquals(search.normalizeBm25(-1.0), search.normalizeBm25(1.0))
    }

    // ---------- consolidation 通道 ----------

    @Test
    fun findByTagsAndHighImportanceChannels() = runTest {
        val b = fixture()
        val session = b.seedPeerAndSession()
        b.memories.createMemory(draft("用户对花生过敏", tags = listOf("健康", "饮食"), importance = 0.95f), peer, session, "processor", 1000L)
        b.memories.createMemory(draft("用户在学吉他", tags = listOf("音乐"), importance = 0.4f), peer, session, "processor", 1100L)
        b.memories.createMemory(draft("用户习惯深夜工作", tags = listOf("健康", "作息"), importance = 0.85f, confidence = Confidence.SYNTHESIZED), peer, session, "processor", 1200L)

        // tag 通道（§3.4）：精确重叠
        val byTag = b.memories.findByTags(peer, listOf("健康"), limit = 10)
        assertEquals(2, byTag.size)

        // 保底通道（§4）：importance ≥ 0.8
        val high = b.memories.findHighImportance(peer, minImportance = 0.8f, limit = 10)
        assertEquals(2, high.size)
        assertTrue(high.all { it.importance >= 0.8f })

        // 软删后通道同样过滤
        val toDelete = byTag.first { it.content == "用户在学吉他" || it.content == "用户对花生过敏" }
        // 删「音乐」那条验证（它不在结果里，改删健康中的第一条）
        val first = byTag.first()
        b.memories.softDelete(first.id, actor = "user", changeNote = null, now = 5000L)
        assertEquals(1, b.memories.findByTags(peer, listOf("健康"), limit = 10).size)
        assertEquals(1, b.memories.findHighImportance(peer, 0.8f, 10).size)
        b.handles.driver.close()
    }

    @Test
    fun unembeddedQueueAndMarkEmbedded() = runTest {
        val b = fixture()
        val session = b.seedPeerAndSession()
        val id1 = b.memories.createMemory(draft("记忆一"), peer, session, "processor", 1000L)
        b.memories.createMemory(draft("记忆二"), peer, session, "processor", 1100L)

        val queue = b.memories.findUnembedded(limit = 10)
        assertEquals(2, queue.size)
        assertEquals(1000L, queue[0].createdAt) // created_at 升序

        b.memories.markEmbedded(id1, embeddedAt = 5000L)
        val rest = b.memories.findUnembedded(limit = 10)
        assertEquals(1, rest.size)
        assertEquals(1100L, rest[0].createdAt)
        assertEquals(5000L, b.memories.getMemory(id1)?.embeddedAt)
        b.handles.driver.close()
    }

    @Test
    fun usageLogAndTouch() = runTest {
        val b = fixture()
        val session = b.seedPeerAndSession()
        val id = b.memories.createMemory(draft("用户喜欢周末爬山"), peer, session, "processor", 1000L)

        b.memories.logUsage(
            listOf(
                com.goto.memory.model.UsageRecord(id, "injection", session, 0.87f, 2000L),
                com.goto.memory.model.UsageRecord(id, "tool_query", null, 0.5f, 3000L),
            )
        )
        val history = b.memories.getUsageHistory(id, limit = 10)
        assertEquals(2, history.size)
        assertEquals(3000L, history[0].ts) // ts 降序
        assertEquals("tool_query", history[0].usedIn)

        b.memories.touchUsage(listOf(id), now = 4000L)
        val mem = b.memories.getMemory(id)!!
        assertEquals(4000L, mem.lastUsedAt)
        assertEquals(1, mem.useCount)
        b.handles.driver.close()
    }

    @Test
    fun updateConfidenceAndAppendSources() = runTest {
        val b = fixture()
        val session = b.seedPeerAndSession()
        val m1 = msg(session, 800L)
        b.messages.appendMessage(m1, rawJson = null)
        val id = b.memories.createMemory(
            draft("用户连续三天追问股票行情", confidence = Confidence.INFERRED, tags = listOf("投资")),
            peer, session, "processor", 1000L,
        )

        // §3.4 重复记忆升级 confidence
        b.memories.updateConfidence(id, Confidence.USER_STATED, actor = "processor", changeNote = "升级", now = 2000L)
        val mem = b.memories.getMemory(id)!!
        assertEquals(Confidence.USER_STATED, mem.confidence)

        // 来源并入（幂等 IGNORE：重复 append 同一条只保留一份）
        b.memories.appendSources(id, listOf(m1.id, m1.id))
        assertEquals(listOf(m1.id), b.memories.getSources(id).map { it.messageId })

        // 版本链：created + updated
        assertEquals(2, b.memories.getVersions(id).size)
        b.handles.driver.close()
    }

    // ---------- RuntimeMetaPort ----------

    @Test
    fun runtimeMetaRoundTrip() = runTest {
        val b = fixture()
        // DriverFactory 已写入初始元数据
        assertEquals("768", b.meta.get("embedding_dim"))
        assertEquals(false, b.meta.getBool("vec_available")) // 默认无扩展路径 → 降级
        assertNull(b.meta.get("fts_rebuild_at"))

        b.meta.put("vec_available", "true")
        assertTrue(b.meta.getBool("vec_available"))
        b.meta.putLong("fts_rebuild_at", 12345L)
        assertEquals(12345L, b.meta.getLong("fts_rebuild_at"))
        b.meta.put("embedding_dim", "1024")
        assertEquals(1024, b.meta.getLong("embedding_dim"))
        b.handles.driver.close()
    }

    @Test
    fun ftsRebuildRestoresConsistency() = runTest {
        val b = fixture()
        val session = b.seedPeerAndSession()
        b.memories.createMemory(draft("用户每周去三次健身房"), peer, session, "processor", 1000L)

        // 人为制造漂移：直接删 FTS 词条（模拟外部破坏）
        b.handles.connection.createStatement().use { st ->
            st.execute("INSERT INTO memory_fts(memory_fts, rowid, content) SELECT 'delete', rowid, content FROM memories")
        }
        assertEquals(0, b.search.searchFts(peer, "健身房").size)

        // rebuild 从 memories 回读（§2.3 一致性修复）
        b.search.rebuildFts()
        b.meta.putLong("fts_rebuild_at", 9999L)
        assertEquals(9999L, b.meta.getLong("fts_rebuild_at"))
        assertEquals(1, b.search.searchFts(peer, "健身房").size)
        b.handles.driver.close()
    }

    @Test
    fun vecUnavailableReportedNotThrown() = runTest {
        val b = fixture() // 未给 vecExtensionPath → L2 降级
        assertFalse(b.search.vectorAvailable)
        // knn 恒空
        assertTrue(b.search.knn(peer, FloatArray(768) { 0.1f }, k = 8).isEmpty())
        // upsert 静默忽略
        b.search.upsertVector(MemoryId(newUlid()), peer, FloatArray(768) { 0.2f })
        assertEquals(-1, b.search.vectorDim().let { if (it == 768) -1 else it }) // dim 可读则为 768
        b.handles.driver.close()
    }

    @Test
    fun peerIsolationInFtsAndQueries() = runTest {
        val b = fixture()
        val otherPeer = CorePeerId("wx-user-other")
        b.messages.ensurePeer(peer, "测试用户", isSelf = false, now = 100L)
        b.messages.ensurePeer(otherPeer, "其他人", isSelf = false, now = 100L)
        val sessionA = b.messages.createSession(peer, now = 100L)
        val sessionB = b.messages.createSession(otherPeer, now = 100L)

        b.memories.createMemory(draft("用户最爱吃火锅"), peer, sessionA, "processor", 1000L)
        b.memories.createMemory(draft("用户最爱吃火锅"), otherPeer, sessionB, "processor", 1000L)

        val hitsA = b.search.searchFts(peer, "火锅")
        assertEquals(1, hitsA.size)
        val hitsB = b.search.searchFts(otherPeer, "火锅")
        assertEquals(1, hitsB.size)
        // Q1 peer 隔离：同内容两条记忆互不串扰
        assertEquals(1, b.memories.listMemories(peer).size)
        assertEquals(1, b.memories.listMemories(otherPeer).size)
        b.handles.driver.close()
    }

    private fun contentOf(b: StoreBundle, id: MemoryId): String = runBlocking {
        b.memories.getMemory(id)?.content ?: ""
    }
}
