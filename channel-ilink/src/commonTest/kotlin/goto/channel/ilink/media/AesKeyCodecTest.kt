package goto.channel.ilink.media

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AesKeyCodecTest {

    private val raw16 = ByteArray(16) { (it * 17 + 5).toByte() }

    @Test
    fun `parseAesKey - base64 of raw 16 bytes (image media_aes_key form)`() {
        val b64 = raw16.encodeBase64()
        val parsed = AesKeyCodec.parseAesKey(b64)
        assertContentEquals(raw16, parsed)
    }

    @Test
    fun `parseAesKey - base64 of 32-char hex string (file-voice-video form)`() {
        val hexStr = AesKeyCodec.bytesToHex(raw16) // 32 hex chars
        val b64 = hexStr.encodeToByteArray().encodeBase64()
        val parsed = AesKeyCodec.parseAesKey(b64)
        assertContentEquals(raw16, parsed)
    }

    @Test
    fun `parseAesKey - both encodings of the same key converge`() {
        val fromRaw = AesKeyCodec.parseAesKey(raw16.encodeBase64())
        val fromHex = AesKeyCodec.parseAesKey(AesKeyCodec.bytesToHex(raw16).encodeToByteArray().encodeBase64())
        assertContentEquals(fromRaw, fromHex)
    }

    @Test
    fun `parseAesKey - rejects wrong lengths`() {
        // 15 字节 raw
        val b64_15 = ByteArray(15).encodeBase64()
        assertFailsWith<AesKeyException> { AesKeyCodec.parseAesKey(b64_15) }
        // 32 字节非 hex ASCII
        val b64_32_nonhex = "x".repeat(32).encodeToByteArray().encodeBase64()
        assertFailsWith<AesKeyException> { AesKeyCodec.parseAesKey(b64_32_nonhex) }
        // 17 字节
        assertFailsWith<AesKeyException> { AesKeyCodec.parseAesKey(ByteArray(17).encodeBase64()) }
        // 非法 base64
        assertFailsWith<AesKeyException> { AesKeyCodec.parseAesKey("!!!not-base64!!!") }
    }

    @Test
    fun `parseAesKey - url-safe and unpadded base64 tolerated`() {
        // 构造一个含 +/ 的 key，转 URL-safe 形式，并去掉 padding
        val key = byteArrayOf(
            0xfb.toByte(), 0xef.toByte(), 0x0e.toByte(), 0x10.toByte(), 0x2a.toByte(),
            0x3b.toByte(), 0x4c.toByte(), 0x5d.toByte(), 0x6e.toByte(), 0x7f.toByte(),
            (-0x10).toByte(), (-0x0f).toByte(), (-0x0e).toByte(), (-0x0d).toByte(),
            (-0x0c).toByte(), (-0x0b).toByte(),
        )
        val std = key.encodeBase64() // 标准 base64，可能含 + / =
        val urlSafe = std.replace('+', '-').replace('/', '_').trimEnd('=')
        assertContentEquals(key, AesKeyCodec.parseAesKey(urlSafe))
    }

    @Test
    fun `resolveImageKey - image_item_aeskey hex takes priority`() {
        val hexKey = "aabbccddeeff00112233445566778899"
        val mediaKey = ByteArray(16) { 1 }.encodeBase64()
        val resolved = AesKeyCodec.resolveImageKey(hexKey, mediaKey)
        assertContentEquals(AesKeyCodec.hexToBytes(hexKey), resolved)
    }

    @Test
    fun `resolveImageKey - falls back to media_aes_key`() {
        val b64 = raw16.encodeBase64()
        val resolved = AesKeyCodec.resolveImageKey(null, b64)
        assertContentEquals(raw16, resolved)
        // 空串 hex key 也走回退
        assertContentEquals(raw16, AesKeyCodec.resolveImageKey("", b64))
    }

    @Test
    fun `resolveImageKey - both missing returns null`() {
        assertNull(AesKeyCodec.resolveImageKey(null, null))
        assertNull(AesKeyCodec.resolveImageKey("", ""))
    }

    @Test
    fun `resolveImageKey - invalid hex key returns null (explicit failure, no silent fallback)`() {
        assertNull(AesKeyCodec.resolveImageKey("zzzz-not-hex", "valid-base64-key"))
        assertNull(AesKeyCodec.resolveImageKey("abc", null)) // 奇数长度 hex
    }

    @Test
    fun `resolveImageKey - normalizes hex to base64 then re-parses (upstream L19-21)`() {
        // 上游：Buffer.from(img.aeskey, "hex").toString("base64") → parseAesKey
        val hex = AesKeyCodec.bytesToHex(raw16)
        val resolved = AesKeyCodec.resolveImageKey(hex, null)
        assertContentEquals(raw16, resolved)
        assertTrue(resolved != null && resolved.size == 16)
    }

    @Test
    fun `hex helpers - round trip and uppercase tolerance`() {
        val bytes = ByteArray(256) { it.toByte() }
        val hex = AesKeyCodec.bytesToHex(bytes)
        assertEquals(512, hex.length)
        // 全小写
        assertTrue(hex.none { it.isUpperCase() })
        assertContentEquals(bytes, AesKeyCodec.hexToBytes(hex))
        // 大写也能解
        assertContentEquals(bytes, AesKeyCodec.hexToBytes(hex.uppercase()))
        // filekey 形态：16 随机字节 → 32 hex
        val filekey = AesKeyCodec.bytesToHex(ByteArray(16) { it.toByte() })
        assertEquals(32, filekey.length)
    }

    @Test
    fun `hexToBytes - rejects odd length and invalid chars`() {
        assertFailsWith<AesKeyException> { AesKeyCodec.hexToBytes("abc") }
        assertFailsWith<AesKeyException> { AesKeyCodec.hexToBytes("zz") }
    }
}
