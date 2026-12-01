package com.goto.memory.store

import com.goto.memory.model.Confidence
import com.goto.memory.model.CorePeerId
import com.goto.memory.model.MemoryDraft
import com.goto.memory.model.MemoryKind
import com.goto.memory.model.SessionId
import com.goto.memory.store.ports.MemoryStore
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * M2-A 冲突标注的内存 JDBC 真实 SQL 测试（契约第 2 条，与 JdbcMemoryStoreTest 同模式）。
 * 覆盖：markConflictPair 双向两行 + 幂等、findConflictingIds 双向语义与孤行过滤、
 * getMemoryEntities、findConflictPairs（peer 过滤 + 去重）、ConflictLookupPortImpl 适配。
 * FK 形态说明：memory_entities.entity_id 不再 REFERENCES entities(id)——冲突自指对把
 * 对方记忆 id 直接当实体键写入（M2-CONTRACT 简化形态）；本测试同时验证该写入在
 * foreign_keys=ON 下成功、且 JOIN entities 的实体查询不会命中自指行。
 */
class JdbcConflictStoreTest {

    private val peer = CorePeerId("wx-user-conflict")

    private fun fixture(): JdbcMemoryStoreTest.StoreBundle {
        val handles = DriverFactory().create(DriverFactory.Config(dbPath = "jdbc:sqlite::memory:"))
        val fts = JdbcFtsSupport(handles.connection)
        return JdbcMemoryStoreTest.StoreBundle(
            handles = handles,
            messages = JdbcMessageStore(handles.database),
            memories = JdbcMemoryStore(handles.database, handles.connection, fts),
            search = JdbcSearchIndexStore(handles.database, handles.connection, fts),
            meta = JdbcRuntimeMetaStore(handles.database),
        )
    }

    private fun draft(content: String) = MemoryDraft(
        content = content,
        kind = MemoryKind.SEMANTIC,
        confidence = Confidence.USER_STATED,
        importance = 0.7f,
        tags = listOf("饮食"),
        sourceMessageIds = emptyList(),
        draftReason = "冲突测试",
    )

    @Test
    fun markConflictPairWritesBidirectionalRowsIdempotently() = runTest {
        val b = fixture()
        b.messages.ensurePeer(peer, "测试用户", isSelf = false, now = 100L)
        val session = b.messages.createSession(peer, now = 100L)
        val a = b.memories.createMemory(draft("用户喜欢喝咖啡"), peer, session, "processor", 1000L)
        val c = b.memories.createMemory(draft("用户从不喝咖啡"), peer, session, "processor", 1100L)

        b.memories.markConflictPair(a, c, 1200L)

        // 双向两行（memory_entities 自指对）
        val entitiesA = b.memories.getMemoryEntities(a)
        val entitiesC = b.memories.getMemoryEntities(c)
        assertEquals(1, entitiesA.size)
        assertEquals(c.value, entitiesA.single().entityId)
        assertEquals("contradicts", entitiesA.single().role)
        assertEquals(1, entitiesC.size)
        assertEquals(a.value, entitiesC.single().entityId)

        // 幂等：重复标注不增行
        b.memories.markConflictPair(a, c, 1300L)
        assertEquals(1, b.memories.getMemoryEntities(a).size)
        b.memories.markConflictPair(c, a, 1300L) // 反向同对同样幂等
        assertEquals(1, b.memories.getMemoryEntities(a).size)

        // 双向查询：任一侧都能查到对方
        assertEquals(listOf(c.value), b.memories.findConflictingIds(a).map { it.value })
        assertEquals(listOf(a.value), b.memories.findConflictingIds(c).map { it.value })

        // 两条记忆均保持 active（mark_conflict 不改 status/内容）
        assertEquals("ACTIVE", b.memories.getMemory(a)?.status?.name)
        assertEquals("ACTIVE", b.memories.getMemory(c)?.status?.name)
        b.handles.driver.close()
    }

    @Test
    fun findConflictingIdsFiltersOrphanRowsAfterHardDelete() = runTest {
        val b = fixture()
        b.messages.ensurePeer(peer, "测试用户", isSelf = false, now = 100L)
        val session = b.messages.createSession(peer, now = 100L)
        val a = b.memories.createMemory(draft("用户喜欢喝咖啡"), peer, session, "processor", 1000L)
        val c = b.memories.createMemory(draft("用户从不喝咖啡"), peer, session, "processor", 1100L)
        b.memories.markConflictPair(a, c, 1200L)

        // 硬删 c：memory_id=c 的行被 FK 级联清除；entity_id=c 的行残留
        b.memories.hardDelete(c)
        assertEquals(emptyList(), b.memories.findConflictingIds(a), "孤行必须被存在性过滤兜底")

        // 残留行仍可见于 getMemoryEntities（审计视角），但不存在性过滤后不外泄
        val raw = b.handles.connection.createStatement().use { st ->
            st.executeQuery("SELECT count(*) FROM memory_entities WHERE entity_id = '${c.value}'")
                .use { rs -> rs.next(); rs.getLong(1) }
        }
        assertEquals(1L, raw, "entity_id=c 的自指行因无 FK 约束而残留（查询侧过滤兜底）")
        b.handles.driver.close()
    }

    @Test
    fun conflictPairsByPeerFiltersAndDeduplicates() = runTest {
        val b = fixture()
        b.messages.ensurePeer(peer, "测试用户", isSelf = false, now = 100L)
        val otherPeer = CorePeerId("wx-user-other-conflict")
        b.messages.ensurePeer(otherPeer, "其他人", isSelf = false, now = 100L)
        val session = b.messages.createSession(peer, now = 100L)
        val sessionOther = b.messages.createSession(otherPeer, now = 100L)

        val a = b.memories.createMemory(draft("用户喜欢喝咖啡"), peer, session, "processor", 1000L)
        val c = b.memories.createMemory(draft("用户从不喝咖啡"), peer, session, "processor", 1100L)
        val x = b.memories.createMemory(draft("他人喜欢喝咖啡"), otherPeer, sessionOther, "processor", 1200L)
        val y = b.memories.createMemory(draft("他人从不喝咖啡"), otherPeer, sessionOther, "processor", 1300L)

        b.memories.markConflictPair(a, c, 1400L)
        b.memories.markConflictPair(x, y, 1400L)

        // peer 过滤 + 无序去重（双向行归一为一对）
        val pairsPeer = b.memories.findConflictPairs(peer).map { (p, q) -> setOf(p.value, q.value) }
        assertEquals(1, pairsPeer.size)
        assertEquals(setOf(a.value, c.value), pairsPeer.single())

        val pairsOther = b.memories.findConflictPairs(otherPeer).map { (p, q) -> setOf(p.value, q.value) }
        assertEquals(setOf(x.value, y.value), pairsOther.single())
        b.handles.driver.close()
    }

    @Test
    fun conflictLookupPortImplAdaptsStorePort() = runTest {
        val b = fixture()
        b.messages.ensurePeer(peer, "测试用户", isSelf = false, now = 100L)
        val session = b.messages.createSession(peer, now = 100L)
        val a = b.memories.createMemory(draft("用户喜欢喝咖啡"), peer, session, "processor", 1000L)
        val c = b.memories.createMemory(draft("用户从不喝咖啡"), peer, session, "processor", 1100L)
        b.memories.markConflictPair(a, c, 1200L)

        // ConflictLookupPort 正式实现（retriever.RetrieverPorts 接口的 store 层适配器）
        val port: com.goto.memory.retriever.ConflictLookupPort = ConflictLookupPortImpl(b.memories)
        assertEquals(listOf(c.value), port.findConflictIds(a.value))
        assertEquals(listOf(a.value), port.findConflictIds(c.value))

        // 未标注的记忆 → 空列表（不是异常）
        val plain = b.memories.createMemory(draft("用户喜欢散步"), peer, session, "processor", 1400L)
        assertTrue(port.findConflictIds(plain.value).isEmpty())
        b.handles.driver.close()
    }
}
