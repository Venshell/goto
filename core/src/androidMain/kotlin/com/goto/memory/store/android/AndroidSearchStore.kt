package com.goto.memory.store.android

import co.touchlab.kermit.Logger
import com.goto.memory.db.AppDatabase
import com.goto.memory.model.CorePeerId
import com.goto.memory.model.MemoryId
import com.goto.memory.model.MemoryKind
import com.goto.memory.store.ANDROID_DB_SINGLE_THREAD
import com.goto.memory.store.FtsQuery
import com.goto.memory.store.FtsSupport
import com.goto.memory.store.dbName
import com.goto.memory.store.ports.SearchIndexStore
import com.goto.memory.vector.BlobTableVectorStore
import com.goto.memory.vector.CosineKernel
import com.goto.memory.vector.VectorIndex
import kotlinx.coroutines.withContext

private val log = Logger.withTag("memory")

/**
 * SearchIndexStore 的 Android 实现：FTS5 全文 + **纯 Kotlin 暴力余弦**向量。
 *
 * 这是「手机端能本地跑记忆引擎」的关键：JVM 版依赖 sqlite-vec 原生扩展
 * （Windows `vec0.dll` / Android 需自编译 `.so`），Android 上加载不了，只能 FTS-only。
 * 本实现改用 [BlobTableVectorStore]（普通表 + BLOB）+ [VectorIndex]（进程内扫描），
 * 因此 **[vectorAvailable] 恒为 true**——纯 Kotlin，不依赖任何原生库。
 *
 * 降级语义仍保留（MEMORY-DESIGN §7.2）：向量通道任何失败都只返回空列表，
 * 由上层把 s_sem 置 0、其余权重归一化，绝不抛异常打断对话。
 *
 * FTS 查询语义与 JVM 版一致，规则共用 commonMain 的 [FtsQuery]：
 * - 拆词 + 双引号 → MATCH 表达式（trigram 子串匹配）；
 * - <3 字符回退 LIKE（固定 rank 0.5）；
 * - 一律按 status='active' 过滤（软删/supersede 不同步 FTS，检索侧过滤）。
 */
class AndroidSearchStore(
    private val db: AppDatabase,
    private val fts: FtsSupport,
    /** false = 本机 SQLite 无 fts5，全文通道一律走 LIKE 子串匹配（§7.2 降级下限）。 */
    private val ftsAvailable: Boolean = true,
    private val vectors: VectorIndex = VectorIndex(BlobTableVectorStore(db, ANDROID_DB_SINGLE_THREAD), CosineKernel),
) : SearchIndexStore {

    /** 纯 Kotlin 向量通道恒可用（无原生扩展依赖）。 */
    override val vectorAvailable: Boolean = true

    @Volatile
    private var lastWasFallback: Boolean = false

    override suspend fun lastFtsQueryWasFallback(): Boolean = lastWasFallback

    // ---------- FTS 全文通道 ----------

    override suspend fun searchFts(
        peerId: CorePeerId,
        query: String,
        kind: MemoryKind?,
        limit: Int,
    ): List<SearchIndexStore.FtsHit> = withContext(ANDROID_DB_SINGLE_THREAD) {
        val cleaned = query.trim()
        if (cleaned.isEmpty()) {
            lastWasFallback = false
            return@withContext emptyList()
        }
        // 无 fts5：全文通道只能 LIKE（instr 子串），没有 MATCH 可用
        if (!ftsAvailable) {
            lastWasFallback = true
            return@withContext fts.searchLike(peerId.value, cleaned, kind?.dbName(), limit)
                .map { SearchIndexStore.FtsHit(MemoryId(it.memoryId), it.rank, it.snippet) }
        }
        // trigram 下限：整体或最长词项 <3 字符 → LIKE 回退（§2.3 短查询回退）
        if (FtsQuery.needsLikeFallback(cleaned)) {
            lastWasFallback = true
            return@withContext fts.searchLike(peerId.value, cleaned, kind?.dbName(), limit)
                .map { SearchIndexStore.FtsHit(MemoryId(it.memoryId), it.rank, it.snippet) }
        }
        val matchExpr = FtsQuery.buildMatchExpr(cleaned)
        if (matchExpr == null) {
            lastWasFallback = true
            return@withContext fts.searchLike(peerId.value, cleaned, kind?.dbName(), limit)
                .map { SearchIndexStore.FtsHit(MemoryId(it.memoryId), it.rank, it.snippet) }
        }
        lastWasFallback = false
        try {
            fts.search(peerId.value, matchExpr, kind?.dbName(), limit)
                .map { SearchIndexStore.FtsHit(MemoryId(it.memoryId), it.rank, it.snippet) }
        } catch (t: Throwable) {
            // MATCH 表达式仍可能被拒（畸形输入兜底）→ LIKE 回退
            log.w { "FTS MATCH failed (${t.message}); falling back to LIKE" }
            lastWasFallback = true
            fts.searchLike(peerId.value, cleaned, kind?.dbName(), limit)
                .map { SearchIndexStore.FtsHit(MemoryId(it.memoryId), it.rank, it.snippet) }
        }
    }

    // ---------- 向量通道（纯 Kotlin 暴力余弦） ----------

    override suspend fun knn(peerId: CorePeerId, queryEmbedding: FloatArray, k: Int): List<SearchIndexStore.VecHit> =
        withContext(ANDROID_DB_SINGLE_THREAD) {
            if (queryEmbedding.isEmpty()) return@withContext emptyList()
            // VectorIndex 内部已吞掉所有失败并返回空列表（L1 降级），此处无需再包 try
            vectors.knn(peerId, queryEmbedding, k)
                .map { SearchIndexStore.VecHit(it.memoryId, it.distance) }
        }

    /**
     * 向量写入（异步补嵌路径，不在记忆事务内）。幂等（INSERT OR REPLACE）。
     * 维度不符时 [VectorIndex] 拒绝并告警——静默混入会让后续检索结果全部不可信。
     */
    override suspend fun upsertVector(memoryId: MemoryId, peerId: CorePeerId, embedding: FloatArray) {
        vectors.upsert(memoryId, peerId, embedding)
    }

    override suspend fun deleteVector(memoryId: MemoryId) {
        vectors.delete(memoryId)
    }

    /** 向量维度：库内无向量时返回 0（= 未定维度，上层按无向量通道处理）。 */
    override suspend fun vectorDim(): Int = vectors.dim()

    // ---------- 一致性维护 ----------

    override suspend fun rebuildFts() = withContext(ANDROID_DB_SINGLE_THREAD) {
        fts.rebuild()
    }
}
