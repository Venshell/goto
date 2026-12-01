package com.goto.memory.store

import kotlinx.coroutines.withContext
import java.sql.Connection

/**
 * FTS5 external content 显式同步与查询（JVM 实现）。
 *
 * 三同步点（不用触发器）：① 插入；② 硬删（必须带旧值）；③ 编辑（先删旧值再写新值）。
 * status 变化（softDelete/supersede）不同步 FTS，检索侧按 status='active' 过滤。
 *
 * 全部语句经 JDBC PreparedStatement 手写——FTS5 特殊语法（'delete' 命令行、
 * MATCH/bm25/snippet/rebuild）无法经 SQLDelight 解析生成。共用 driver 缓存连接，
 * 因此与 SQLDelight 事务天然同事务。
 */
class JdbcFtsSupport(private val connection: Connection) : FtsSupport {

    override fun insertSync(rowid: Long, content: String) {
        connection.prepareStatement("INSERT INTO memory_fts(rowid, content) VALUES (?, ?)").use { ps ->
            ps.setLong(1, rowid)
            ps.setString(2, content)
            ps.executeUpdate()
        }
        Unit
    }

    /** external content 删除必须带旧值（否则索引残留）。 */
    override fun deleteSync(rowid: Long, oldContent: String) {
        connection.prepareStatement("INSERT INTO memory_fts(memory_fts, rowid, content) VALUES ('delete', ?, ?)").use { ps ->
            ps.setLong(1, rowid)
            ps.setString(2, oldContent)
            ps.executeUpdate()
        }
        Unit
    }

    /** 编辑 = delete 旧值 + insert 新值（调用方保证在记忆事务内配对执行）。 */
    override fun editSync(rowid: Long, oldContent: String, newContent: String) {
        deleteSync(rowid, oldContent)
        insertSync(rowid, newContent)
    }

    override suspend fun rebuild() = withContext(DB_SINGLE_THREAD) {
        connection.createStatement().use { st ->
            st.execute("INSERT INTO memory_fts(memory_fts) VALUES('rebuild')")
        }
        Unit
    }

    /**
     * MATCH 查询。
     *
     * @param matchExpr 已构造好的 FTS5 MATCH 表达式（调用方 buildMatchExpr 产出，
     *   形如 `"严重过敏"` 或 `"词一" AND "词二"`）。本方法**不再二次转义**——
     *   重复 quote 会变成 `""严重过敏""` 从而永不命中。
     */
    override suspend fun search(
        peerId: String,
        matchExpr: String,
        kind: String?,
        limit: Int,
    ): List<FtsSupport.FtsHit> = withContext(DB_SINGLE_THREAD) {
        val sql = StringBuilder(
            "SELECT m.id, bm25(memory_fts) AS rank, snippet(memory_fts, 0, '[', ']', '…', 12) AS snip " +
                "FROM memory_fts JOIN memories m ON m.rowid = memory_fts.rowid " +
                "WHERE memory_fts MATCH ? AND m.status = 'active' AND m.peer_id = ?"
        )
        if (kind != null) sql.append(" AND m.kind = ?")
        sql.append(" ORDER BY rank LIMIT ?")
        connection.prepareStatement(sql.toString()).use { ps ->
            var idx = 1
            ps.setString(idx++, matchExpr)
            ps.setString(idx++, peerId)
            if (kind != null) ps.setString(idx++, kind)
            ps.setInt(idx, limit)
            ps.executeQuery().use { rs ->
                val out = ArrayList<FtsSupport.FtsHit>()
                while (rs.next()) {
                    val bm25 = rs.getDouble(2)
                    val norm = (Math.abs(bm25) / (Math.abs(bm25) + 1.0)).toFloat()
                    out.add(FtsSupport.FtsHit(rs.getString(1), norm, rs.getString(3) ?: ""))
                }
                out
            }
        }
    }

    /**
     * LIKE 回退（查询含 <3 字符词项）：按空白拆词，全部词项 instr 子串命中才返回
     * （AND 语义，与 MATCH 表达式一致）+ updated_at 降序 + 固定 rank。
     */
    override suspend fun searchLike(
        peerId: String,
        query: String,
        kind: String?,
        limit: Int,
    ): List<FtsSupport.FtsHit> = withContext(DB_SINGLE_THREAD) {
        val terms = query.trim().split(Regex("\\s+")).filter { it.isNotBlank() }
        if (terms.isEmpty()) return@withContext emptyList()
        val sql = StringBuilder(
            "SELECT m.id, 0.5 AS rank, substr(m.content, 1, 120) AS snip " +
                "FROM memories m WHERE m.status = 'active' AND m.peer_id = ?"
        )
        terms.forEach { _ -> sql.append(" AND instr(m.content, ?) > 0") }
        if (kind != null) sql.append(" AND m.kind = ?")
        sql.append(" ORDER BY m.updated_at DESC LIMIT ?")
        connection.prepareStatement(sql.toString()).use { ps ->
            var idx = 1
            ps.setString(idx++, peerId)
            terms.forEach { ps.setString(idx++, it) }
            if (kind != null) ps.setString(idx++, kind)
            ps.setInt(idx, limit)
            ps.executeQuery().use { rs ->
                val out = ArrayList<FtsSupport.FtsHit>()
                while (rs.next()) {
                    out.add(FtsSupport.FtsHit(rs.getString(1), rs.getFloat(2), rs.getString(3) ?: ""))
                }
                out
            }
        }
    }

    override suspend fun countFts(): Long = withContext(DB_SINGLE_THREAD) {
        connection.createStatement().use { st ->
            st.executeQuery("SELECT count(*) FROM memory_fts").use { rs -> rs.next(); rs.getLong(1) }
        }
    }

    override suspend fun countMemories(): Long = withContext(DB_SINGLE_THREAD) {
        connection.createStatement().use { st ->
            st.executeQuery("SELECT count(*) FROM memories").use { rs -> rs.next(); rs.getLong(1) }
        }
    }

    override fun rowidForMemorySync(memoryId: String): Long? =
        connection.prepareStatement("SELECT rowid FROM memories WHERE id = ?").use { ps ->
            ps.setString(1, memoryId)
            ps.executeQuery().use { rs -> if (rs.next()) rs.getLong(1) else null }
        }

    override fun contentForMemorySync(memoryId: String): String? =
        connection.prepareStatement("SELECT content FROM memories WHERE id = ?").use { ps ->
            ps.setString(1, memoryId)
            ps.executeQuery().use { rs -> if (rs.next()) rs.getString(1) else null }
        }

    companion object {
        /** trigram 分词下限：<3 字符 MATCH 不命中，需回退 LIKE。 */
        private const val TRIGRAM_MIN = 3

        /**
         * 查询串 → FTS5 MATCH 表达式：按空白拆词、双引号包裹（转义内部引号）后以空格连接
         * （FTS5 隐式 AND）。trigram 下短语按子串匹配，无需额外分词。
         */
        fun toMatchExpr(query: String): String {
            val terms = query.trim().split(Regex("\\s+")).filter { it.isNotBlank() }
            if (terms.isEmpty()) return "\"\""
            return terms.joinToString(" ") { term ->
                "\"" + term.replace("\"", "\"\"") + "\""
            }
        }

        /** 是否应回退 LIKE（任一词项短于 trigram 下限）。 */
        fun needsLikeFallback(query: String): Boolean {
            val terms = query.trim().split(Regex("\\s+")).filter { it.isNotBlank() }
            if (terms.isEmpty()) return true
            return terms.any { it.length < TRIGRAM_MIN }
        }
    }
}
