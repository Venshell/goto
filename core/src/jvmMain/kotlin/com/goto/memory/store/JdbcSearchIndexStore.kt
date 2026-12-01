package com.goto.memory.store

import co.touchlab.kermit.Logger
import com.goto.memory.db.AppDatabase
import com.goto.memory.model.CorePeerId
import com.goto.memory.model.MemoryId
import com.goto.memory.model.MemoryKind
import com.goto.memory.store.ports.SearchIndexStore
import com.goto.memory.store.DB_SINGLE_THREAD
import kotlinx.coroutines.withContext

private val log = Logger.withTag("memory")

/**
 * SearchIndexStore JVM 实现：FTS5 全文 + sqlite-vec 向量（MEMORY-DESIGN §2.3/§2.4，§4）。
 *
 * FTS 查询语义：
 * - 查询串拆词 + 双引号转义 → FTS5 MATCH 表达式（短语按 trigram 子串匹配）；
 * - bm25 归一：`|x| / (|x| + 1)` ∈ (0,1]（bm25 越负匹配越好，取绝对值单调映射）；
 * - <3 字符（trigram 下限）自动回退 LIKE（instr 子串匹配，updated_at 降序，固定 rank 0.5）；
 * - 一律 JOIN memories 过滤 status='active'（软删/supersede 不同步 FTS，检索侧过滤）。
 *
 * 向量通道（§2.4 双形态）：
 * - text_pk 后端：`WHERE peer_id = ? AND embedding MATCH ? AND k = ?`（peer 分区隔离）；
 * - rowid 后端（旧版 sqlite-vec）：KNN 后按 peer 过滤（over-fetch ×3 再裁剪）；
 * - vec 不可用：knn 恒空、upsert/delete 忽略（FTS-only 降级，L2 梯级）。
 */
class JdbcSearchIndexStore(
    private val db: AppDatabase,
    private val connection: java.sql.Connection,
    private val fts: FtsSupport,
) : SearchIndexStore {
    /** vec 可用性与后端形态由 DriverFactory 在启动时写入 schema_meta。 */
    private val vecBackend: String? by lazy {
        db.schema_metaQueries.selectMeta("vec_backend").executeAsOneOrNull()?.value_
    }
    override val vectorAvailable: Boolean by lazy { vecBackend != null }

    @Volatile
    private var lastWasFallback: Boolean = false

    override suspend fun lastFtsQueryWasFallback(): Boolean = lastWasFallback

    // ---------- FTS 全文通道 ----------

    override suspend fun searchFts(
        peerId: CorePeerId,
        query: String,
        kind: MemoryKind?,
        limit: Int,
    ): List<SearchIndexStore.FtsHit> = withContext(DB_SINGLE_THREAD) {
        val cleaned = query.trim()
        if (cleaned.isEmpty()) {
            lastWasFallback = false
            return@withContext emptyList()
        }
        // trigram 下限：查询词项按空白拆分后全部 <3 字符 → LIKE 回退（§2.3 短查询回退）
        val effectiveLen = cleaned.codePointCount(0, cleaned.length)
        val longestTerm = cleaned.split(Regex("\\s+"))
            .filter { it.isNotBlank() }
            .maxOfOrNull { it.codePointCount(0, it.length) } ?: 0
        if (effectiveLen < 3 || longestTerm < 3) {
            lastWasFallback = true
            return@withContext fts.searchLike(connection, cleaned, peerId.value, kind?.dbName(), limit)
                .map { SearchIndexStore.FtsHit(MemoryId(it.id), it.rank.toFloat(), it.snippet) }
        }
        lastWasFallback = false
        val matchExpr = buildMatchExpr(cleaned)
        if (matchExpr == null) {
            return@withContext fts.searchLike(connection, cleaned, peerId.value, kind?.dbName(), limit)
                .map { SearchIndexStore.FtsHit(MemoryId(it.id), it.rank.toFloat(), it.snippet) }
        }
        try {
            fts.search(connection, matchExpr, peerId.value, kind?.dbName(), limit)
                .map { SearchIndexStore.FtsHit(MemoryId(it.id), normalizeBm25(it.rank), it.snippet) }
        } catch (t: Throwable) {
            // MATCH 表达式仍可能被拒（畸形输入兜底）→ LIKE 回退
            log.w { "FTS MATCH failed (${t.message}); falling back to LIKE" }
            lastWasFallback = true
            fts.searchLike(connection, cleaned, peerId.value, kind?.dbName(), limit)
                .map { SearchIndexStore.FtsHit(MemoryId(it.id), it.rank.toFloat(), it.snippet) }
        }
    }

    // ---------- 向量通道 ----------

    override suspend fun knn(peerId: CorePeerId, queryEmbedding: FloatArray, k: Int): List<SearchIndexStore.VecHit> =
        withContext(DB_SINGLE_THREAD) {
            val backend = vecBackend ?: return@withContext emptyList()
            if (queryEmbedding.isEmpty()) return@withContext emptyList()
            try {
                when (backend) {
                    "text_pk" -> knnTextPk(peerId, queryEmbedding, k)
                    "rowid" -> knnRowid(peerId, queryEmbedding, k)
                    else -> emptyList() // dim_mismatch 等：拒绝向量读写（§2.4）
                }
            } catch (t: Throwable) {
                log.w { "vec knn failed (${t.message}); treat as no vector channel" }
                emptyList()
            }
        }

    /** text_pk 形态：peer 分区键直接过滤（Q1 多 peer 互不串扰）。 */
    private fun knnTextPk(peerId: CorePeerId, queryEmbedding: FloatArray, k: Int): List<SearchIndexStore.VecHit> {
        connection.prepareStatement(
            "SELECT memory_id, distance FROM memory_vec WHERE peer_id = ? AND embedding MATCH ? AND k = ?"
        ).use { ps ->
            ps.setString(1, peerId.value)
            setFloatArray(ps, 2, queryEmbedding)
            ps.setInt(3, k)
            ps.executeQuery().use { rs ->
                val out = ArrayList<SearchIndexStore.VecHit>()
                while (rs.next()) {
                    out.add(SearchIndexStore.VecHit(MemoryId(rs.getString(1)), rs.getDouble(2).toFloat()))
                }
                return out
            }
        }
    }

    /** rowid 形态（旧版 sqlite-vec）：无分区键 → over-fetch ×3 再按 peer 过滤（§2.4）。 */
    private fun knnRowid(peerId: CorePeerId, queryEmbedding: FloatArray, k: Int): List<SearchIndexStore.VecHit> {
        val overFetch = k * 3
        connection.prepareStatement(
            "SELECT v.memory_id, v.distance FROM memory_vec v " +
                "JOIN memory_vec_map map ON map.rowid_ = v.rowid " +
                "WHERE v.embedding MATCH ? AND v.k = ?"
        ).use { ps ->
            setFloatArray(ps, 1, queryEmbedding)
            ps.setInt(2, overFetch)
            ps.executeQuery().use { rs ->
                val out = ArrayList<SearchIndexStore.VecHit>()
                while (rs.next() && out.size < k) {
                    val memoryId = rs.getString(1)
                    val peer = peerOf(memoryId) ?: continue
                    if (peer != peerId.value) continue
                    out.add(SearchIndexStore.VecHit(MemoryId(memoryId), rs.getDouble(2).toFloat()))
                }
                return out
            }
        }
    }

    /** rowid 形态的 memory_id 反查 peer（memories 主表过滤）。 */
    private fun peerOf(memoryId: String): String? =
        connection.prepareStatement("SELECT peer_id FROM memories WHERE id = ?").use { ps ->
            ps.setString(1, memoryId)
            ps.executeQuery().use { rs -> if (rs.next()) rs.getString(1) else null }
        }

    override suspend fun upsertVector(memoryId: MemoryId, peerId: CorePeerId, embedding: FloatArray) {
        val backend = vecBackend ?: return
        val dim = db.schema_metaQueries.selectMeta("embedding_dim").executeAsOneOrNull()?.value_?.toIntOrNull()
        if (dim != null && embedding.size != dim) {
            log.w { "vec dim mismatch (${embedding.size} != $dim); skip upsert" }
            return
        }
        try {
            when (backend) {
                "text_pk" -> connection.prepareStatement(
                    "INSERT OR REPLACE INTO memory_vec(memory_id, peer_id, embedding) VALUES (?, ?, ?)"
                ).use { ps ->
                    ps.setString(1, memoryId.value)
                    ps.setString(2, peerId.value)
                    setFloatArray(ps, 3, embedding)
                    ps.executeUpdate()
                }
                "rowid" -> {
                    // 辅助映射 + 主表两写（尽力而为；不在记忆事务内）。
                    // map rowid 直接复用 memories 表的 rowid——同一记忆一一对应，无碰撞风险。
                    val memRowid = fts.rowidForMemory(connection, memoryId.value)
                        ?: run {
                            log.w { "vec upsert: memory ${memoryId.value} not found; skipped" }
                            return
                        }
                    connection.prepareStatement(
                        "INSERT OR REPLACE INTO memory_vec_map(rowid_, memory_id, peer_id) VALUES (?, ?, ?)"
                    ).use { ps ->
                        ps.setLong(1, memRowid)
                        ps.setString(2, memoryId.value)
                        ps.setString(3, peerId.value)
                        ps.executeUpdate()
                    }
                    connection.prepareStatement(
                        "INSERT OR REPLACE INTO memory_vec(rowid, embedding) VALUES (?, ?)"
                    ).use { ps ->
                        ps.setLong(1, memRowid)
                        setFloatArray(ps, 2, embedding)
                        ps.executeUpdate()
                    }
                }
            }
        } catch (t: Throwable) {
            // 记忆写入永不因向量失败而失败（§7）；检索自动处于 FTS-only
            log.w { "vec upsert failed (${t.message}); ignored" }
        }
    }

    override suspend fun deleteVector(memoryId: MemoryId) {
        val backend = vecBackend ?: return
        try {
            when (backend) {
                "text_pk" -> connection.prepareStatement("DELETE FROM memory_vec WHERE memory_id = ?").use { ps ->
                    ps.setString(1, memoryId.value)
                    ps.executeUpdate()
                }
                "rowid" -> {
                    val mapRowid = connection.prepareStatement("SELECT rowid_ FROM memory_vec_map WHERE memory_id = ?").use { ps ->
                        ps.setString(1, memoryId.value)
                        ps.executeQuery().use { rs -> if (rs.next()) rs.getLong(1) else null }
                    } ?: return
                    connection.prepareStatement("DELETE FROM memory_vec WHERE rowid = ?").use { ps ->
                        ps.setLong(1, mapRowid)
                        ps.executeUpdate()
                    }
                    connection.prepareStatement("DELETE FROM memory_vec_map WHERE memory_id = ?").use { ps ->
                        ps.setString(1, memoryId.value)
                        ps.executeUpdate()
                    }
                }
            }
        } catch (t: Throwable) {
            log.w { "vec delete failed (${t.message}); ignored" }
        }
    }

    override suspend fun vectorDim(): Int =
        db.schema_metaQueries.selectMeta("embedding_dim").executeAsOneOrNull()?.value_?.toIntOrNull() ?: -1

    // ---------- 一致性维护 ----------

    override suspend fun rebuildFts() = withContext(DB_SINGLE_THREAD) {
        fts.rebuild(connection)
    }

    // ---------- 内部 ----------

    /**
     * 构造 FTS5 MATCH 表达式：按空白拆词，每词加双引号短语（trigram 下即子串匹配），
     * 词间 AND。trigram 最小单元是 3 字符——<3 字符词项永不命中，直接丢弃
     * （若全部词项都 <3 字符返回 null，调用方走 LIKE 回退）。
     */
    internal fun buildMatchExpr(query: String): String? {
        val terms = query.trim().split(Regex("\\s+"))
            .filter { it.isNotBlank() && it.codePointCount(0, it.length) >= 3 }
        if (terms.isEmpty()) return null
        return terms.joinToString(" AND ") { term ->
            "\"" + term.replace("\"", "\"\"") + "\""
        }
    }

    /** §4 bm25 归一：bm25 越负匹配越好 → |x|/(|x|+1) 单调映射到 (0,1]。 */
    internal fun normalizeBm25(bm25: Double): Float {
        val abs = kotlin.math.abs(bm25)
        return (abs / (abs + 1.0)).toFloat()
    }

    private fun setFloatArray(ps: java.sql.PreparedStatement, idx: Int, arr: FloatArray) {
        // sqlite-vec 接受 little-endian float32 blob
        val buf = java.nio.ByteBuffer.allocate(arr.size * 4).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        arr.forEach { buf.putFloat(it) }
        ps.setBytes(idx, buf.array())
    }
}
