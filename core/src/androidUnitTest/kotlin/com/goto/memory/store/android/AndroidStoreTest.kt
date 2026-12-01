package com.goto.memory.store.android

import android.content.Context
import com.goto.memory.model.Confidence
import com.goto.memory.model.CorePeerId
import com.goto.memory.model.MemoryDraft
import com.goto.memory.model.MemoryId
import com.goto.memory.model.MemoryKind
import com.goto.memory.model.MemoryStatus
import com.goto.memory.store.AndroidDriverFactory
import com.goto.memory.vector.CosineKernel
import kotlinx.coroutines.test.runTest
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.SQLiteMode
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Android 存储层测试（Robolectric：真实 SQLite + 真实 SupportSQLiteDatabase）。
 *
 * 存在意义：Android 侧 FTS/向量全是**手写 SQL**，编译器只能保证语法，跑起来才发现
 * 绑定参数个数、Cursor 列序、事务边界等问题。本测试让这些路径真的执行一次。
 *
 * 重点验证（对应验收标准 4）：
 * 1. **[transactionRollbackAlsoRollsBackFts]** —— FTS 写入与记忆写入**同事务**。
 *    这是 `AndroidFtsSupport` 必须拿到「驱动正在用的那一个 db 实例」的实证：
 *    若实现另开了 helper（第二条连接），事务回滚后 FTS 词条会残留，此用例必失败。
 * 2. FTS 三同步点（插入/编辑/硬删）与中文 trigram 检索。
 * 3. 纯 Kotlin 向量通道：upsert → knn 排序正确，peer 隔离。
 * 4. status 变化（软删/归档）不同步 FTS，但检索侧按 active 过滤。
 */
@RunWith(RobolectricTestRunner::class)
// sdk 33：FTS5 与该版本系统 SQLite 的 trigram 均可用；
// SQLiteMode.NATIVE：Robolectric 默认的 Legacy shadow 是自研 SQLite 实现、
// **不含 FTS5 模块**（报 "no such module: fts5"），必须切原生模式才能跑真实 SQLite。
@Config(sdk = [33], manifest = Config.NONE)
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class AndroidStoreTest {

    private val peer = CorePeerId("wx-user-android")

    /** 每个用例用独立库文件，避免 Robolectric 下复用同一文件造成数据串扰。 */
    private fun fixture(): AndroidDriverFactory.Handles {
        val context = RuntimeEnvironment.getApplication()
        val name = "test-${System.nanoTime()}.db"
        context.deleteDatabase(name)
        return AndroidDriverFactory(context).createHandles(name)
    }

    private fun draft(
        content: String,
        kind: MemoryKind = MemoryKind.SEMANTIC,
        confidence: Confidence = Confidence.USER_STATED,
        importance: Float = 0.7f,
        tags: List<String> = listOf("健康"),
    ) = MemoryDraft(
        content = content,
        kind = kind,
        confidence = confidence,
        importance = importance,
        tags = tags,
        sourceMessageIds = emptyList(),
        draftReason = "Android 测试",
    )

    // ---------- 关键：事务一致性 ----------

    /**
     * 事务回滚必须同时回滚记忆行与 FTS 词条。
     *
     * 做法：在一个 `db.transaction {}` 内手写插入 memories 行 + 调 `fts.insertSync`，
     * 然后主动抛异常触发回滚；随后断言**两者都没留下**。
     *
     * 这同时证明了 `AndroidFtsSupport` 使用的 db 与 SQLDelight 事务是同一连接——
     * 否则 FTS 的 execSQL 会落在另一个连接上，独立提交，回滚不掉。
     */
    @Test
    fun transactionRollbackAlsoRollsBackFts() = runTest {
        val h = fixture()
        h.messageStore.ensurePeer(peer, "测试用户", isSelf = false, now = 100L)
        val session = h.messageStore.createSession(peer, now = 100L)

        val id = "rollback-probe"
        val content = "这条记忆应该被回滚掉"

        val thrown = runCatching {
            h.database.transaction {
                h.database.memoriesQueries.insertMemory(
                    id = id,
                    peer_id = peer.value,
                    kind = "semantic",
                    content = content,
                    confidence = "user_stated",
                    importance = 0.5,
                    created_at = 1000L,
                    updated_at = 1000L,
                    source_session = session.value,
                )
                val rowid = h.fts.rowidForMemorySync(id)
                    ?: error("rowid missing inside transaction")
                h.fts.insertSync(rowid, content)
                // 同一事务内双方都可见
                assertNotNull(h.database.memoriesQueries.selectMemory(id).executeAsOneOrNull())
                throw IllegalStateException("force rollback")
            }
        }.exceptionOrNull()

        assertTrue(thrown is IllegalStateException, "事务应因主动抛出而回滚")

        // 记忆行已回滚
        assertNull(
            h.database.memoriesQueries.selectMemory(id).executeAsOneOrNull(),
            "回滚后 memories 不得残留该行",
        )
        // FTS 词条也必须回滚（若 FTS 走的是另一条连接，这里会残留 → 检索出已不存在的记忆）
        val hits = h.searchIndex.searchFts(peer, "应该被回滚掉", limit = 10)
        assertTrue(
            hits.none { it.memoryId.value == id },
            "回滚后 FTS 不得残留词条（否则说明 FTS 不在同一事务连接上）",
        )
        // 统计口径也应一致（0 行记忆 / 0 词条）
        assertEquals(0L, h.fts.countMemories())
        assertEquals(0L, h.fts.countFts())

        h.close()
    }

    // ---------- FTS 三同步点 ----------

    @Test
    fun ftsInsertSyncPointEnablesChineseTrigramSearch() = runTest {
        val h = fixture()
        h.messageStore.ensurePeer(peer, "测试用户", isSelf = false, now = 100L)
        val session = h.messageStore.createSession(peer, now = 100L)

        h.memoryStore.createMemory(draft("用户对花生严重过敏，每次吃都会起疹子"), peer, session, "processor", 1000L)
        h.memoryStore.createMemory(draft("用户正在准备六月的马拉松", kind = MemoryKind.EPISODIC), peer, session, "processor", 1100L)

        // 命中：trigram 下子串命中；fts5 缺失时走 LIKE（instr）同样命中。
        // 两条路径都应给出「插入同步点后即可检索」的结论。
        val hits = h.searchIndex.searchFts(peer, "严重过敏", limit = 10)
        assertEquals(1, hits.size, "插入同步点后应可检索（trigram 或 LIKE 路径）")
        assertTrue(hits[0].rank > 0f && hits[0].rank <= 1f, "rank 必须落在 (0,1]")
        assertTrue(hits[0].snippet.isNotBlank(), "snippet 摘录不应为空")

        // 2 字符 → LIKE 回退（两种形态下都是回退）
        val fallback = h.searchIndex.searchFts(peer, "疹子", limit = 10)
        assertTrue(h.searchIndex.lastFtsQueryWasFallback(), "2 字符查询必须走 LIKE 回退")
        assertEquals(1, fallback.size)

        h.close()
    }

    @Test
    fun ftsEditSyncPointReplacesOldTerms() = runTest {
        val h = fixture()
        h.messageStore.ensurePeer(peer, "测试用户", isSelf = false, now = 100L)
        val session = h.messageStore.createSession(peer, now = 100L)
        val id = h.memoryStore.createMemory(draft("用户喜欢喝绿茶"), peer, session, "processor", 1000L)

        assertEquals(1, h.searchIndex.searchFts(peer, "喜欢喝绿茶", limit = 10).size)

        h.memoryStore.editMemoryContent(id, "用户改喝红茶了", "user", "updated", null, 1100L)

        assertEquals(0, h.searchIndex.searchFts(peer, "喜欢喝绿茶", limit = 10).size, "旧词条必须被删除")
        assertEquals(1, h.searchIndex.searchFts(peer, "改喝红茶", limit = 10).size, "新词条必须已建立")

        h.close()
    }

    @Test
    fun ftsDeleteSyncPointOnHardDelete() = runTest {
        val h = fixture()
        h.messageStore.ensurePeer(peer, "测试用户", isSelf = false, now = 100L)
        val session = h.messageStore.createSession(peer, now = 100L)
        val id = h.memoryStore.createMemory(draft("用户养了一只猫"), peer, session, "processor", 1000L)

        assertEquals(1, h.searchIndex.searchFts(peer, "养了一只猫", limit = 10).size)

        h.memoryStore.hardDelete(id)

        assertEquals(0, h.searchIndex.searchFts(peer, "养了一只猫", limit = 10).size, "硬删后词条必须清除")
        assertEquals(0L, h.fts.countFts(), "硬删后 FTS 应为空")
        h.close()
    }

    @Test
    fun softDeleteKeepsFtsButFiltersFromSearch() = runTest {
        val h = fixture()
        h.messageStore.ensurePeer(peer, "测试用户", isSelf = false, now = 100L)
        val session = h.messageStore.createSession(peer, now = 100L)
        val id = h.memoryStore.createMemory(draft("用户讨厌香菜"), peer, session, "processor", 1000L)

        h.memoryStore.softDelete(id, "user", null, 1100L)

        // status 变化不同步 FTS：词条仍在
        assertEquals(1L, h.fts.countFts(), "软删不应删除 FTS 词条")
        // 但检索按 status='active' 过滤
        assertEquals(0, h.searchIndex.searchFts(peer, "讨厌香菜", limit = 10).size, "软删记忆不得被检索到")
        h.close()
    }

    @Test
    fun rebuildFtsRestoresConsistency() = runTest {
        val h = fixture()
        h.messageStore.ensurePeer(peer, "测试用户", isSelf = false, now = 100L)
        val session = h.messageStore.createSession(peer, now = 100L)
        h.memoryStore.createMemory(draft("用户热爱潜水"), peer, session, "processor", 1000L)

        // 人为破坏：清空 FTS（模拟索引漂移）。
        // 注意 fts5 可用与否清空手段不同：真 FTS5 用 'delete-all' 命令，
        // 降级普通表直接 DELETE。两种形态下 rebuild 都必须能重建。
        if (h.fts is AndroidFtsSupport && h.fts.ftsAvailable) {
            h.sqliteDb.execSQL("INSERT INTO memory_fts(memory_fts) VALUES('delete-all')")
        } else {
            h.sqliteDb.execSQL("DELETE FROM memory_fts")
        }
        assertEquals(0L, h.fts.countFts())

        h.searchIndex.rebuildFts()

        assertEquals(1L, h.fts.countFts(), "rebuild 后词条应与 memories 对齐")
        assertEquals(1, h.searchIndex.searchFts(peer, "热爱潜水", limit = 10).size)
        h.close()
    }

    // ---------- 纯 Kotlin 向量通道（Android 可用性核心） ----------

    @Test
    fun vectorChannelIsAlwaysAvailableAndRanksCorrectly() = runTest {
        val h = fixture()
        assertTrue(h.searchIndex.vectorAvailable, "Android 纯 Kotlin 向量通道必须恒可用（无原生扩展）")

        val a = MemoryId("vec-a")
        val b = MemoryId("vec-b")
        val c = MemoryId("vec-c")
        h.searchIndex.upsertVector(a, peer, floatArrayOf(1f, 0f))
        h.searchIndex.upsertVector(b, peer, floatArrayOf(1f, 1f))
        h.searchIndex.upsertVector(c, peer, floatArrayOf(0f, 1f))

        val hits = h.searchIndex.knn(peer, floatArrayOf(1f, 0f), k = 3)

        assertEquals(listOf(a, b, c), hits.map { it.memoryId }, "向量结果须按距离升序")
        assertEquals(0f, hits.first().distance, 1e-5f, "同向距离应为 0")
        assertEquals(1f, hits.last().distance, 1e-5f, "正交距离应为 1")
        assertEquals(2, h.searchIndex.vectorDim())
        h.close()
    }

    @Test
    fun vectorChannelIsolatesPeersAndSupportsDelete() = runTest {
        val h = fixture()
        val other = CorePeerId("other-peer")
        h.searchIndex.upsertVector(MemoryId("mine"), peer, floatArrayOf(1f, 0f))
        h.searchIndex.upsertVector(MemoryId("theirs"), other, floatArrayOf(1f, 0.01f))

        val hits = h.searchIndex.knn(peer, floatArrayOf(1f, 0f), k = 10)
        assertEquals(listOf("mine"), hits.map { it.memoryId.value }, "不得跨 peer 召回")

        h.searchIndex.deleteVector(MemoryId("mine"))
        assertEquals(0, h.searchIndex.knn(peer, floatArrayOf(1f, 0f), k = 10).size)
        h.close()
    }

    @Test
    fun vectorChannelDegradesToEmptyOnEmptyStore() = runTest {
        val h = fixture()
        // 契约：SearchIndexStore.vectorDim() 在「无向量」时返回 -1
        // （VectorIndex.dim() 把后端的 0 映射为 -1，与 JVM 版 vec 不可用时一致）
        assertEquals(-1, h.searchIndex.vectorDim(), "空库无向量通道维度，应为 -1")
        assertEquals(emptyList(), h.searchIndex.knn(peer, floatArrayOf(1f, 0f), k = 5))
        h.close()
    }

    // ---------- MessageStore / 连接捕获 ----------

    @Test
    fun driverHandlesExposeSameDbInstanceUsedByTransactions() = runTest {
        val h = fixture()
        // 非空即证明 onOpen 已捕获；再验证它确实连着当前库：
        // 用 SQLDelight 写一行，再用 fts 的 sync 方法从同一个 db 读回来。
        h.messageStore.ensurePeer(peer, "一致性检查", isSelf = false, now = 100L)
        val session = h.messageStore.createSession(peer, now = 100L)
        val id = h.memoryStore.createMemory(draft("探针内容"), peer, session, "processor", 1000L)

        // rowidForMemorySync 走的是注入的 SupportSQLiteDatabase —— 能读到 SQLDelight 刚写的行，
        // 说明两者是同一库（若是另一条连接且未提交，这里会读不到）
        assertNotNull(h.fts.rowidForMemorySync(id.value))
        assertEquals("探针内容", h.fts.contentForMemorySync(id.value))
        h.close()
    }

    @Test
    fun messageStoreRoundTrip() = runTest {
        val h = fixture()
        h.messageStore.ensurePeer(peer, "测试用户", isSelf = false, now = 100L)
        val session = h.messageStore.createSession(peer, now = 100L)
        val msg = com.goto.memory.model.ChatMessage(
            id = com.goto.memory.model.MessageId("msg-1"),
            sessionId = session,
            peerId = peer,
            direction = "inbound",
            msgType = "text",
            content = "你好",
            ts = 200L,
        )
        h.messageStore.appendMessage(msg, rawJson = null)

        val loaded = h.messageStore.getSessionMessages(session)
        assertEquals(1, loaded.size)
        assertEquals("你好", loaded.single().content)
        // 游标幂等推进
        assertTrue(h.messageStore.advanceExtractionCursor(session, 200L, 300L))
        assertEquals(false, h.messageStore.advanceExtractionCursor(session, 150L, 400L), "旧游标不得回退")
        h.close()
    }

    // ---------- 维护与归档 ----------

    @Test
    fun archiveKeepsFtsButFiltersFromActiveList() = runTest {
        val h = fixture()
        h.messageStore.ensurePeer(peer, "测试用户", isSelf = false, now = 100L)
        val session = h.messageStore.createSession(peer, now = 100L)
        val id = h.memoryStore.createMemory(
            draft("用户收藏黑胶唱片", importance = 0.1f), peer, session, "processor", 1000L,
        )

        h.memoryStore.archiveMemory(id, changeNote = null, now = 2000L)

        assertEquals(MemoryStatus.ARCHIVED, h.memoryStore.getMemory(id)?.status)
        assertEquals(1L, h.fts.countFts(), "归档不删 FTS 词条")
        assertEquals(0, h.searchIndex.searchFts(peer, "收藏黑胶", limit = 10).size, "archived 不参与检索")
        h.close()
    }

    @Test
    fun conflictPairIsBidirectionalAndIdempotent() = runTest {
        val h = fixture()
        h.messageStore.ensurePeer(peer, "测试用户", isSelf = false, now = 100L)
        val session = h.messageStore.createSession(peer, now = 100L)
        val a = h.memoryStore.createMemory(draft("用户喜欢喝咖啡"), peer, session, "processor", 1000L)
        val b = h.memoryStore.createMemory(draft("用户从不喝咖啡"), peer, session, "processor", 1100L)

        h.memoryStore.markConflictPair(a, b, 1200L)
        h.memoryStore.markConflictPair(a, b, 1300L) // 幂等

        assertEquals(listOf(b.value), h.memoryStore.findConflictingIds(a).map { it.value })
        assertEquals(listOf(a.value), h.memoryStore.findConflictingIds(b).map { it.value })
        assertEquals(1, h.memoryStore.getMemoryEntities(a).size, "重复标注不得增行")
        h.close()
    }

    // ---------- 向量维度污染兜底 ----------

    /**
     * 混维脏数据必须让向量通道「安全降级」而不是算出无意义结果。
     *
     * 场景：换过嵌入模型（768 → 1024），旧行还在表里。此时若 `dim()` 随便取一行返回，
     * 查询向量与另一半行维度不符 → 距离计算要么抛异常要么给出垃圾排序，
     * 而检索**不会报错**，只会静默返回错误结果——这是最难发现的故障形态。
     *
     * 正确行为：识别到多种 dim → 视为不可用（`dim()` 返回 0，上层映射为 -1），
     * `knn` 返回空 → retriever 按 L1 降级（权重归一化到 FTS+时间+重要度）。
     *
     * 注意：必须**绕过 `upsert` 的维度守卫**直接写 SQL——正常的 upsert 会抛
     * `VectorDimMismatchException` 拦住第二条，那样就测不到 `dim()` 的兜底分支了。
     */
    @Test
    fun dimPollutionReturnsZeroAndDegradesGracefully() = runTest {
        val h = fixture()

        // 正常写入 2 维向量，确立初始维度
        h.searchIndex.upsertVector(MemoryId("clean"), peer, floatArrayOf(1f, 0f))
        assertEquals(2, h.searchIndex.vectorDim(), "污染前维度应为 2")

        // 绕过守卫，直接塞一条 3 维的脏行（模拟换模型后残留的旧数据）
        h.sqliteDb.execSQL(
            "INSERT OR REPLACE INTO memory_vec_blob(memory_id, peer_id, embedding, dim) VALUES (?, ?, ?, ?)",
            arrayOf<Any>("polluted", peer.value, ByteArray(12), 3),
        )

        // 前置断言：脏行确实写进去了（否则后面的断言测的是空气）
        h.sqliteDb.query("SELECT memory_id, dim FROM memory_vec_blob ORDER BY memory_id").use { c ->
            val rows = buildList {
                while (c.moveToNext()) add(c.getString(0) to c.getInt(1))
            }
            assertEquals(
                listOf("clean" to 2, "polluted" to 3),
                rows,
                "脏行必须真的插入（含 3 维），否则本测试无意义",
            )
        }

        // 1) 维度不再确定 → 返回不可用语义（SearchIndexStore 契约：不可用为 -1）
        assertEquals(
            -1,
            h.searchIndex.vectorDim(),
            "多种 dim 并存时 vectorDim 必须返回 -1（不可用），不能随便挑一行",
        )

        // 2) 后端本身没坏（表与扩展都在），只是数据脏 → vectorAvailable 仍为 true
        assertTrue(
            h.searchIndex.vectorAvailable,
            "数据污染不等于后端不可用：vectorAvailable 应保持 true",
        )

        // 3) 维度不确定时不得做 KNN（避免算出无意义的距离/排序）
        val hits = h.searchIndex.knn(peer, floatArrayOf(1f, 0f), k = 10)
        assertTrue(hits.isEmpty(), "维度污染时 knn 必须返回空，交由上层 L1 降级")

        // 4) FTS 通道不受影响（向量坏了不该连累全文检索）
        h.messageStore.ensurePeer(peer, "测试用户", isSelf = false, now = 100L)
        val session = h.messageStore.createSession(peer, now = 100L)
        h.memoryStore.createMemory(draft("用户对花生过敏"), peer, session, "processor", 1000L)
        val ftsHits = h.searchIndex.searchFts(peer, "花生过敏", limit = 10)
        assertEquals(1, ftsHits.size, "向量污染不得影响 FTS 通道")

        h.close()
    }
}
