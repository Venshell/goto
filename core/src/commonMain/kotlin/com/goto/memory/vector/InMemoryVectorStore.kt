package com.goto.memory.vector

import com.goto.memory.model.CorePeerId
import com.goto.memory.model.MemoryId
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * 纯内存向量存储（跨平台，零依赖）。
 *
 * 用途：
 * - 单元测试的确定性后端
 * - 只读/临时分析（启动时从 BLOB 表载入，进程退出即失）
 * - 其他 [VectorStore] 实现的参考语义（本类即契约的可执行说明）
 *
 * 规模提示：全量常驻内存。1024 维 × 4 字节 = 4KB/条，1 万条约 40MB。
 * 超过十万条建议换 [VectorStore.supportsBulkScan]=false 的原生 KNN 后端。
 */
class InMemoryVectorStore : VectorStore {

    override val backend: String = "in_memory"

    private val lock = Mutex()

    /** memoryId → (peerId, embedding)。 */
    private val data = LinkedHashMap<String, Entry>()

    @Volatile
    private var declaredDim: Int = 0

    override suspend fun available(): Boolean = true

    override suspend fun dim(): Int = declaredDim

    override suspend fun upsert(memoryId: MemoryId, peerId: CorePeerId, embedding: FloatArray) =
        lock.withLock {
            if (declaredDim == 0) {
                declaredDim = embedding.size
            } else if (declaredDim != embedding.size) {
                throw VectorDimMismatchException(declaredDim, embedding.size)
            }
            data[memoryId.value] = Entry(peerId.value, embedding)
        }

    override suspend fun delete(memoryId: MemoryId) = lock.withLock {
        data.remove(memoryId.value)
        Unit
    }

    override suspend fun allFor(peerId: CorePeerId): List<VectorStore.StoredVector> = lock.withLock {
        data.entries
            .asSequence()
            .filter { it.value.peerId == peerId.value }
            .map { VectorStore.StoredVector(MemoryId(it.key), it.value.embedding) }
            .toList()
    }

    override val supportsBulkScan: Boolean = true

    /** 载入（供 BLOB 表启动时预热）。 */
    suspend fun loadAll(vectors: List<Pair<MemoryId, Pair<CorePeerId, FloatArray>>>) = lock.withLock {
        for ((id, rest) in vectors) {
            val (peer, emb) = rest
            if (declaredDim == 0) declaredDim = emb.size
            if (emb.size == declaredDim) data[id.value] = Entry(peer.value, emb)
        }
    }

    suspend fun clear() = lock.withLock { data.clear(); Unit }

    suspend fun size(): Int = lock.withLock { data.size }

    private data class Entry(val peerId: String, val embedding: FloatArray)
}

/**
 * FloatArray ↔ ByteArray 编解码（小端序 IEEE-754 float32）。
 *
 * 不用 java.nio.ByteBuffer（commonMain 不可用）。手写位运算：
 * float.toRawBits() → 4 字节小端 → 存 BLOB。
 */
object FloatArrayCodec {

    /** FloatArray → ByteArray（小端，长度 = n*4）。 */
    fun encode(values: FloatArray): ByteArray {
        val out = ByteArray(values.size * 4)
        for (i in values.indices) {
            val bits = values[i].toRawBits()
            val o = i * 4
            out[o] = (bits and 0xFF).toByte()
            out[o + 1] = ((bits ushr 8) and 0xFF).toByte()
            out[o + 2] = ((bits ushr 16) and 0xFF).toByte()
            out[o + 3] = ((bits ushr 24) and 0xFF).toByte()
        }
        return out
    }

    /** ByteArray → FloatArray；长度非 4 倍数视为损坏，返回空数组。 */
    fun decode(bytes: ByteArray): FloatArray {
        if (bytes.size % 4 != 0) return FloatArray(0)
        val n = bytes.size / 4
        val out = FloatArray(n)
        for (i in 0 until n) {
            val o = i * 4
            val bits = (bytes[o].toInt() and 0xFF) or
                ((bytes[o + 1].toInt() and 0xFF) shl 8) or
                ((bytes[o + 2].toInt() and 0xFF) shl 16) or
                ((bytes[o + 3].toInt() and 0xFF) shl 24)
            out[i] = Float.fromBits(bits)
        }
        return out
    }
}
