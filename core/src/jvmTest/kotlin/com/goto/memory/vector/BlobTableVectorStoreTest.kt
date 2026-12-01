package com.goto.memory.vector

import com.goto.memory.model.CorePeerId
import com.goto.memory.model.MemoryId
import com.goto.memory.store.DB_SINGLE_THREAD
import com.goto.memory.store.DriverFactory
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * BlobTableVectorStore 测试（真实内存 SQLite + 真实 SQL）。
 *
 * 覆盖：编解码往返 / 存-取-删 / peer 隔离 / 维度锁定 / 空库 dim=0 / 混维返回 0。
 * 另附 [VectorIndex] 组合验证——确认这个后端配 CosineKernel 能得到正确的 KNN 排序，
 * 而不只是「能存能取」。
 */
class BlobTableVectorStoreTest {

    private val peerA = CorePeerId("peer-a")
    private val peerB = CorePeerId("peer-b")

    /** 内存库 fixture：建库走 DriverFactory（含迁移），store 用单线程调度器。 */
    private fun fixture(): Pair<DriverFactory.Handles, BlobTableVectorStore> {
        val handles = DriverFactory().create(DriverFactory.Config(dbPath = "jdbc:sqlite::memory:"))
        return handles to BlobTableVectorStore(handles.database, DB_SINGLE_THREAD)
    }

    private fun vec(vararg v: Float) = v

    // ---------- 编解码往返 ----------

    @Test
    fun `FloatArray 编解码往返保持位精确`() {
        val original = floatArrayOf(0f, 1f, -1f, 0.5f, -0.25f, 3.1415927f, Float.MAX_VALUE, -Float.MAX_VALUE)
        val roundTrip = FloatArrayCodec.decode(FloatArrayCodec.encode(original))
        assertEquals(original.size, roundTrip.size)
        // 位精确：float32 → 4 字节小端 → float32 不应有任何精度损失
        original.indices.forEach { i ->
            assertEquals(original[i].toRawBits(), roundTrip[i].toRawBits(), "index $i")
        }
    }

    @Test
    fun `编解码处理空数组与损坏 BLOB`() {
        assertEquals(0, FloatArrayCodec.encode(FloatArray(0)).size)
        assertEquals(0, FloatArrayCodec.decode(ByteArray(0)).size)
        // 长度非 4 倍数 = 损坏 → 返回空数组而非崩溃
        assertEquals(0, FloatArrayCodec.decode(ByteArray(7)).size)
    }

    @Test
    fun `编码结果是小端序`() {
        // 1.0f 的 IEEE-754 位模式是 0x3F800000 → 小端字节序为 00 00 80 3F
        val bytes = FloatArrayCodec.encode(floatArrayOf(1.0f))
        assertEquals(4, bytes.size)
        assertEquals(0x00, bytes[0].toInt() and 0xFF)
        assertEquals(0x00, bytes[1].toInt() and 0xFF)
        assertEquals(0x80, bytes[2].toInt() and 0xFF)
        assertEquals(0x3F, bytes[3].toInt() and 0xFF)
    }

    // ---------- 存 / 取 / 删 ----------

    @Test
    fun `存取的向量与写入一致`() = runTest {
        val (handles, store) = fixture()
        val id = MemoryId("m1")
        val embedding = vec(0.1f, 0.2f, 0.3f)

        store.upsert(id, peerA, embedding)

        val all = store.allFor(peerA)
        assertEquals(1, all.size)
        assertEquals(id, all.single().memoryId)
        assertEquals(embedding.size, all.single().embedding.size)
        embedding.indices.forEach { i ->
            assertEquals(embedding[i].toRawBits(), all.single().embedding[i].toRawBits(), "index $i")
        }
        handles.driver.close()
    }

    @Test
    fun `重复 upsert 同 id 是覆盖而非新增`() = runTest {
        val (handles, store) = fixture()
        val id = MemoryId("m1")
        store.upsert(id, peerA, vec(1f, 0f))
        store.upsert(id, peerA, vec(0f, 1f))

        val all = store.allFor(peerA)
        assertEquals(1, all.size, "同 id 必须幂等覆盖")
        assertEquals(1f, all.single().embedding[1])
        handles.driver.close()
    }

    @Test
    fun `删除后不再返回`() = runTest {
        val (handles, store) = fixture()
        val id = MemoryId("m1")
        store.upsert(id, peerA, vec(1f, 0f))
        assertEquals(1, store.allFor(peerA).size)

        store.delete(id)
        assertEquals(0, store.allFor(peerA).size)
        handles.driver.close()
    }

    @Test
    fun `删除不存在的 id 不抛异常`() = runTest {
        val (handles, store) = fixture()
        store.delete(MemoryId("never-existed")) // 静默
        handles.driver.close()
    }

    // ---------- peer 隔离（Q1：多 peer 互不串扰） ----------

    @Test
    fun `allFor 严格按 peer 分区`() = runTest {
        val (handles, store) = fixture()
        store.upsert(MemoryId("a1"), peerA, vec(1f, 0f))
        store.upsert(MemoryId("a2"), peerA, vec(0f, 1f))
        store.upsert(MemoryId("b1"), peerB, vec(1f, 1f))

        val forA = store.allFor(peerA)
        val forB = store.allFor(peerB)
        assertEquals(2, forA.size)
        assertEquals(setOf("a1", "a2"), forA.map { it.memoryId.value }.toSet())
        assertEquals(1, forB.size)
        assertEquals("b1", forB.single().memoryId.value)
        handles.driver.close()
    }

    // ---------- 维度 ----------

    @Test
    fun `空库 dim 为 0`() = runTest {
        val (handles, store) = fixture()
        assertEquals(0, store.dim(), "空库必须返回 0（上层映射为不可用）")
        handles.driver.close()
    }

    @Test
    fun `写入后 dim 为实际维度`() = runTest {
        val (handles, store) = fixture()
        store.upsert(MemoryId("m1"), peerA, vec(1f, 2f, 3f, 4f))
        assertEquals(4, store.dim())
        handles.driver.close()
    }

    @Test
    fun `维度不符的写入被拒绝`() = runTest {
        val (handles, store) = fixture()
        store.upsert(MemoryId("m1"), peerA, vec(1f, 0f, 0f)) // 锁定 dim=3

        val err = assertFailsWith<VectorDimMismatchException> {
            store.upsert(MemoryId("m2"), peerA, vec(1f, 0f))  // dim=2
        }
        assertEquals(3, err.expected)
        assertEquals(2, err.actual)
        // 被拒的写入不得落库
        assertEquals(1, store.allFor(peerA).size)
        handles.driver.close()
    }

    @Test
    fun `混维脏数据使 dim 返回 0 而非随机值`() = runTest {
        val (handles, store) = fixture()
        store.upsert(MemoryId("m1"), peerA, vec(1f, 0f))       // dim=2
        // 绕过 store 的维度锁，直接塞入不同维度，模拟「换嵌入模型后未重建」的历史脏数据
        handles.database.memory_vec_blobQueries.upsertVectorBlob(
            memory_id = "dirty",
            peer_id = peerA.value,
            embedding = FloatArrayCodec.encode(vec(1f, 0f, 0f)),
            dim = 3,
        )

        assertEquals(0, store.dim(), "混维必须判定为不可用（0），不能随机返回其中一种")
        handles.driver.close()
    }

    // ---------- 与 VectorIndex 组合：端到端排序正确性 ----------

    @Test
    fun `VectorIndex 配 blob 后端给出正确 KNN 排序`() = runTest {
        val (handles, store) = fixture()
        val index = VectorIndex(store, CosineKernel)

        // 查询向量沿 x 轴：x 轴上的向量应最近，其次斜向，最远是正交的 y 轴
        index.upsert(MemoryId("same"), peerA, vec(1f, 0f))
        index.upsert(MemoryId("diagonal"), peerA, vec(1f, 1f))
        index.upsert(MemoryId("orthogonal"), peerA, vec(0f, 1f))
        index.upsert(MemoryId("opposite"), peerA, vec(-1f, 0f))
        // 其他 peer 的近平行向量不得混入
        index.upsert(MemoryId("other-peer"), peerB, vec(1f, 0.01f))

        val hits = index.knn(peerA, vec(1f, 0f), k = 10)

        assertEquals(listOf("same", "diagonal", "orthogonal", "opposite"), hits.map { it.memoryId.value })
        assertEquals(0f, hits.first().distance, 1e-5f)   // 同向
        assertEquals(2f, hits.last().distance, 1e-5f)    // 反向
        assertTrue(hits.none { it.memoryId.value == "other-peer" }, "peer 隔离：不得跨 peer 召回")
        handles.driver.close()
    }

    @Test
    fun `VectorIndex 在空库上返回空结果且不抛异常`() = runTest {
        val (handles, store) = fixture()
        val index = VectorIndex(store, CosineKernel)
        assertEquals(emptyList(), index.knn(peerA, vec(1f, 0f), k = 5))
        handles.driver.close()
    }

    @Test
    fun `backend 与 supportsBulkScan 契约`() = runTest {
        val (handles, store) = fixture()
        assertEquals("blob_table", store.backend)
        assertTrue(store.supportsBulkScan, "普通表形态必须支持批量扫描")
        assertTrue(store.available(), "无原生依赖，恒可用")
        handles.driver.close()
    }
}
