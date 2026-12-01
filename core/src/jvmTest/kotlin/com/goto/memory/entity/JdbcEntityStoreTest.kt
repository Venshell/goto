package com.goto.memory.entity

import com.goto.memory.model.ChatMessage
import com.goto.memory.model.Confidence
import com.goto.memory.model.CorePeerId
import com.goto.memory.model.EntityId
import com.goto.memory.model.MemoryDraft
import com.goto.memory.model.MemoryId
import com.goto.memory.model.MemoryKind
import com.goto.memory.model.MessageId
import com.goto.memory.model.SessionId
import com.goto.memory.model.newUlid
import com.goto.memory.store.DriverFactory
import com.goto.memory.store.FtsSupport
import com.goto.memory.store.JdbcFtsSupport
import com.goto.memory.store.JdbcMemoryStore
import com.goto.memory.store.JdbcMessageStore
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * EntityStore 内存 JDBC 真实 SQL 测试（M2-CONTRACT 实现者 B）。
 * 覆盖：getOrCreate 幂等 / 别名匹配复用 / edge upsert 幂等 / 邻接双向查询 / 记忆-实体关联查询。
 * memory_entities/entity_edges 有 FK → memories，测试种真实 peers/memories 行。
 */
class JdbcEntityStoreTest {

    private val peer = CorePeerId("wx-user-test")

    /** 内存库 fixture：含 message/memory store（FK 种子用）+ entity store。 */
    private class Bundle(val handles: DriverFactory.Handles, val peer: CorePeerId) {
        val messages = JdbcMessageStore(handles.database)
        val memories = JdbcMemoryStore(handles.database, handles.connection, JdbcFtsSupport(handles.connection))
        val entities = JdbcEntityStore(handles.database)
        var session: SessionId? = null

        suspend fun seedPeer() {
            if (session == null) {
                messages.ensurePeer(peer, "测试用户", isSelf = false, now = 100L)
                session = messages.createSession(peer, now = 100L)
            }
        }

        /** 种一条真实记忆（FK 目标），返回其 id。 */
        suspend fun seedMemory(content: String = "测试记忆", now: Long = 1000L): MemoryId {
            seedPeer()
            return memories.createMemory(
                draft = MemoryDraft(
                    content = content,
                    kind = MemoryKind.SEMANTIC,
                    confidence = Confidence.USER_STATED,
                    importance = 0.5f,
                    tags = emptyList(),
                    sourceMessageIds = emptyList(),
                    draftReason = "实体测试",
                ),
                peerId = peer,
                sourceSession = session,
                actor = "test",
                now = now,
            )
        }
    }

    private fun bundle() = Bundle(DriverFactory().create(DriverFactory.Config(dbPath = "jdbc:sqlite::memory:")), peer)

    // ---------- getOrCreate 幂等 ----------

    @Test
    fun getOrCreateIsIdempotentOnName() = runTest {
        val b = bundle()
        val first = b.entities.getOrCreate(peer, "张三", "person", aliases = emptyList(), now = 100L)
        assertTrue(first.created)
        val second = b.entities.getOrCreate(peer, "张三", "person", aliases = emptyList(), now = 200L)
        assertTrue(!second.created)
        assertEquals(first.entityId, second.entityId)
    }

    @Test
    fun getOrCreateIsCaseInsensitiveOnName() = runTest {
        val b = bundle()
        val first = b.entities.getOrCreate(peer, "goto", "project", aliases = emptyList(), now = 100L)
        val second = b.entities.getOrCreate(peer, "GOTO", "project", aliases = emptyList(), now = 200L)
        assertEquals(first.entityId, second.entityId)
        assertTrue(!second.created)
    }

    @Test
    fun getOrCreateReusesByAlias() = runTest {
        val b = bundle()
        // 先建 "张三"，别名含 "老张"
        val zhang = b.entities.getOrCreate(peer, "张三", "person", aliases = listOf("老张"), now = 100L)
        assertTrue(zhang.created)
        // 用别名查询 → 命中复用，不新建
        val byAlias = b.entities.getOrCreate(peer, "老张", "person", aliases = emptyList(), now = 200L)
        assertTrue(!byAlias.created)
        assertEquals(zhang.entityId, byAlias.entityId)
    }

    @Test
    fun getOrCreateReusesWhenNameMatchesExistingAlias() = runTest {
        val b = bundle()
        // 先建 "张三"，别名含 "老张"；再以 "老张" 作为 name（不带别名）→ 仍应命中复用
        val zhang = b.entities.getOrCreate(peer, "张三", "person", aliases = listOf("老张"), now = 100L)
        val byName = b.entities.getOrCreate(peer, "老张", "person", aliases = emptyList(), now = 200L)
        assertEquals(zhang.entityId, byName.entityId)
        assertTrue(!byName.created)
    }

    @Test
    fun getOrCreateMergesAliasesOnReuse() = runTest {
        val b = bundle()
        val a = b.entities.getOrCreate(peer, "张三", "person", aliases = listOf("老张"), now = 100L)
        val c = b.entities.getOrCreate(peer, "张三", "person", aliases = listOf("小张", "老张"), now = 200L)
        assertEquals(a.entityId, c.entityId)
        val node = assertNotNull(b.entities.getEntity(a.entityId))
        // 既有别名保留 + 新别名并入 + 去重
        assertEquals(setOf("老张", "小张"), node.aliases.toSet())
    }

    @Test
    fun getOrCreateIsolatesPeers() = runTest {
        val b = bundle()
        val p1 = b.entities.getOrCreate(CorePeerId("peer-1"), "张三", "person", emptyList(), now = 100L)
        val p2 = b.entities.getOrCreate(CorePeerId("peer-2"), "张三", "person", emptyList(), now = 100L)
        assertTrue(p1.created && p2.created)
        assertNotEquals(p1.entityId, p2.entityId)
    }

    @Test
    fun getOrCreateRejectsBlankName() = runTest {
        val b = bundle()
        val e = runCatching { b.entities.getOrCreate(peer, "  ", "person", emptyList(), now = 100L) }
        assertTrue(e.isFailure)
    }

    // ---------- linkMemory / 关联查询 ----------

    @Test
    fun linkMemoryIsIdempotentAndQueryable() = runTest {
        val b = bundle()
        val e = b.entities.getOrCreate(peer, "张三", "person", emptyList(), now = 100L).entityId
        val m = b.seedMemory("张三相关记忆")

        b.entities.linkMemory(m, e, "about")
        b.entities.linkMemory(m, e, "mentions") // 重复关联无害（PK 冲突忽略，role 保持首次写入）
        b.entities.linkMemory(m, e, "about")

        val links = b.entities.memoriesOfEntity(e)
        assertEquals(1, links.size)
        assertEquals("about", links.single().role)
        assertEquals(m, links.single().memoryId)
        val entities = b.entities.entitiesOfMemory(m)
        assertEquals(1, entities.size)
        assertEquals("张三", entities.single().name)
    }

    // ---------- upsertEdge 幂等 ----------

    @Test
    fun upsertEdgeIsIdempotentAndUpdatesEvidence() = runTest {
        val b = bundle()
        val from = b.entities.getOrCreate(peer, "张三", "person", emptyList(), now = 100L).entityId
        val to = b.entities.getOrCreate(peer, "goto", "project", emptyList(), now = 100L).entityId

        val m1 = b.seedMemory("佐证一", now = 1100L)
        val m2 = b.seedMemory("佐证二", now = 1200L)
        b.entities.upsertEdge(from, to, "works_on", m1, now = 1000L)
        b.entities.upsertEdge(from, to, "works_on", m1, now = 2000L) // 完全重复 → 无新增行
        b.entities.upsertEdge(from, to, "works_on", m2, now = 3000L) // 冲突 → evidence/updated_at 更新

        val edges = b.entities.edgesOfPeer(peer)
        assertEquals(1, edges.size)
        val edge = edges.single()
        assertEquals(m2, edge.evidenceMemory)
        assertEquals(3000L, edge.updatedAt)
    }

    @Test
    fun upsertEdgeKeepsDistinctRelations() = runTest {
        val b = bundle()
        val from = b.entities.getOrCreate(peer, "张三", "person", emptyList(), now = 100L).entityId
        val to = b.entities.getOrCreate(peer, "goto", "project", emptyList(), now = 100L).entityId
        b.entities.upsertEdge(from, to, "works_on", null, 1000L)
        b.entities.upsertEdge(from, to, "likes", null, 1000L) // 不同 relation 独立成边
        assertEquals(2, b.entities.edgesOfPeer(peer).size)
    }

    @Test
    fun upsertEdgeAllowsNullEvidence() = runTest {
        val b = bundle()
        val from = b.entities.getOrCreate(peer, "A", "concept", emptyList(), now = 100L).entityId
        val to = b.entities.getOrCreate(peer, "B", "concept", emptyList(), now = 100L).entityId
        b.entities.upsertEdge(from, to, "related_to", null, 1000L)
        assertNull(b.entities.edgesOfPeer(peer).single().evidenceMemory)
    }

    // ---------- neighbors 邻接查询 ----------

    @Test
    fun neighborsReturnsBidirectionalGraph() = runTest {
        val b = bundle()
        val center = b.entities.getOrCreate(peer, "张三", "person", emptyList(), now = 100L).entityId
        val proj = b.entities.getOrCreate(peer, "goto", "project", emptyList(), now = 100L).entityId
        val org = b.entities.getOrCreate(peer, "acme", "org", emptyList(), now = 100L).entityId

        b.entities.upsertEdge(center, proj, "works_on", null, 1000L) // 出边
        b.entities.upsertEdge(org, center, "employs", null, 2000L)   // 入边

        val g = assertNotNull(b.entities.neighbors(center))
        assertEquals(center, g.center.id)
        // 双向邻居都可见
        assertEquals(setOf(proj, org), g.nodes.map { it.id }.toSet())
        assertEquals(2, g.edges.size)
        // updatedAt 降序
        assertTrue(g.edges[0].updatedAt >= g.edges[1].updatedAt)
    }

    @Test
    fun neighborsOfIsolatedEntityIsEmptyButNotNull() = runTest {
        val b = bundle()
        val lone = b.entities.getOrCreate(peer, "孤立的", "concept", emptyList(), now = 100L).entityId
        val g = assertNotNull(b.entities.neighbors(lone))
        assertTrue(g.nodes.isEmpty())
        assertTrue(g.edges.isEmpty())
    }

    @Test
    fun neighborsOfUnknownEntityIsNull() = runTest {
        val b = bundle()
        assertNull(b.entities.neighbors(EntityId("01UNKNOWN000000000000000X")))
    }

    // ---------- findByName 列表/搜索 ----------

    @Test
    fun findByNameListsAllAndFiltersByQuery() = runTest {
        val b = bundle()
        b.entities.getOrCreate(peer, "张三", "person", listOf("老张"), now = 100L)
        b.entities.getOrCreate(peer, "goto", "project", emptyList(), now = 200L)
        b.entities.getOrCreate(peer, "SQLite", "concept", emptyList(), now = 300L)

        assertEquals(3, b.entities.findByName(peer, "").size)
        // name 包含匹配
        assertEquals(listOf("goto"), b.entities.findByName(peer, "got").map { it.name })
        // aliases 命中（JSON 文本 LIKE 兜底）
        assertTrue(b.entities.findByName(peer, "老张").map { it.name }.contains("张三"))
        // 大小写不敏感
        assertTrue(b.entities.findByName(peer, "sqlite").map { it.name }.contains("SQLite"))
        // 无命中
        assertTrue(b.entities.findByName(peer, "不存在的东西").isEmpty())
        // peer 隔离
        assertTrue(b.entities.findByName(CorePeerId("other-peer"), "张三").isEmpty())
    }

    // ---------- 类型白名单（DB CHECK 兜底） ----------

    @Test
    fun getOrCreateRejectsIllegalType() = runTest {
        val b = bundle()
        val result = runCatching { b.entities.getOrCreate(peer, "坏类型", "animal", emptyList(), now = 100L) }
        assertTrue(result.isFailure, "白名单应拒绝非法 type（port 层前置校验）")
    }
}
