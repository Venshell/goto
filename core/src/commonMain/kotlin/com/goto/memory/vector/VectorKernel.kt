package com.goto.memory.vector

import com.goto.memory.model.CorePeerId
import com.goto.memory.model.MemoryId

/**
 * 向量相似度计算策略（纯函数，无状态、无 IO、跨平台）。
 *
 * 为什么单独抽出：距离度量是**算法选择**，与存储实现、平台能力都无关。
 * 同一份 [VectorStore] 数据可以配不同 kernel：
 * - CosineKernel：语义检索默认（文本嵌入模型的训练目标即余弦相似）
 * - DotProductKernel：已归一化的嵌入（省一次模长计算）
 * - EuclideanKernel：图像/音频嵌入常用
 *
 * 实现约束：纯 Kotlin 标准库，不用 JVM 专有 API（commonMain 要能在 Android 等平台跑）；
 * 不做校验以外的分支（热路径，每查询调用 N 次）。
 */
interface VectorKernel {

    /** kernel 标识（落 schema_meta，便于换算法后识别历史数据是否需重算）。 */
    val id: String

    /**
     * 计算距离（**越小越相似**，与 SearchIndexStore.VecHit.distance 语义一致）。
     *
     * @return 距离值；余弦距离 ∈ [0,2]（0=同向，1=正交，2=反向）
     * @throws IllegalArgumentException 两向量维度不等
     */
    fun distance(a: FloatArray, b: FloatArray): Float
}

/** 余弦距离 = 1 - cos(a,b)，∈ [0,2]。语义检索默认。 */
object CosineKernel : VectorKernel {
    override val id: String = "cosine"

    override fun distance(a: FloatArray, b: FloatArray): Float {
        require(a.size == b.size) { "dim mismatch: ${a.size} vs ${b.size}" }
        var dot = 0.0
        var na = 0.0
        var nb = 0.0
        for (i in a.indices) {
            val x = a[i].toDouble()
            val y = b[i].toDouble()
            dot += x * y
            na += x * x
            nb += y * y
        }
        // 零向量（未嵌入/全零）与任何向量正交，返回最大距离
        if (na <= 0.0 || nb <= 0.0) return 1.0f
        val cos = dot / (kotlin.math.sqrt(na) * kotlin.math.sqrt(nb))
        // 浮点误差可能让 cos 略超 [-1,1]
        val clamped = if (cos > 1.0) 1.0 else if (cos < -1.0) -1.0 else cos
        return (1.0 - clamped).toFloat()
    }
}

/** 内积距离 = -dot(a,b)。仅当向量已 L2 归一化时才等价于余弦，否则需明确选择。 */
object DotProductKernel : VectorKernel {
    override val id: String = "dot"

    override fun distance(a: FloatArray, b: FloatArray): Float {
        require(a.size == b.size) { "dim mismatch: ${a.size} vs ${b.size}" }
        var dot = 0.0
        for (i in a.indices) dot += a[i].toDouble() * b[i].toDouble()
        return (-dot).toFloat()
    }
}

/** 欧氏距离 = ||a-b||₂（未开方即平方距离，保持单调性且省一次 sqrt）。 */
object EuclideanKernel : VectorKernel {
    override val id: String = "euclidean"

    override fun distance(a: FloatArray, b: FloatArray): Float {
        require(a.size == b.size) { "dim mismatch: ${a.size} vs ${b.size}" }
        var sum = 0.0
        for (i in a.indices) {
            val d = a[i].toDouble() - b[i].toDouble()
            sum += d * d
        }
        return kotlin.math.sqrt(sum).toFloat()
    }
}

/**
 * 向量持久化策略（可替换的存储后端）。
 *
 * 三种典型实现（均在平台侧，不在本接口约束）：
 * - **sqlite-vec 虚拟表**：原生扩展，SQL 侧完成 KNN，适合百万级（JVM 桌面）
 * - **BLOB 普通表 + 进程内暴力扫描**：零原生依赖，跨平台，适合十万级（Android/默认）
 * - **纯内存 + 定期快照**：启动快、无 SQL 开销，适合只读/临时分析场景
 *
 * 调用方（[VectorIndex]）不关心底层是哪种——只要求语义一致。
 */
interface VectorStore {

    /** 存储后端标识（落 schema_meta.vec_backend，便于运维识别）。 */
    val backend: String

    /**
     * 该后端当前是否可用。false 时上层按 L1 降级（s_sem=0，其余权重归一化）。
     * 注意：这是**后端能力**判断，不是"本次查询是否成功"。
     */
    suspend fun available(): Boolean

    /** 向量维度（首次 upsert 时确定；不一致的写入被拒绝）。空库返回 0。 */
    suspend fun dim(): Int

    /** 写入/覆盖（幂等）。维度不符时抛 [VectorDimMismatchException]。 */
    suspend fun upsert(memoryId: MemoryId, peerId: CorePeerId, embedding: FloatArray)

    suspend fun delete(memoryId: MemoryId)

    /**
     * 取某 peer 的全部向量（暴力扫描实现用它一次载入内存；
     * sqlite-vec 实现不实现此方法主体——由 [VectorStore.supportsBulkScan] 区分）。
     */
    suspend fun allFor(peerId: CorePeerId): List<StoredVector>

    /** 该后端是否支持批量扫描（决定 [VectorIndex] 走哪条查询路径）。 */
    val supportsBulkScan: Boolean

    data class StoredVector(val memoryId: MemoryId, val embedding: FloatArray)
}

/** 维度不匹配（嵌入模型换了但库未重建）。 */
class VectorDimMismatchException(val expected: Int, val actual: Int) :
    IllegalStateException("vector dim mismatch: store=$expected, incoming=$actual (需重建向量索引)")
