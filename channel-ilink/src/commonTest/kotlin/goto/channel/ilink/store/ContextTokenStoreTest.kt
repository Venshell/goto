package goto.channel.ilink.store

import goto.channel.ilink.media.MediaStorageTest
import goto.channel.ilink.media.PlatformFiles
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ContextTokenStoreTest {

    private fun newStore(): ContextTokenStore = ContextTokenStore(MediaStorageTest.tempDir())

    @Test
    fun `put and get round trip in memory`() {
        val s = newStore()
        s.put("user-a@im.wechat", "ticket-1")
        assertEquals("ticket-1", s.get("user-a@im.wechat"))
        assertNull(s.get("user-b@im.wechat"))
    }

    @Test
    fun `latest ticket wins per peer`() {
        val s = newStore()
        s.put("user-a", "t1")
        s.put("user-a", "t2")
        assertEquals("t2", s.get("user-a"))
    }

    @Test
    fun `persists to disk and reloads (restart recovery)`() {
        val dir = MediaStorageTest.tempDir()
        val s1 = ContextTokenStore(dir)
        s1.put("user-a@im.wechat", "ticket-a")
        s1.put("user-b@im.wechat", "ticket-b")

        // 新实例（模拟重启）恢复
        val s2 = ContextTokenStore(dir)
        assertEquals("ticket-a", s2.get("user-a@im.wechat"))
        assertEquals("ticket-b", s2.get("user-b@im.wechat"))
    }

    @Test
    fun `file layout - dataDir-state-ilink-context-tokens_json`() {
        val dir = MediaStorageTest.tempDir()
        val s = ContextTokenStore(dir)
        s.put("user-a", "ticket-a")
        val path = PlatformFiles.joinPath(dir, "state", "ilink-context-tokens.json")
        assertTrue(PlatformFiles.exists(path))
        val text = PlatformFiles.readBytes(path).decodeToString()
        assertTrue(text.contains("user-a"))
        assertTrue(text.contains("ticket-a"))
    }

    @Test
    fun `snapshot returns copy`() {
        val s = newStore()
        s.put("a", "1")
        val snap = s.snapshot()
        assertEquals(1, snap.size)
        s.put("b", "2")
        assertEquals(1, snap.size) // 快照不被后续写污染
    }

    @Test
    fun `clear empties memory and disk`() {
        val dir = MediaStorageTest.tempDir()
        val s = ContextTokenStore(dir)
        s.put("a", "1")
        s.clear()
        assertNull(s.get("a"))
        assertEquals(0, ContextTokenStore(dir).snapshot().size)
    }

    @Test
    fun `corrupted file recovers to empty`() {
        val dir = MediaStorageTest.tempDir()
        PlatformFiles.writeBytesAtomic(
            PlatformFiles.joinPath(dir, "state", "ilink-context-tokens.json"),
            "!!!".encodeToByteArray(),
        )
        val s = ContextTokenStore(dir)
        assertNull(s.get("anything"))
        // 之后仍可正常写
        s.put("a", "ok")
        assertEquals("ok", ContextTokenStore(dir).get("a"))
    }
}
