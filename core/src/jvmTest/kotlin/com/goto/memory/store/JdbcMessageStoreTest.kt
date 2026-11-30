package com.goto.memory.store

import com.goto.memory.model.ChatMessage
import com.goto.memory.model.Confidence
import com.goto.memory.model.CorePeerId
import com.goto.memory.model.MemoryDraft
import com.goto.memory.model.MemoryKind
import com.goto.memory.model.MessageId
import com.goto.memory.model.SessionId
import com.goto.memory.store.ports.MessageStore
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * MessageStore 内存 JDBC 真实 SQL 测试（契约第 2 条）。
 * 覆盖：建表（Schema.create 全量 DDL + FK/CHECK）、消息落库幂等、
 * 会话列表/过期扫描、提取游标幂等推进（S3/§3.5）。
 */
class JdbcMessageStoreTest {

    private fun fixture(): Triple<DriverFactory.Handles, JdbcMessageStore, JdbcRuntimeMetaStore> {
        val handles = DriverFactory().create(DriverFactory.Config(dbPath = "jdbc:sqlite::memory:"))
        return Triple(handles, JdbcMessageStore(handles.database), JdbcRuntimeMetaStore(handles.database))
    }

    private fun msg(session: SessionId, peer: CorePeerId, ts: Long, content: String, inbound: Boolean = true) =
        ChatMessage(
            id = MessageId(com.goto.memory.model.newUlid()),
            sessionId = session,
            peerId = peer,
            direction = if (inbound) "inbound" else "outbound",
            msgType = "text",
            content = content,
            ts = ts,
        )

    @Test
    fun schemaCreatesAllTablesAndFts() = runTest {
        val (handles, _, _) = fixture()
        val tables = handles.connection.createStatement().use { st ->
            st.executeQuery("SELECT name FROM sqlite_master WHERE type IN ('table','view') ORDER BY name").use { rs ->
                val names = mutableListOf<String>()
                while (rs.next()) names.add(rs.getString(1))
                names
            }
        }
        // 全部业务表 + FTS external content + schema_meta（S5）
        listOf(
            "peers", "sessions", "messages", "memories", "memory_tags", "memory_sources",
            "memory_versions", "entities", "memory_entities", "entity_edges",
            "memory_usage_log", "schema_meta", "memory_fts",
        ).forEach { assertTrue(it in tables, "table missing: $it") }
        // FTS external content 形态（S1）
        val ftsDdl = handles.connection.createStatement().use { st ->
            st.executeQuery("SELECT sql FROM sqlite_master WHERE name='memory_fts'").use { rs ->
                rs.next(); rs.getString(1)
            }
        }
        assertTrue(ftsDdl.contains("content='memories'"), "S1: external content required")
        assertTrue(ftsDdl.contains("tokenize='trigram'"), "S2: trigram tokenizer required")
        // CHECK 白名单（S7）抽样：importance 越界必须被拒（逐条执行，sqlite-jdbc 不支持分号拼接）
        val err = runCatching {
            handles.connection.createStatement().use { st ->
                st.execute("INSERT INTO peers(id, created_at) VALUES('p', 1)")
                st.execute("INSERT INTO sessions(id, peer_id, started_at, last_msg_at) VALUES('s','p',1,1)")
                st.execute(
                    "INSERT INTO memories(id, peer_id, kind, content, confidence, importance, created_at, updated_at) " +
                        "VALUES('m','p','semantic','x','inferred',1.5,1,1)"
                )
            }
        }.exceptionOrNull()
        assertNotNull(err, "S7: importance CHECK must reject 1.5")
        handles.driver.close()
    }

    @Test
    fun peerSessionMessageRoundTrip() = runTest {
        val (handles, store, _) = fixture()
        val peer = CorePeerId("wx-user-1")
        store.ensurePeer(peer, "小王", isSelf = false, now = 1000L)
        val session = store.createSession(peer, now = 1000L)

        store.appendMessage(msg(session, peer, 1100L, "你好"), rawJson = null)
        store.appendMessage(msg(session, peer, 1200L, "我对花生过敏"), rawJson = null)
        store.appendMessage(msg(session, peer, 1300L, "回复：好的"), rawJson = "{}")

        val all = store.getSessionMessages(session)
        assertEquals(3, all.size)
        assertEquals(listOf(1100L, 1200L, 1300L), all.map { it.ts }) // ts 升序

        val range = store.getMessages(session, fromTs = 1200L, uptoTs = 1200L)
        assertEquals(1, range.size)
        assertEquals("我对花生过敏", range[0].content)

        // 幂等：同 id 重写忽略
        val dup = all[0]
        store.appendMessage(dup, rawJson = null)
        assertEquals(3, store.getSessionMessages(session).size)

        val info = store.getSession(session)
        assertNotNull(info)
        assertEquals("active", info.state)
        assertEquals(1300L, info.lastMsgAt)
        assertNull(info.extractedUptoTs) // S3：从未提取
        handles.driver.close()
    }

    @Test
    fun expiredActiveSessionsScan() = runTest {
        val (handles, store, _) = fixture()
        val peer = CorePeerId("wx-user-2")
        store.ensurePeer(peer, null, isSelf = false, now = 0)
        val s1 = store.createSession(peer, now = 1000L)
        val s2 = store.createSession(peer, now = 2000L)
        store.appendMessage(msg(s1, peer, 1500L, "m1"), rawJson = null)
        // s2 消息为近期（now=10_000 仍在活跃窗口内）——区别于 s1 的过期静默
        store.appendMessage(msg(s2, peer, 9000L, "m2"), rawJson = null)

        // now=10_000，warm_gap=4_000 → last_msg_at < 6_000 的 active 会话只有 s1
        val expired = store.findExpiredActiveSessions(nowMs = 10_000L, warmGapMs = 4_000L)
        assertEquals(listOf(s1.value), expired.map { it.id.value })

        // 状态迁移后不再命中
        store.updateSessionState(s1, "warm", lastMsgAt = null)
        assertTrue(store.findExpiredActiveSessions(10_000L, 4_000L).isEmpty())
        handles.driver.close()
    }

    @Test
    fun extractionCursorIdempotentAdvance() = runTest {
        val (handles, store, _) = fixture()
        val peer = CorePeerId("wx-user-3")
        store.ensurePeer(peer, null, isSelf = false, now = 0)
        val session = store.createSession(peer, now = 1000L)
        store.appendMessage(msg(session, peer, 1000L, "a"), rawJson = null)
        store.appendMessage(msg(session, peer, 2000L, "b"), rawJson = null)
        store.appendMessage(msg(session, peer, 3000L, "c"), rawJson = null)

        // 首次提取到 2000
        assertTrue(store.advanceExtractionCursor(session, uptoTs = 2000L, now = 10L))
        var info = store.getSession(session)!!
        assertEquals(2000L, info.extractedUptoTs)
        assertEquals(10L, info.extractedAt)

        // 旧批次乱序回写（upto=1500 < 2000）→ 不推进（§3.5 幂等）
        assertFalse(store.advanceExtractionCursor(session, uptoTs = 1500L, now = 20L))
        info = store.getSession(session)!!
        assertEquals(2000L, info.extractedUptoTs)
        assertEquals(10L, info.extractedAt) // extracted_at 不变

        // 相同游标重复推进 → 返回 false（无变化）
        assertFalse(store.advanceExtractionCursor(session, uptoTs = 2000L, now = 30L))

        // 增量推进（保温回归后新消息）→ 成功
        assertTrue(store.advanceExtractionCursor(session, uptoTs = 3000L, now = 40L))
        info = store.getSession(session)!!
        assertEquals(3000L, info.extractedUptoTs)
        assertEquals(40L, info.extractedAt)
        handles.driver.close()
    }

    @Test
    fun sessionSummaryAndListByState() = runTest {
        val (handles, store, _) = fixture()
        val peer = CorePeerId("wx-user-4")
        store.ensurePeer(peer, null, isSelf = false, now = 0)
        val s1 = store.getOrCreateSession(peer, now = 1000L)
        // getOrCreateSession 语义：最新会话存在即复用（新会话开立由 gateway 状态机负责）
        val s2 = store.getOrCreateSession(peer, now = 900_000L)
        assertEquals(s1, s2)
        assertEquals(1, store.listSessions(null).size)

        store.updateSessionState(s1, "archived", lastMsgAt = null)
        store.updateSessionSummary(s1, "讨论了花生过敏话题")
        val archived = store.listSessions("archived")
        assertEquals(1, archived.size)
        assertEquals("讨论了花生过敏话题", archived[0].summary)
        assertEquals(s1.value, archived[0].id.value)

        // archived 后 latest 查询不再返回它 → 新会话得以创建
        val s3 = store.getOrCreateSession(peer, now = 901_000L)
        assertTrue(s3 != s1)
        assertEquals(2, store.listSessions(null).size)
        handles.driver.close()
    }
}
