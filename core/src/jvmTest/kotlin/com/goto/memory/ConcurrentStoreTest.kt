package com.goto.memory

import com.goto.memory.model.Confidence
import com.goto.memory.model.CorePeerId
import com.goto.memory.model.MemoryDraft
import com.goto.memory.model.MemoryKind
import com.goto.memory.model.MessageId
import com.goto.memory.model.SessionId
import com.goto.memory.model.newUlid
import com.goto.memory.store.DriverFactory
import com.goto.memory.store.FtsSupport
import com.goto.memory.store.JdbcFtsSupport
import com.goto.memory.store.JdbcMemoryStore
import com.goto.memory.store.JdbcMessageStore
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * 并发压力：多协程同时写库 + 开事务（修复前 Dispatchers.IO 多线程下
 * 会在共享连接上交叠 BEGIN TRANSACTION → SQLite 报错；修复后统一
 * DB_SINGLE_THREAD 串行化）。
 */
class ConcurrentStoreTest {

    @Test
    fun `concurrent creates and transactions do not interleave`() = runTest {
        val handles = DriverFactory().create(DriverFactory.Config(dbPath = "jdbc:sqlite::memory:"))
        val store = JdbcMemoryStore(handles.database, handles.connection, JdbcFtsSupport(handles.connection))
        val peer = CorePeerId("peer-1")

        val msgStore = JdbcMessageStore(handles.database)
        msgStore.ensurePeer(peer, "p", isSelf = false, System.currentTimeMillis())
        // 必须用真实会话 id（sessions FK）
        val session = msgStore.createSession(peer, System.currentTimeMillis())

        // 32 个协程并发：一半 createMemory（四表+FTS 单事务），一半直接消息落库
        val results = (1..32).map { i ->
            async {
                if (i % 2 == 0) {
                    store.createMemory(
                        MemoryDraft(
                            content = "并发记忆 $i",
                            kind = MemoryKind.SEMANTIC,
                            confidence = Confidence.USER_STATED,
                            importance = 0.5f,
                            tags = listOf("并发"),
                            sourceMessageIds = emptyList(),
                            draftReason = "stress",
                        ),
                        peerId = peer,
                        sourceSession = session,
                        actor = "test",
                        now = System.currentTimeMillis() + i,
                    )
                } else {
                    store.updateConfidence(
                        id = run {
                            // 先造一条再升级，制造事务嵌套压力
                            val id = store.createMemory(
                                MemoryDraft(
                                    content = "升级前 $i",
                                    kind = MemoryKind.SEMANTIC,
                                    confidence = Confidence.INFERRED,
                                    importance = 0.5f,
                                    tags = listOf("并发"),
                                    sourceMessageIds = emptyList(),
                                    draftReason = "stress",
                                ),
                                peerId = peer,
                                sourceSession = session,
                                actor = "test",
                                now = System.currentTimeMillis() + i,
                            )
                            id
                        },
                        confidence = Confidence.USER_STATED,
                        actor = "test",
                        changeNote = "stress upgrade",
                        now = System.currentTimeMillis() + i,
                    )
                }
                true
            }
        }.awaitAll()

        assertEquals(32, results.size)
        assertTrue(results.all { it })
        // 全部落库
        val all = store.listMemories(peer, status = null, kind = null)
        assertEquals(32, all.size)
    }
}
