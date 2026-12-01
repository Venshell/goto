package com.goto.memory.store.android

import android.content.Context
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.goto.memory.model.Confidence
import com.goto.memory.model.CorePeerId
import com.goto.memory.model.MemoryDraft
import com.goto.memory.model.MemoryKind
import com.goto.memory.store.AndroidDriverFactory
import kotlinx.coroutines.test.runTest
import org.junit.Test
import org.junit.runner.RunWith
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * 真实 Android（真机/模拟器）上的存储层验证。
 *
 * 为什么必须跑在设备上：FTS5 是 SQLite 的**编译期选项**，是否可用取决于框架自带的
 * `libsqlite.so`。以下两处都不能代替：
 * - Robolectric 的 SQLite（3.32/3.44）**未编译 fts5**，只有 fts1–4；
 * - 系统的 `sqlite3` 命令行工具也是另一套构建（同样无 fts5）。
 *
 * 只有应用进程里 `SQLiteDatabase` 用的那份 libsqlite 才是真正会在手机上执行的实现。
 * 本测试用它跑完整装配 + FTS 三同步点 + 向量通道，回答「手机端到底能不能本地跑记忆引擎」。
 *
 * 运行：`gradle :core:connectedDebugAndroidTest`（需连接设备/模拟器）
 */
@RunWith(AndroidJUnit4::class)
class AndroidDeviceStoreTest {

    private val peer = CorePeerId("wx-user-device")

    private fun context(): Context = InstrumentationRegistry.getInstrumentation().targetContext

    private fun fixture(): AndroidDriverFactory.Handles {
        val ctx = context()
        val name = "device-${System.nanoTime()}.db"
        ctx.deleteDatabase(name)
        return AndroidDriverFactory(ctx).createHandles(name)
    }

    private fun draft(content: String, kind: MemoryKind = MemoryKind.SEMANTIC) = MemoryDraft(
        content = content,
        kind = kind,
        confidence = Confidence.USER_STATED,
        importance = 0.7f,
        tags = listOf("设备测试"),
        sourceMessageIds = emptyList(),
        draftReason = "设备测试",
    )

    /** 记录本机实际的 FTS 能力，作为「降级是否发生」的事实依据。 */
    @Test
    fun reportSqliteFtsCapabilities() {
        val ctx = context()
        val version = android.database.sqlite.SQLiteDatabase
            .openOrCreateDatabase(ctx.cacheDir.resolve("cap.db"), null)
            .use { db ->
                db.rawQuery("SELECT sqlite_version()", null).use { c ->
                    c.moveToFirst(); c.getString(0)
                }
            }
        val fts5 = runCatching {
            android.database.sqlite.SQLiteDatabase
                .openOrCreateDatabase(ctx.cacheDir.resolve("cap2.db"), null)
                .use { db -> db.execSQL("CREATE VIRTUAL TABLE p USING fts5(c)") }
        }
        val trigram = runCatching {
            android.database.sqlite.SQLiteDatabase
                .openOrCreateDatabase(ctx.cacheDir.resolve("cap3.db"), null)
                .use { db -> db.execSQL("CREATE VIRTUAL TABLE p USING fts5(c, tokenize='trigram')") }
        }
        println(
            "=== DEVICE SQLITE: version=$version " +
                "fts5=${fts5.isSuccess || fts5.exceptionOrNull()?.message?.contains("already exists") == true} " +
                "trigram=${trigram.isSuccess} " +
                "fts5Err=${fts5.exceptionOrNull()?.message} " +
                "trigramErr=${trigram.exceptionOrNull()?.message}",
        )
    }

    /** 完整装配 + 建库迁移能跑通（Schema v4 含 memory_vec_blob）。 */
    @Test
    fun factoryAssemblesAndCreatesSchema() = runTest {
        val h = fixture()
        // 维度与向量形态已落 schema_meta
        assertEquals("blob_table", h.runtimeMeta.get("vec_backend"))
        // 向量通道恒可用（纯 Kotlin，不依赖扩展）
        assertTrue(h.searchIndex.vectorAvailable)
        h.close()
    }

    /** FTS 三同步点 + 中文检索（trigram 不可用时自动降级 unicode61 并走 LIKE 回退）。 */
    @Test
    fun ftsSyncPointsWorkOnDevice() = runTest {
        val h = fixture()
        h.messageStore.ensurePeer(peer, "设备用户", isSelf = false, now = 100L)
        val session = h.messageStore.createSession(peer, now = 100L)

        val id = h.memoryStore.createMemory(draft("用户对花生严重过敏"), peer, session, "processor", 1000L)
        // 命中：trigram 下子串命中；unicode61 下降级由 LIKE 回退兜底
        assertTrue(
            h.searchIndex.searchFts(peer, "严重过敏", limit = 10).isNotEmpty(),
            "插入同步点后应可检索（含 trigram→unicode61 降级路径）",
        )

        // 编辑同步点：新内容可检索
        h.memoryStore.editMemoryContent(id, "用户改吃坚果了", "user", "updated", null, 1100L)
        assertTrue(
            h.searchIndex.searchFts(peer, "改吃坚果", limit = 10).isNotEmpty(),
            "编辑同步点后新内容应可检索",
        )

        // 硬删同步点：词条清除
        h.memoryStore.hardDelete(id)
        assertEquals(0L, h.fts.countFts(), "硬删后 FTS 应为空")
        h.close()
    }

    /** 事务原子性：回滚时 FTS 与记忆行一并回滚（验证同连接）。 */
    @Test
    fun transactionRollbackAlsoRollsBackFtsOnDevice() = runTest {
        val h = fixture()
        h.messageStore.ensurePeer(peer, "设备用户", isSelf = false, now = 100L)
        val session = h.messageStore.createSession(peer, now = 100L)

        val thrown = runCatching {
            h.database.transaction {
                h.database.memoriesQueries.insertMemory(
                    id = "rb-probe",
                    peer_id = peer.value,
                    kind = "semantic",
                    content = "应当被回滚的内容",
                    confidence = "user_stated",
                    importance = 0.5,
                    created_at = 1000L,
                    updated_at = 1000L,
                    source_session = session.value,
                )
                h.fts.insertSync(h.fts.rowidForMemorySync("rb-probe")!!, "应当被回滚的内容")
                throw IllegalStateException("force rollback")
            }
        }.exceptionOrNull()

        assertTrue(thrown is IllegalStateException)
        assertEquals(0L, h.fts.countMemories(), "回滚后 memories 不得残留")
        assertEquals(0L, h.fts.countFts(), "回滚后 FTS 不得残留（证明与事务同连接）")
        h.close()
    }

    /** 纯 Kotlin 向量通道在真机上可用且排序正确。 */
    @Test
    fun vectorChannelWorksOnDevice() = runTest {
        val h = fixture()
        val a = com.goto.memory.model.MemoryId("dev-a")
        val b = com.goto.memory.model.MemoryId("dev-b")
        h.searchIndex.upsertVector(a, peer, floatArrayOf(1f, 0f))
        h.searchIndex.upsertVector(b, peer, floatArrayOf(0f, 1f))

        val hits = h.searchIndex.knn(peer, floatArrayOf(1f, 0f), k = 2)
        assertEquals(listOf(a, b), hits.map { it.memoryId })
        assertEquals(0f, hits.first().distance, 1e-5f)
        assertEquals(2, h.searchIndex.vectorDim())
        h.close()
    }
}
