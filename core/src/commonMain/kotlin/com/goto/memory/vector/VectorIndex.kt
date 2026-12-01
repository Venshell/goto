package com.goto.memory.vector

import com.goto.memory.model.CorePeerId
import com.goto.memory.model.MemoryId
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * 向量索引门面：**计算策略（[VectorKernel]）× 存储策略（[VectorStore]）** 的任意组合。
 *
 * 设计意图（可替换性）：
 * - 桌面 JVM：`VectorIndex(CosineKernel, SqliteVecStore(vec0.dll))` —— 百万级
 * - Android/默认：`VectorIndex(CosineKernel, BlobTableVectorStore(db))` —— 零原生依赖
 * - 换嵌入模型：只重建 [VectorStore]，kernel 不变
 * - 换距离度量：只换 kernel，数据不动（注意历史向量是否需重算，见 [VectorKernel.id]）
 *
 * 降级契约（MEMORY-DESIGN §7.2）：任何后端不可用/查询失败都返回空列表，
 * 由上层 retriever 把 s_sem 置 0 并归一化其余权重——**绝不抛异常打断对话**。
 */
class VectorIndex(
    private val store: VectorStore,
    private val kernel: VectorKernel = CosineKernel,
) {

    /** 缓存维度（首次 upsert/查询后确定，避免每次问后端）。 */
    @Volatile
    private var cachedDim: Int = 0

    private val writeLock = Mutex()

    /** 后端可用性（= 能否做向量检索）。 */
    suspend fun available(): Boolean = runCatching { store.available() }.getOrDefault(false)

    /** 向量维度；后端不可用返回 -1（与 SearchIndexStore.vectorDim 语义对齐）。 */
    suspend fun dim(): Int {
        if (cachedDim > 0) return cachedDim
        val d = runCatching { store.dim() }.getOrDefault(0)
        if (d > 0) cachedDim = d
        return if (d > 0) d else -1
    }

    /**
     * KNN 检索。
     *
     * 两条路径：
     * - 后端支持批量扫描（BLOB 表 / 内存）：一次载入该 peer 全部向量，本地算距离，排序取 top-k
     * - 后端支持原生 KNN（sqlite-vec）：交由后端 SQL 计算（此处走批量路径的兜底）
     *
     * @return 命中（memoryId + distance，升序=最相似在前）；任何失败返回空列表
     */
    suspend fun knn(peerId: CorePeerId, query: FloatArray, k: Int): List<Hit> = runCatching {
        if (!available()) return emptyList()
        if (k <= 0 || query.isEmpty()) return emptyList()

        val candidates = store.allFor(peerId)
        if (candidates.isEmpty()) return emptyList()

        // 维度守卫：查询向量与库不一致时不做检索（避免算出无意义的距离）
        val firstDim = candidates.first().embedding.size
        if (firstDim != query.size) return emptyList()

        val scored = ArrayList<Hit>(candidates.size)
        for (sv in candidates) {
            // 单条脏数据不该毁掉整次检索
            val d = runCatching { kernel.distance(query, sv.embedding) }.getOrNull() ?: continue
            scored.add(Hit(sv.memoryId, d))
        }
        scored.sortBy { it.distance }
        if (scored.size > k) scored.subList(0, k).toList() else scored
    }.getOrDefault(emptyList())

    /**
     * 写入向量。维度首次确定后锁定，之后不一致的写入被拒绝
     * （换嵌入模型必须重建索引，静默混入会导致检索结果不可信）。
     */
    suspend fun upsert(memoryId: MemoryId, peerId: CorePeerId, embedding: FloatArray) {
        if (embedding.isEmpty()) return
        writeLock.withLock {
            runCatching {
                if (!store.available()) return@runCatching
                val known = if (cachedDim > 0) cachedDim else store.dim()
                if (known > 0 && known != embedding.size) {
                    throw VectorDimMismatchException(known, embedding.size)
                }
                store.upsert(memoryId, peerId, embedding)
                if (cachedDim == 0) cachedDim = embedding.size
            }.onFailure { e ->
                // 维度不匹配是配置错误，值得显式记录；其他错误静默（写入失败不该打断主流程）
                if (e is VectorDimMismatchException) {
                    co.touchlab.kermit.Logger.withTag("vector").w { "upsert rejected: ${e.message}" }
                }
            }
        }
    }

    suspend fun delete(memoryId: MemoryId) {
        runCatching { store.delete(memoryId) }
    }

    /** 后端标识（供 /api/status 与 schema_meta）。 */
    fun backendId(): String = "${store.backend}/${kernel.id}"

    data class Hit(val memoryId: MemoryId, val distance: Float)
}
