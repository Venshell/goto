package goto.channel.ilink.media

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class MediaStorageTest {

    private fun newStorage(dir: String) = MediaStorage(
        dataDir = dir,
        random = object : RandomSource {
            var counter = 0
            override fun nextBytes(bytes: ByteArray, fromIndex: Int, toIndex: Int) {
                for (i in fromIndex until toIndex) bytes[i] = (counter++ and 0xff).toByte()
            }
        },
    )

    @Test
    fun `saveInbound - writes to media-inbound with mime extension`() {
        val dir = tempDir()
        val s = newStorage(dir)
        val file = s.saveInbound("png-bytes".encodeToByteArray(), mime = "image/png", suggestedName = null)
        assertTrue(PlatformFiles.exists(file.path))
        assertTrue(file.path.replace('\\', '/').contains("/media/inbound/"), "path=$file")
        assertTrue(file.path.endsWith(".png"), "path=$file")
        assertEquals("image/png", file.mime)
        assertEquals(9L, file.sizeBytes)
        assertEquals("png-bytes".encodeToByteArray().size, PlatformFiles.readBytes(file.path).size)
        // 清理
        PlatformFiles.delete(file.path)
    }

    @Test
    fun `saveInbound - keeps original extension for file_item_file_name`() {
        val dir = tempDir()
        val s = newStorage(dir)
        val file = s.saveInbound(ByteArray(3), mime = null, suggestedName = "报表.xlsx")
        assertTrue(file.path.endsWith(".xlsx"), "path=$file")
        assertEquals("application/octet-stream", file.mime) // mime 未提供
        PlatformFiles.delete(file.path)
    }

    @Test
    fun `saveInbound - falls back to mime extension when suggested name unknown`() {
        val dir = tempDir()
        val s = newStorage(dir)
        val file = s.saveInbound(ByteArray(3), mime = "audio/wav", suggestedName = "no-ext-file")
        assertTrue(file.path.endsWith(".wav"), "path=$file")
        assertEquals("audio/wav", file.mime)
        PlatformFiles.delete(file.path)
    }

    @Test
    fun `saveInbound - default mime yields bin`() {
        val dir = tempDir()
        val s = newStorage(dir)
        val file = s.saveInbound(ByteArray(1), mime = null, suggestedName = null)
        assertTrue(file.path.endsWith(".bin"), "path=$file")
        assertEquals("application/octet-stream", file.mime)
        PlatformFiles.delete(file.path)
    }

    @Test
    fun `saveInbound - over-limit rejected`() {
        val dir = tempDir()
        val s = newStorage(dir)
        val e = kotlin.test.assertFailsWith<MediaTooLargeException> {
            s.saveInbound(ByteArray(MediaStorage.MAX_INBOUND_MEDIA_BYTES.toInt() + 1), null, null)
        }
        assertTrue(e.message!!.contains("exceeds"))
    }

    @Test
    fun `saveInbound - at-limit accepted`() {
        val dir = tempDir()
        val s = newStorage(dir)
        // 恰好 100MB：允许（上限为 ≤）。分配 100MB 在 JVM 测试可承受（约 100MB 堆）。
        val file = s.saveInbound(ByteArray(MediaStorage.MAX_INBOUND_MEDIA_BYTES.toInt()), null, null)
        assertEquals(MediaStorage.MAX_INBOUND_MEDIA_BYTES, file.sizeBytes)
        PlatformFiles.delete(file.path)
    }

    @Test
    fun `ulid - 26 chars Crockford and time-ordered prefix`() {
        val s = newStorage(tempDir())
        val a = s.ulid()
        val b = s.ulid()
        assertEquals(26, a.length)
        assertEquals(26, b.length)
        val valid = "0123456789ABCDEFGHJKMNPQRSTVWXYZ"
        assertTrue(a.all { it in valid }, "a=$a")
        assertTrue(b.all { it in valid }, "b=$b")
        // 48bit 时间戳前缀单调（同一毫秒内前 10 字符一致；不同毫秒则字典序递增）
        assertTrue(a <= b, "ulids not ordered: $a > $b")
        // 时间戳前缀：前 10 字符（48bit 时间戳的有效高位部分在同一毫秒内相同）
        assertEquals(a.take(10), b.take(10))
    }

    @Test
    fun `ulid - distinct randomness`() {
        val s = newStorage(tempDir())
        val set = mutableSetOf<String>()
        repeat(100) { set.add(s.ulid()) }
        assertTrue(set.size > 90, "too many collisions: ${set.size}")
    }

    companion object {
        fun tempDir(): String {
            val base = System.getProperty("java.io.tmpdir") ?: "."
            val dir = PlatformFiles.joinPath(
                base,
                "goto-media-test-${nowEpochMs()}-${kotlin.random.Random.nextInt(1000, 9999)}",
            )
            PlatformFiles.mkdirs(dir)
            return dir
        }
    }
}
