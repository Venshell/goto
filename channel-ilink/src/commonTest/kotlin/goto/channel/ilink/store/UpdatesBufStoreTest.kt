package goto.channel.ilink.store

import goto.channel.ilink.media.MediaStorageTest
import goto.channel.ilink.media.PlatformFiles
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class UpdatesBufStoreTest {

    private fun newStore(): UpdatesBufStore = UpdatesBufStore(MediaStorageTest.tempDir())

    @Test
    fun `load missing returns null`() {
        assertNull(newStore().load())
    }

    @Test
    fun `save and load round trip`() {
        val s = newStore()
        s.save("cursor-blob-xyz")
        assertEquals("cursor-blob-xyz", s.load())
    }

    @Test
    fun `empty buf is persisted explicitly (reset semantics)`() {
        val s = newStore()
        s.save("old")
        s.save("")
        assertEquals("", s.load())
    }

    @Test
    fun `file layout - dataDir-state-ilink-sync_json with get_updates_buf key`() {
        val dir = MediaStorageTest.tempDir()
        val s = UpdatesBufStore(dir)
        s.save("buf-1")
        val path = PlatformFiles.joinPath(dir, "state", "ilink-sync.json")
        assertTrue(PlatformFiles.exists(path))
        val text = PlatformFiles.readBytes(path).decodeToString()
        assertTrue(text.contains("\"get_updates_buf\""))
        assertTrue(text.contains("buf-1"))
    }

    @Test
    fun `load corrupted returns null`() {
        val dir = MediaStorageTest.tempDir()
        val s = UpdatesBufStore(dir)
        PlatformFiles.writeBytesAtomic(
            PlatformFiles.joinPath(dir, "state", "ilink-sync.json"),
            "corrupted".encodeToByteArray(),
        )
        assertNull(s.load())
    }

    @Test
    fun `overwritten buf keeps latest (crash-safe atomic write)`() {
        val s = newStore()
        repeat(50) { s.save("buf-$it") }
        assertEquals("buf-49", s.load())
    }
}
