package goto.channel.ilink.store

import goto.channel.ilink.media.MediaStorageTest
import goto.channel.ilink.media.PlatformFiles
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class CredentialStoreTest {

    private fun newStore(): CredentialStore = CredentialStore(MediaStorageTest.tempDir())

    private val cred = CredentialStore.StoredCredential(
        accountId = "hex@im.bot",
        baseUrl = "https://ilinkai.weixin.qq.com",
        ownerPeerId = "wxid_abc@im.wechat",
        tokenCipher = "tok-123",
        keySource = CredentialStore.StoredCredential.KEY_SOURCE_PLAIN_DEV,
    )

    @Test
    fun `save and load round trip`() {
        val s = newStore()
        s.save(cred)
        val loaded = s.load()!!
        assertEquals("hex@im.bot", loaded.accountId)
        assertEquals("https://ilinkai.weixin.qq.com", loaded.baseUrl)
        assertEquals("wxid_abc@im.wechat", loaded.ownerPeerId)
        assertEquals("tok-123", loaded.token) // plain-dev：token 即明文
        assertEquals("plain-dev", loaded.keySource)
        assertTrue(loaded.savedAt?.startsWith("20") == true, "savedAt=${loaded.savedAt}")
    }

    @Test
    fun `savedAt preserved when provided`() {
        val s = newStore()
        s.save(cred.copy(savedAt = "2026-11-29T15:04:05Z"))
        assertEquals("2026-11-29T15:04:05Z", s.load()!!.savedAt)
    }

    @Test
    fun `file layout - dataDir-credentials-ilink-account_json`() {
        val dir = MediaStorageTest.tempDir()
        val s = CredentialStore(dir)
        s.save(cred)
        val path = PlatformFiles.joinPath(dir, "credentials", "ilink-account.json")
        assertTrue(PlatformFiles.exists(path), path)
        val text = PlatformFiles.readBytes(path).decodeToString()
        // §2.9 字段名（snake_case）
        assertTrue(text.contains("\"account_id\""))
        assertTrue(text.contains("\"base_url\""))
        assertTrue(text.contains("\"owner_peer_id\""))
        assertTrue(text.contains("\"token_cipher\""))
        assertTrue(text.contains("\"key_source\""))
        assertTrue(text.contains("\"saved_at\""))
    }

    @Test
    fun `load missing returns null`() {
        assertNull(newStore().load())
    }

    @Test
    fun `load corrupted json returns null (no throw)`() {
        val dir = MediaStorageTest.tempDir()
        val s = CredentialStore(dir)
        val path = PlatformFiles.joinPath(dir, "credentials", "ilink-account.json")
        PlatformFiles.writeBytesAtomic(path, "{not valid json!!".encodeToByteArray())
        assertNull(s.load())
    }

    @Test
    fun `clear removes credential`() {
        val s = newStore()
        s.save(cred)
        assertTrue(s.exists())
        assertTrue(s.clear())
        assertFalse(s.exists())
        assertNull(s.load())
    }

    @Test
    fun `second save overwrites (no duplicates)`() {
        val s = newStore()
        s.save(cred)
        s.save(cred.copy(tokenCipher = "tok-456"))
        assertEquals("tok-456", s.load()!!.token)
    }
}
