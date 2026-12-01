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

    private val writeLock = Mutex()

    /** 后端可用性（= 能否做向量检索）。 */
    suspend fun available(): Boolean = runCatching { store.available() }.getOrDefault(false)

    /**
     * 向量维度；不可用（空库/混维/后端异常）返回 -1
     * （与 SearchIndexStore.vectorDim 的「-1 = 不可用」语义对齐）。
     *
     * **刻意不缓存**：维度可能因外部因素变化——换嵌入模型后旧行残留会造成混维，
     * 若缓存了首个读到的值，`dim()` 将永远看不到污染，KNN 则用错误维度算出垃圾
     * 排序而**不报错**（最难的故障形态）。`dim()` 是低频调用（状态查询 + upsert 前
     * 校验），每次多一次 SQLite 读取的代价远低于静默用错维度。
     * 维度锁定由 `upsert` 侧的比对逻辑负责，不依赖这里的缓存。
     */
    suspend fun dim(): Int {
        val d = runCatching { store.dim() }.getOrDefault(0)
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

        // 维度守卫（两道，缺一不可）：
        //  ① 查询向量必须与库内向量同维；
        //  ② 库内向量**自身必须同维**——混维（换嵌入模型后旧行残留）时若只比对
        //     第一条，其余维度不符的行会被 kernel 抛异常后静默跳过，结果是
        //     「用一半数据算出看似正常的排序」，错误无声无息。这种情况一律视为
        //     不可用，交由上层按 L1 降级（FTS + 时间 + 重要度）。
        val firstDim = candidates.first().embedding.size
        if (firstDim != query.size) return emptyList()
        if (candidates.any { it.embedding.size != firstDim }) {
            co.touchlab.kermit.Logger.withTag("vector")
                .w { "knn skipped: mixed dimensions in store (expected $firstDim); treat as unavailable" }
            return emptyList()
        }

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
     * 写入向量。库内维度一旦确定即锁定，不一致的写入被拒绝并告警
     * （换嵌入模型必须重建索引，静默混入会导致检索结果全部不可信）。
     *
     * 维度来自后端实时查询，不依赖进程内缓存——保证多进程/外部写入后仍然一致。
     */
    suspend fun upsert(memoryId: MemoryId, peerId: CorePeerId, embedding: FloatArray) {
        if (embedding.isEmpty()) return
        writeLock.withLock {
            runCatching {
                if (!store.available()) return@runCatching
                val known = store.dim()
                if (known > 0 && known != embedding.size) {
                    throw VectorDimMismatchException(known, embedding.size)
                }
                store.upsert(memoryId, peerId, embedding)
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
