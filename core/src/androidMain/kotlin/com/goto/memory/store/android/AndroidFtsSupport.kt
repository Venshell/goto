package com.goto.memory.store.android

import androidx.sqlite.db.SupportSQLiteDatabase
import co.touchlab.kermit.Logger
import com.goto.memory.store.ANDROID_DB_SINGLE_THREAD
import com.goto.memory.store.FtsQuery
import com.goto.memory.store.FtsSupport
import kotlinx.coroutines.withContext

private val log = Logger.withTag("memory")

/**
 * FTS5 external content 显式同步与查询（Android 实现）。
 *
 * 与 jvmMain `JdbcFtsSupport` 逐语句等价，唯一差异是 SQL 下发载体：
 * `Connection.prepareStatement(...)` → `SupportSQLiteDatabase.query(sql, args)` / `execSQL(sql, args)`。
 *
 * ## 双形态：FTS5 可用 / 不可用
 *
 * FTS5 是 SQLite 的**编译期选项**，并非所有 Android 都有。实测：
 * - Robolectric 的 SQLite（3.32 / 3.44）未编译 fts5；
 * - 真机 API 28（SQLite 3.22）框架 libsqlite.so 也没有 fts5（报 `no such module: fts5`）。
 *
 * 这不仅是检索问题——`memory_fts` 是虚拟表，若 fts5 缺失则**建库语句本身失败**，
 * 整个 schema 都创建不出来。因此 [AndroidDriverFactory] 会在建库前探测能力，
 * 不可用时把该表降级为普通表 `memory_fts(rowid, content)`（见 TrigramRewriteDriver 的重写）。
 *
 * 本类据 [ftsAvailable] 分支：
 * - **可用**：走真正的 FTS5（MATCH / bm25 / snippet / external content 三同步点）；
 * - **不可用**：维护普通表镜像（让 countFts 与漂移自检仍有意义），检索由
 *   [AndroidSearchStore] 一律走 LIKE 回退（`instr` 子串匹配）——这正是
 *   MEMORY-DESIGN §7 的底线下限：**检索能力降级，但记忆系统照常可用**。
 *
 * 关键约束（务必保持）：
 * 1. **必须传入驱动实际使用的那个 db 实例**。FTS 同步要求与记忆写入同事务
 *    （MEMORY-DESIGN §2.6）；若另开一个 open helper 拿到的是第二条连接，
 *    FTS 与 `db.transaction {}` 就不在同一事务里，回滚时 FTS 会留下孤儿词条。
 *    实例由 [AndroidDriverFactory] 直接持有并注入，见该文件注释。
 * 2. **[search] 收到的已是构造好的 MATCH 表达式，实现层不得二次 quote**
 *    （重复 quote 会变成 `""词组""` 导致永不命中——这个 bug 曾在 JVM 侧让 4 个测试失败）。
 *    表达式规则统一由 commonMain 的 [FtsQuery] 提供。
 * 3. **所有 Cursor 一律 `use {}` 关闭**。Android Cursor 不关会泄漏文件描述符与
 *    CursorWindow 内存，长跑必然崩溃（Kotlin 的 Cursor 不会自动关闭）。
 */
class AndroidFtsSupport(
    private val db: SupportSQLiteDatabase,
    /** true = 真 FTS5（MATCH/bm25/snippet）；false = 普通表镜像 + LIKE 检索。 */
    val ftsAvailable: Boolean = true,
) : FtsSupport {

    // ---------- 三同步点（事务内必须用 Sync 版） ----------

    override fun insertSync(rowid: Long, content: String) {
        val sql = if (ftsAvailable) {
            "INSERT INTO memory_fts(rowid, content) VALUES (?, ?)"
        } else {
            // 降级形态：普通表镜像（rowid 主键，幂等覆盖）
            "INSERT OR REPLACE INTO memory_fts(rowid, content) VALUES (?, ?)"
        }
        db.execSQL(sql, arrayOf<Any>(rowid, content))
    }

    /** external content 删除必须带旧值，否则索引残留（MEMORY-DESIGN §2.3）。 */
    override fun deleteSync(rowid: Long, oldContent: String) {
        if (ftsAvailable) {
            db.execSQL(
                "INSERT INTO memory_fts(memory_fts, rowid, content) VALUES ('delete', ?, ?)",
                arrayOf<Any>(rowid, oldContent),
            )
        } else {
            // 普通表直接按 rowid 删除（无需旧值）
            db.execSQL("DELETE FROM memory_fts WHERE rowid = ?", arrayOf<Any>(rowid))
        }
    }

    override fun editSync(rowid: Long, oldContent: String, newContent: String) {
        deleteSync(rowid, oldContent)
        insertSync(rowid, newContent)
    }

    override fun rowidForMemorySync(memoryId: String): Long? = singleLong(
        "SELECT rowid FROM memories WHERE id = ?",
        arrayOf(memoryId),
    )

    override fun contentForMemorySync(memoryId: String): String? = singleString(
        "SELECT content FROM memories WHERE id = ?",
        arrayOf(memoryId),
    )

    // ---------- 维护 ----------

    override suspend fun rebuild() = withContext(ANDROID_DB_SINGLE_THREAD) {
        if (ftsAvailable) {
            db.execSQL("INSERT INTO memory_fts(memory_fts) VALUES('rebuild')")
        } else {
            // 降级形态：普通表镜像按 memories 全量重建（保持 countFts 语义与漂移自检可用）
            db.execSQL("DELETE FROM memory_fts")
            db.execSQL("INSERT INTO memory_fts(rowid, content) SELECT rowid, content FROM memories")
        }
        Unit
    }

    // ---------- 检索 ----------

    /**
     * MATCH 查询（3+ 字符）。
     * bm25 取绝对值归一到 (0,1]（[FtsQuery.normalizeBm25]），排序在 SQL 侧完成
     * （`ORDER BY rank`，FTS5 中 bm25 越小越相关，升序即最相关在前）。
     *
     * fts5 不可用时本方法不该被调用（[AndroidSearchStore] 会直接走 LIKE），
     * 为防御仍返回空列表而非抛异常。
     */
    override suspend fun search(
        peerId: String,
        matchExpr: String,
        kind: String?,
        limit: Int,
    ): List<FtsSupport.FtsHit> = withContext(ANDROID_DB_SINGLE_THREAD) {
        if (!ftsAvailable) return@withContext emptyList()
        val sql = StringBuilder(
            "SELECT m.id, bm25(memory_fts) AS rank, snippet(memory_fts, 0, '[', ']', '…', 12) AS snip " +
                "FROM memory_fts JOIN memories m ON m.rowid = memory_fts.rowid " +
                "WHERE memory_fts MATCH ? AND m.status = 'active' AND m.peer_id = ?"
        )
        if (kind != null) sql.append(" AND m.kind = ?")
        sql.append(" ORDER BY rank LIMIT ?")

        val args = ArrayList<Any>(4)
        args.add(matchExpr)   // 已构造好的表达式，禁止二次 quote
        args.add(peerId)
        if (kind != null) args.add(kind)
        args.add(limit)

        db.query(sql.toString(), args.toTypedArray()).use { cursor ->
            buildList(cursor.getCount()) {
                while (cursor.moveToNext()) {
                    val memoryId = cursor.getString(0)
                    if (memoryId == null) continue
                    add(
                        FtsSupport.FtsHit(
                            memoryId = memoryId,
                            rank = FtsQuery.normalizeBm25(cursor.getDouble(1)),
                            snippet = cursor.getString(2) ?: "",
                        )
                    )
                }
            }
        }
    }

    /**
     * LIKE 回退（查询含 <3 字符词项）：按空白拆词，全部词项 instr 子串命中才返回
     * （AND 语义，与 MATCH 表达式一致）+ updated_at 降序 + 固定 rank 0.5。
     */
    override suspend fun searchLike(
        peerId: String,
        query: String,
        kind: String?,
        limit: Int,
    ): List<FtsSupport.FtsHit> = withContext(ANDROID_DB_SINGLE_THREAD) {
        val terms = FtsQuery.searchLikeTerms(query)
        if (terms.isEmpty()) return@withContext emptyList()

        val sql = StringBuilder(
            "SELECT m.id, 0.5 AS rank, substr(m.content, 1, 120) AS snip " +
                "FROM memories m WHERE m.status = 'active' AND m.peer_id = ?"
        )
        terms.forEach { _ -> sql.append(" AND instr(m.content, ?) > 0") }
        if (kind != null) sql.append(" AND m.kind = ?")
        sql.append(" ORDER BY m.updated_at DESC LIMIT ?")

        val args = ArrayList<Any>(terms.size + 3)
        args.add(peerId)
        args.addAll(terms)
        if (kind != null) args.add(kind)
        args.add(limit)

        db.query(sql.toString(), args.toTypedArray()).use { cursor ->
            buildList(cursor.getCount()) {
                while (cursor.moveToNext()) {
                    val memoryId = cursor.getString(0)
                    if (memoryId == null) continue
                    add(
                        FtsSupport.FtsHit(
                            memoryId = memoryId,
                            rank = cursor.getFloat(1),
                            snippet = cursor.getString(2) ?: "",
                        )
                    )
                }
            }
        }
    }

    override suspend fun countFts(): Long = withContext(ANDROID_DB_SINGLE_THREAD) {
        singleLong("SELECT count(*) FROM memory_fts", emptyArray()) ?: 0L
    }

    override suspend fun countMemories(): Long = withContext(ANDROID_DB_SINGLE_THREAD) {
        singleLong("SELECT count(*) FROM memories", emptyArray()) ?: 0L
    }

    // ---------- 内部（Cursor 一律 use 关闭） ----------

    private fun singleLong(sql: String, args: Array<Any>): Long? =
        db.query(sql, args).use { cursor ->
            if (cursor.moveToFirst()) cursor.getLong(0) else null
        }

    private fun singleString(sql: String, args: Array<Any>): String? =
        db.query(sql, args).use { cursor ->
            if (cursor.moveToFirst() && !cursor.isNull(0)) cursor.getString(0) else null
        }
}
