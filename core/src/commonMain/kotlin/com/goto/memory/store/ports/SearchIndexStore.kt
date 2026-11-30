package com.goto.memory.store.ports

import com.goto.memory.model.CorePeerId
import com.goto.memory.model.MemoryId
import com.goto.memory.model.MemoryKind

/**
 * 检索索引（FTS5 全文 + sqlite-vec 向量；MEMORY-DESIGN §2.3/§2.4，§4）。
 *
 * 降级语义（§7）：
 * - vec 扩展不可用时 [vectorAvailable] = false、[knn] 返回空列表——上层把 s_sem 置 0 走 FTS-only；
 * - FTS5 随 SQLite 内建始终可用（底线能力）；扩展加载失败不抛异常（§2.4）。
 *
 * FTS 语义（§2.3）：
 * - bm25 归一：`|x| / (|x| + 1)` 映射到 (0,1]，无命中为 0；
 * - <3 字符查询自动回退 `LIKE '%…%'`（trigram 索引加速子串扫描）；
 * - 检索一律 JOIN memories 且 status='active' 过滤（软删/supersede 不同步 FTS）。
 */
interface SearchIndexStore {

    /** vec 扩展与 memory_vec 表是否可用（false 时 knn 恒空、upsertVector 忽略）。 */
    val vectorAvailable: Boolean

    // ---------- FTS 全文通道 ----------

    /**
     * 全文检索 active 记忆。
     * 查询串按「关键词提取 + 引号转义」转成 FTS5 MATCH 表达式；<3 字符回退 LIKE。
     * 返回条目含 [FtsHit.memoryId]、归一化分数 ∈ (0,1]（无命中为 0）、
     * [FtsHit.snippet]（snippet() 摘录，供 Inspector/provenance）。
     */
    suspend fun searchFts(
        peerId: CorePeerId,
        query: String,
        kind: MemoryKind? = null,
        limit: Int = 20,
    ): List<FtsHit>

    /** 最近一次 searchFts 是否走了 LIKE 回退（<3 字符），供调试/审计。 */
    suspend fun lastFtsQueryWasFallback(): Boolean

    // ---------- 向量通道 ----------

    /**
     * KNN（peer 分区过滤，§4 k=64）。
     * 返回 [VecHit.memoryId] + cosine 距离 ∈ [0,2]；未嵌入/已清除的 id 不返回。
     * vec 不可用 → 恒空列表。
     */
    suspend fun knn(peerId: CorePeerId, queryEmbedding: FloatArray, k: Int): List<VecHit>

    /**
     * 向量写入（异步补嵌路径，不在记忆事务内）。幂等（INSERT OR REPLACE）。
     * vec 不可用静默忽略；维度不匹配（≠ vectorDim）时忽略。
     */
    suspend fun upsertVector(memoryId: MemoryId, peerId: CorePeerId, embedding: FloatArray)

    /** 删除向量（硬删除记忆时尽力清理；vec 不可用静默）。 */
    suspend fun deleteVector(memoryId: MemoryId)

    /** vec0 表维度（schema_meta.embedding_dim，默认 768）；vec 不可用时为 -1。 */
    suspend fun vectorDim(): Int

    // ---------- 一致性维护 ----------

    /**
     * `INSERT INTO memory_fts(memory_fts) VALUES('rebuild')`——external content 一致性修复
     * （§2.3）；执行时间记入 schema_meta.fts_rebuild_at。
     */
    suspend fun rebuildFts()

    data class FtsHit(
        val memoryId: MemoryId,
        val rank: Float,     // 归一化 bm25 ∈ (0,1]
        val snippet: String,
    )

    data class VecHit(
        val memoryId: MemoryId,
        val distance: Float, // cosine 距离 ∈ [0,2]；s_sem = clamp(1 - distance, 0, 1)
    )
}
