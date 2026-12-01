package com.goto.memory.vector

import co.touchlab.kermit.Logger
import com.goto.memory.db.AppDatabase
import com.goto.memory.model.CorePeerId
import com.goto.memory.model.MemoryId
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

private val log = Logger.withTag("vector")

/**
 * 向量持久化：普通表 + BLOB 列（跨平台，零原生依赖）。
 *
 * 为什么需要它：`memory_vec`（sqlite-vec vec0 虚拟表）依赖各平台原生库
 * （Windows .dll / Android arm64 .so）。Android 无法加载该扩展，手机端因此只能当管理端。
 * 本实现把向量按小端 float32 编码存进普通表 `memory_vec_blob`，检索时整批载入内存做
 * 暴力余弦扫描（[VectorIndex] + [CosineKernel]）——功能与 sqlite-vec 形态等价，
 * 只是把 KNN 从 SQL 侧挪到进程内。
 *
 * 性能定位：全量扫描 O(n·d)。768 维 × 1 万条约 40MB 常驻、单次查询数毫秒，
 * 单人记忆库（典型 <1 万条）绰绰有余；十万级以上应换 sqlite-vec 原生后端
 * （[VectorStore.supportsBulkScan] = false 的那类）。
 *
 * 事务与并发：所有写操作经 [writeLock] 串行（维度检查 + 写入必须原子，
 * 否则并发首写会各锁各的维度）。DB 访问统一调度到注入的 [dispatcher]——
 * 与 store 层一样必须单线程串行，原因见各平台 DB_SINGLE_THREAD 的注释
 * （共享连接上事务不可交叠）。
 *
 * 降级语义（MEMORY-DESIGN §7.2）：任何 SQL 失败都不抛给上层，
 * 读路径返回空、写路径静默——记忆写入永不因向量失败而失败。
 */
class BlobTableVectorStore(
    private val db: AppDatabase,
    private val dispatcher: CoroutineDispatcher,
) : VectorStore {

    override val backend: String = "blob_table"

    /** 批量扫描恒可用：普通表 + 进程内计算，不依赖任何扩展或原生库。 */
    override val supportsBulkScan: Boolean = true

    private val writeLock = Mutex()

    override suspend fun available(): Boolean = true

    /**
     * 向量维度。
     *
     * 混维兜底：历史脏数据（换嵌入模型后未重建）可能让表里同时存在多种 dim，
     * 单纯 `LIMIT 1` 会随机返回其中一个、导致检索时距离全无意义。
     * 故最多取两个不同值——出现两种即判定已污染，返回 0 让上层按 L1 降级
     * （VectorIndex.dim() 会把 0 映射成 -1，等价 SearchIndexStore.vectorDim 的不可用语义）。
     *
     * @return 唯一维度；空库或混维返回 0
     */
    override suspend fun dim(): Int = withContext(dispatcher) {
        runCatching {
            val dims = db.memory_vec_blobQueries.selectDistinctVectorDims().executeAsList()
            when {
                dims.isEmpty() -> 0
                dims.size > 1 -> {
                    log.w { "vector dim polluted: distinct dims $dims; treat as unavailable (需重建向量索引)" }
                    0
                }
                else -> dims.single().toInt()
            }
        }.getOrElse {
            log.w { "blob_table dim probe failed (${it.message}); treat as unavailable" }
            0
        }
    }

    /**
     * 写入/覆盖（幂等）。
     *
     * 维度锁定：库内已有向量时，维度不符直接抛 [VectorDimMismatchException]——
     * 静默混入不同维度的向量会让后续所有检索结果不可信（距离无意义）。
     * 空库首写即确立维度。
     */
    override suspend fun upsert(memoryId: MemoryId, peerId: CorePeerId, embedding: FloatArray) {
        if (embedding.isEmpty()) return
        writeLock.withLock {
            withContext(dispatcher) {
                try {
                    val known = currentDim()
                    if (known > 0 && known != embedding.size) {
                        // 维度不匹配是配置错误（换模型未重建），必须让调用方看见
                        throw VectorDimMismatchException(known, embedding.size)
                    }
                    db.memory_vec_blobQueries.upsertVectorBlob(
                        memory_id = memoryId.value,
                        peer_id = peerId.value,
                        embedding = FloatArrayCodec.encode(embedding),
                        dim = embedding.size.toLong(),
                    )
                    Unit
                } catch (e: VectorDimMismatchException) {
                    throw e
                } catch (t: Throwable) {
                    // 其余失败静默（§7.2：向量写坏不该打断记忆主流程）
                    log.w { "blob_table upsert failed (${t.message}); ignored" }
                }
            }
        }
    }

    override suspend fun delete(memoryId: MemoryId) = withContext(dispatcher) {
        runCatching { db.memory_vec_blobQueries.deleteVectorBlob(memoryId.value) }
            .onFailure { log.w { "blob_table delete failed (${it.message}); ignored" } }
        Unit
    }

    /**
     * 某 peer 的全部向量（暴力扫描入口）。
     *
     * 解码在 SQL mapper 内直接完成，不产生中间对象；损坏 BLOB（长度非 4 倍数）
     * 解码为空数组，此处直接跳过——单条脏数据不该让整个 peer 的检索失效。
     */
    override suspend fun allFor(peerId: CorePeerId): List<VectorStore.StoredVector> =
        withContext(dispatcher) {
            runCatching {
                db.memory_vec_blobQueries
                    .selectVectorsForPeer(peerId.value) { memoryId, blob ->
                        VectorStore.StoredVector(MemoryId(memoryId), FloatArrayCodec.decode(blob))
                    }
                    .executeAsList()
                    .filter { it.embedding.isNotEmpty() }
            }.getOrElse {
                log.w { "blob_table allFor failed (${it.message}); treat as no vector channel" }
                emptyList()
            }
        }

    /** 库内有效维度（混维/空库均为 0），供 upsert 的维度锁使用。 */
    private suspend fun currentDim(): Int = db.memory_vec_blobQueries
        .selectDistinctVectorDims()
        .executeAsList()
        .singleOrNull()
        ?.toInt() ?: 0
}
