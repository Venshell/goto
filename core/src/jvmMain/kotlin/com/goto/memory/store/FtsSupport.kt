package com.goto.memory.store

import java.sql.Connection

/**
 * FTS5 external content 显式同步与查询支撑（MEMORY-DESIGN §2.3）。
 *
 * 三同步点（不用触发器）：
 * ① 插入 [insert]（与记忆写入同事务）；② 硬删 [delete]（必须带旧值）；
 * ③ 编辑 [edit]（先删旧值再写新值，两语句配对）。status 变化不同步 FTS。
 *
 * 全部语句经 JDBC PreparedStatement 手写执行——FTS5 特殊语法（'delete' 命令行、
 * MATCH/bm25/snippet/rebuild）无法经 SQLDelight 解析生成。所有语句共用 driver 缓存连接，
 * 因此与 SQLDelight 事务天然同事务。
 */
class FtsSupport {

    fun insert(connection: Connection, rowid: Long, content: String) {
        connection.prepareStatement("INSERT INTO memory_fts(rowid, content) VALUES (?, ?)").use { ps ->
            ps.setLong(1, rowid)
            ps.setString(2, content)
            ps.executeUpdate()
        }
    }

    /** external content 删除必须带旧值（否则索引残留）。 */
    fun delete(connection: Connection, rowid: Long, oldContent: String) {
        connection.prepareStatement("INSERT INTO memory_fts(memory_fts, rowid, content) VALUES ('delete', ?, ?)").use { ps ->
            ps.setLong(1, rowid)
            ps.setString(2, oldContent)
            ps.executeUpdate()
        }
    }

    /** 编辑 = delete 旧值 + insert 新值（调用方保证在记忆事务内配对执行）。 */
    fun edit(connection: Connection, rowid: Long, oldContent: String, newContent: String) {
        delete(connection, rowid, oldContent)
        insert(connection, rowid, newContent)
    }

    fun rebuild(connection: Connection) {
        connection.createStatement().use { st ->
            st.execute("INSERT INTO memory_fts(memory_fts) VALUES('rebuild')")
        }
    }

    /** MATCH 查询（3+ 字符）；返回 rowid 与 bm25（越负越好）。 */
    fun search(
        connection: Connection,
        matchExpr: String,
        peerId: String,
        kind: String?,
        limit: Int,
    ): List<FtsRow> {
        val sql = StringBuilder(
            "SELECT m.id, bm25(memory_fts) AS rank, snippet(memory_fts, 0, '[', ']', '…', 12) AS snip " +
                "FROM memory_fts JOIN memories m ON m.rowid = memory_fts.rowid " +
                "WHERE memory_fts MATCH ? AND m.status = 'active' AND m.peer_id = ?"
        )
        if (kind != null) sql.append(" AND m.kind = ?")
        sql.append(" ORDER BY rank LIMIT ?")
        return connection.prepareStatement(sql.toString()).use { ps ->
            var idx = 1
            ps.setString(idx++, matchExpr)
            ps.setString(idx++, peerId)
            if (kind != null) ps.setString(idx++, kind)
            ps.setInt(idx, limit)
            ps.executeQuery().use { rs ->
                val out = ArrayList<FtsRow>()
                while (rs.next()) {
                    out.add(FtsRow(id = rs.getString(1), rank = rs.getDouble(2), snippet = rs.getString(3) ?: ""))
                }
                out
            }
        }
    }

    /**
     * LIKE 回退（查询含 <3 字符词项）：按空白拆词，全部词项 instr 子串命中才返回（AND 语义，
     * 与 MATCH 表达式一致）+ updated_at 降序 + 固定 rank。
     */
    fun searchLike(
        connection: Connection,
        needle: String,
        peerId: String,
        kind: String?,
        limit: Int,
    ): List<FtsRow> {
        val terms = needle.trim().split(Regex("\\s+")).filter { it.isNotBlank() }
        val sql = StringBuilder(
            "SELECT m.id, 0.5 AS rank, substr(m.content, 1, 120) AS snip " +
                "FROM memories m WHERE m.status = 'active' AND m.peer_id = ?"
        )
        terms.forEach { _ -> sql.append(" AND instr(m.content, ?) > 0") }
        if (kind != null) sql.append(" AND m.kind = ?")
        sql.append(" ORDER BY m.updated_at DESC LIMIT ?")
        return connection.prepareStatement(sql.toString()).use { ps ->
            var idx = 1
            ps.setString(idx++, peerId)
            terms.forEach { ps.setString(idx++, it) }
            if (kind != null) ps.setString(idx++, kind)
            ps.setInt(idx, limit)
            ps.executeQuery().use { rs ->
                val out = ArrayList<FtsRow>()
                while (rs.next()) {
                    out.add(FtsRow(id = rs.getString(1), rank = rs.getDouble(2), snippet = rs.getString(3) ?: ""))
                }
                out
            }
        }
    }

    fun countFts(connection: Connection): Long =
        connection.createStatement().use { st ->
            st.executeQuery("SELECT count(*) FROM memory_fts").use { rs -> rs.next(); rs.getLong(1) }
        }

    fun countMemories(connection: Connection): Long =
        connection.createStatement().use { st ->
            st.executeQuery("SELECT count(*) FROM memories").use { rs -> rs.next(); rs.getLong(1) }
        }

    /** FTS↔memories rowid 关联（同步点取旧值/取 rowid 用）。 */
    fun rowidForMemory(connection: Connection, memoryId: String): Long? =
        connection.prepareStatement("SELECT rowid FROM memories WHERE id = ?").use { ps ->
            ps.setString(1, memoryId)
            ps.executeQuery().use { rs -> if (rs.next()) rs.getLong(1) else null }
        }

    fun contentForMemory(connection: Connection, memoryId: String): String? =
        connection.prepareStatement("SELECT content FROM memories WHERE id = ?").use { ps ->
            ps.setString(1, memoryId)
            ps.executeQuery().use { rs -> if (rs.next()) rs.getString(1) else null }
        }

    data class FtsRow(val id: String, val rank: Double, val snippet: String)
}
