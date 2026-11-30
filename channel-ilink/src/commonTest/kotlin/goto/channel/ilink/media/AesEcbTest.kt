package goto.channel.ilink.media

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class AesEcbTest {

    private val key = ByteArray(16) { it.toByte() } // 00 01 .. 0f

    @Test
    fun `padded size formula - boundary cases`() {
        // ceil((n+1)/16)*16
        assertEquals(16L, aesEcbPaddedSize(0L)) // 空明文也补整块（PKCS7 空串密文 16 字节）
        assertEquals(16L, aesEcbPaddedSize(15L))
        assertEquals(32L, aesEcbPaddedSize(16L)) // 16 倍数时补整块
        assertEquals(32L, aesEcbPaddedSize(31L))
        assertEquals(48L, aesEcbPaddedSize(32L))
        assertEquals(1048576L, aesEcbPaddedSize(1_048_575L))
        assertEquals(1_048_592L, aesEcbPaddedSize(1_048_576L))
        // Int 重载与 Long 一致
        assertEquals(16, aesEcbPaddedSize(0))
        assertEquals(32, aesEcbPaddedSize(16))
        // 等价于 Math.ceil((n+1)/16.0)*16
        for (n in 0L..100L) {
            val expected = kotlin.math.ceil((n + 1) / 16.0).toLong() * 16
            assertEquals(expected, aesEcbPaddedSize(n), "n=$n")
        }
    }

    @Test
    fun `encrypt produces padded ciphertext size`() {
        for (n in listOf(0, 1, 15, 16, 17, 31, 32, 100, 1024)) {
            val plaintext = ByteArray(n) { (it * 7 + 3).toByte() }
            val ciphertext = AesEcb.encrypt(plaintext, key)
            assertEquals(aesEcbPaddedSize(n).toLong(), ciphertext.size.toLong(), "n=$n")
            assertEquals(0, ciphertext.size % 16)
        }
    }

    @Test
    fun `round trip - all boundary sizes`() {
        for (n in listOf(0, 1, 15, 16, 17, 31, 32, 33, 255, 256, 257, 4096)) {
            val plaintext = ByteArray(n) { (it * 31 + 11).toByte() }
            val cipher = AesEcb.encrypt(plaintext, key)
            assertEquals(aesEcbPaddedSize(n).toLong(), cipher.size.toLong())
            val plain2 = AesEcb.decrypt(cipher, key)
            assertContentEquals(plaintext, plain2, "n=$n")
        }
    }

    @Test
    fun `round trip - large random-ish buffer (1MB)`() {
        val n = 1024 * 1024
        val plaintext = ByteArray(n) { (it * 2654435761L).toByte() }
        val cipher = AesEcb.encrypt(plaintext, key)
        assertEquals(aesEcbPaddedSize(n.toLong()), cipher.size.toLong())
        assertContentEquals(plaintext, AesEcb.decrypt(cipher, key))
    }
    @Test
    fun `known vector - NIST FIPS-197 appendix C1 (AES-128)`() {
        // key = 000102030405060708090a0b0c0d0e0f
        // plaintext = 00112233445566778899aabbccddeeff
        // single-block cipher = 69c4e0d86a7b0430d8cdb78070b4c55a
        val p = AesKeyCodec.hexToBytes("00112233445566778899aabbccddeeff")
        val k = AesKeyCodec.hexToBytes("000102030405060708090a0b0c0d0e0f")
        val ct = AesEcb.encrypt(p, k)
        // 16 字节明文 → PKCS7 补一整块 0x10（明文侧）→ 密文 32 字节；
        // 第二块是 padding 块的加密结果（954f64f2...，.NET 独立验证），不是裸 0x10。
        assertContentEquals(AesKeyCodec.hexToBytes("69c4e0d86a7b0430d8cdb78070b4c55a"), ct.copyOfRange(0, 16))
        assertEquals(32, ct.size)
        assertContentEquals(AesKeyCodec.hexToBytes("954f64f2e4e86e9eee82d20216684899"), ct.copyOfRange(16, 32))
        assertContentEquals(p, AesEcb.decrypt(ct, k))
    }

    @Test
    fun `decrypt with wrong key fails`() {
        val plaintext = "hello weixin cdn".encodeToByteArray()
        val cipher = AesEcb.encrypt(plaintext, key)
        val wrongKey = ByteArray(16) { 0x55 }
        assertFailsWith<AesKeyException> { AesEcb.decrypt(cipher, wrongKey) }
    }

    @Test
    fun `invalid key length rejected`() {
        val bad = ByteArray(15)
        assertFailsWith<AesKeyException> { AesEcb.encrypt("x".encodeToByteArray(), bad) }
        assertFailsWith<AesKeyException> { AesEcb.decrypt(ByteArray(16), bad) }
    }

    @Test
    fun `decrypt rejects non-block-aligned ciphertext`() {
        assertFailsWith<AesKeyException> { AesEcb.decrypt(ByteArray(17), key) }
        assertFailsWith<AesKeyException> { AesEcb.decrypt(ByteArray(0), key) }
    }

    @Test
    fun `decrypt rejects corrupted padding`() {
        val cipher = AesEcb.encrypt("abc".encodeToByteArray(), key)
        cipher[cipher.size - 1] = 0x00 // padding 长度 0 非法
        assertFailsWith<AesKeyException> { AesEcb.decrypt(cipher, key) }
    }

    @Test
    fun `md5Hex - rfc1321 vectors`() {
        assertEquals("d41d8cd98f00b204e9800998ecf8427e", md5Hex(ByteArray(0)))
        assertEquals("0cc175b9c0f1b6a831c399e269772661", md5Hex("a".encodeToByteArray()))
        assertEquals("900150983cd24fb0d6963f7d28e17f72", md5Hex("abc".encodeToByteArray()))
        assertEquals(
            "57edf4a22be3c955ac49da2e2107b67a",
            md5Hex("12345678901234567890123456789012345678901234567890123456789012345678901234567890".encodeToByteArray()),
        )
    }
}
