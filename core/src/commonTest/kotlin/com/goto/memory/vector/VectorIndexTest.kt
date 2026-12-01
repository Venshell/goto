package com.goto.memory.vector

import com.goto.memory.model.CorePeerId
import com.goto.memory.model.MemoryId
import kotlinx.coroutines.test.runTest
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * 向量抽象层测试：kernel 正确性 + store 可替换 + 门面组合行为。
 *
 * 重点验证「接口抽象没绑死实现」——同一 [VectorIndex] 换 kernel / 换 store 都能工作。
 */
class VectorIndexTest {

    private fun vec(vararg v: Float) = v

    // ---------- kernel 正确性 ----------

    @Test
    fun `cosine 距离：同向为 0，正交为 1，反向为 2`() {
        val a = vec(1f, 0f)
        assertTrue(abs(CosineKernel.distance(a, vec(2f, 0f))) < 1e-6) // 同向（长度无关）
        assertTrue(abs(CosineKernel.distance(a, vec(0f, 1f)) - 1f) < 1e-6) // 正交
        assertTrue(abs(CosineKernel.distance(a, vec(-1f, 0f)) - 2f) < 1e-6) // 反向
        // 自身距离 0
        assertTrue(abs(CosineKernel.distance(a, a)) < 1e-6)
    }

    @Test
    fun `cosine 零向量返回最大距离而非崩溃`() {
        assertTrue(abs(CosineKernel.distance(vec(0f, 0f), vec(1f, 0f)) - 1f) < 1e-6)
    }

    @Test
    fun `dot 与 euclidean kernel 语义正确`() {
        // dot: distance = -dot
        assertTrue(abs(DotProductKernel.distance(vec(1f, 2f), vec(3f, 4f)) - (-11f)) < 1e-4)
        // euclidean: 3-4-5 三角形
        assertTrue(abs(EuclideanKernel.distance(vec(0f, 0f), vec(3f, 4f)) - 5f) < 1e-4)
    }

    @Test
    fun `维度不匹配抛异常`() {
        val err = runCatching { CosineKernel.distance(vec(1f, 2f), vec(1f)) }.exceptionOrNull()
        assertTrue(err is IllegalArgumentException)
    }

    @Test
    fun `kernel id 唯一便于落库识别`() {
        assertEquals("cosine", CosineKernel.id)
        assertEquals("dot", DotProductKernel.id)
        assertEquals("euclidean", EuclideanKernel.id)
        val ids = setOf(CosineKernel.id, DotProductKernel.id, EuclideanKernel.id)
        assertEquals(3, ids.size)
    }

    // ---------- store 可替换 ----------

    @Test
    fun `InMemoryVectorStore upsert 后可 bulk scan`() = runTest {
        val store = InMemoryVectorStore()
        val peer = CorePeerId("p1")
        store.upsert(MemoryId("m1"), peer, vec(1f, 0f))
        store.upsert(MemoryId("m2"), peer, vec(0f, 1f))

        assertEquals(2, store.size())
        assertEquals(2, store.dim())
        val all = store.allFor(peer)
        assertEquals(2, all.size)
        assertTrue(store.supportsBulkScan)
    }

    @Test
    fun `InMemoryVectorStore 按 peer 隔离`() = runTest {
        val store = InMemoryVectorStore()
        store.upsert(MemoryId("m1"), CorePeerId("p1"), vec(1f))
        store.upsert(MemoryId("m2"), CorePeerId("p2"), vec(1f))
        assertEquals(1, store.allFor(CorePeerId("p1")).size)
        assertEquals(1, store.allFor(CorePeerId("p2")).size)
        assertEquals(0, store.allFor(CorePeerId("p3")).size)
    }

    @Test
    fun `InMemoryVectorStore 维度锁定后拒绝不一致写入`() = runTest {
        val store = InMemoryVectorStore()
        store.upsert(MemoryId("m1"), CorePeerId("p1"), vec(1f, 2f))
        val err = runCatching {
            store.upsert(MemoryId("m2"), CorePeerId("p1"), vec(1f, 2f, 3f))
        }.exceptionOrNull()
        assertTrue(err is VectorDimMismatchException)
    }

    // ---------- 门面组合 ----------

    @Test
    fun `VectorIndex KNN 按距离升序返回 top-k`() = runTest {
        val store = InMemoryVectorStore()
        val peer = CorePeerId("p1")
        // 查询向量 (1,0)：m1 最相似，m3 正交，m2 反向
        store.upsert(MemoryId("m1"), peer, vec(1f, 0f))
        store.upsert(MemoryId("m2"), peer, vec(-1f, 0f))
        store.upsert(MemoryId("m3"), peer, vec(0f, 1f))

        val idx = VectorIndex(store, CosineKernel)
        val hits = idx.knn(peer, vec(1f, 0f), k = 2)

        assertEquals(2, hits.size)
        assertEquals("m1", hits[0].memoryId.value) // 距离 0
        assertTrue(hits[0].distance < hits[1].distance)
    }

    @Test
    fun `VectorIndex 换 kernel 得到不同排序（证明未绑死）`() = runTest {
        val store = InMemoryVectorStore()
        val peer = CorePeerId("p1")
        // 长度不同但方向相同：(1,0) vs (10,0)
        store.upsert(MemoryId("short"), peer, vec(1f, 0f))
        store.upsert(MemoryId("long"), peer, vec(10f, 0f))

        // 余弦：两者都与查询同向 → 距离都是 0（平局）
        val cosHits = VectorIndex(store, CosineKernel).knn(peer, vec(2f, 0f), k = 2)
        assertEquals(0f, cosHits[0].distance, 1e-4f)

        // 内积：长向量内积更大 → 距离更负 → 排前
        val dotHits = VectorIndex(store, DotProductKernel).knn(peer, vec(2f, 0f), k = 2)
        assertEquals("long", dotHits[0].memoryId.value)
    }

    @Test
    fun `VectorIndex 空库与维度不符返回空列表不抛异常`() = runTest {
        val store = InMemoryVectorStore()
        val idx = VectorIndex(store, CosineKernel)
        assertEquals(emptyList(), idx.knn(CorePeerId("p"), vec(1f), k = 5))

        store.upsert(MemoryId("m1"), CorePeerId("p"), vec(1f, 2f, 3f))
        // 查询维度不符 → 空（而非崩溃）
        assertEquals(emptyList(), idx.knn(CorePeerId("p"), vec(1f), k = 5))
    }

    @Test
    fun `VectorIndex backendId 反映组合`() = runTest {
        val idx = VectorIndex(InMemoryVectorStore(), EuclideanKernel)
        assertEquals("in_memory/euclidean", idx.backendId())
    }

    @Test
    fun `VectorIndex dim 首次 upsert 后确定`() = runTest {
        val idx = VectorIndex(InMemoryVectorStore(), CosineKernel)
        assertEquals(-1, idx.dim()) // 空库
        idx.upsert(MemoryId("m1"), CorePeerId("p"), vec(1f, 2f, 3f, 4f))
        assertEquals(4, idx.dim())
    }

    // ---------- 编解码 ----------

    @Test
    fun `FloatArray 编解码往返无损`() {
        val original = floatArrayOf(0f, 1f, -1f, 3.14159f, -2.71828f, 1e-8f)
        val decoded = FloatArrayCodec.decode(FloatArrayCodec.encode(original))
        assertEquals(original.size, decoded.size)
        for (i in original.indices) assertEquals(original[i], decoded[i], 1e-9f)
    }

    @Test
    fun `编解码字节长度等于维度乘四`() {
        assertEquals(12, FloatArrayCodec.encode(FloatArray(3)).size)
        assertEquals(0, FloatArrayCodec.encode(FloatArray(0)).size)
    }

    @Test
    fun `损坏字节返回空数组不崩溃`() {
        assertEquals(0, FloatArrayCodec.decode(ByteArray(5)).size) // 非 4 倍数
        assertEquals(0, FloatArrayCodec.decode(ByteArray(0)).size)
    }
}
