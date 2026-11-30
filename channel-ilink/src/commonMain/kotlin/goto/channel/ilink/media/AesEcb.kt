package goto.channel.ilink.media

import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi

/**
 * AES-128-ECB + PKCS7 加解密（CHANNEL-DESIGN §2.4；对齐 cdn/aes-ecb.js）。
 *
 * - 密钥恒 16 字节。
 * - 密文尺寸 = ceil((n+1)/16)*16（PKCS7：明文 n 为 16 倍数时补整块 16 字节；否则补到 16 边界）。
 * - JVM 用 javax.crypto：`AES/ECB/PKCS5Padding` 在 16 字节块上与 PKCS7 等效。
 *
 * commonMain 用 expect/actual 留口；jvmMain 的 actual 见 media/PlatformJvm.kt。
 */
expect object AesEcb {
    /** AES-128-ECB + PKCS7 加密整段明文。密钥必须 16 字节。 */
    fun encrypt(plaintext: ByteArray, key: ByteArray): ByteArray

    /** AES-128-ECB + PKCS7 解密（去除填充）；密文必须为 16 的倍数且填充合法。 */
    fun decrypt(ciphertext: ByteArray, key: ByteArray): ByteArray
}

/** 平台未提供所需加密原语时抛出。 */
class CryptoUnavailableException(message: String, cause: Throwable? = null) : Exception(message, cause)

/** 密钥长度非法 / 填充非法 / 解密失败（错钥等）。 */
class AesKeyException(message: String, cause: Throwable? = null) : Exception(message, cause)

/** 明文 MD5 hex 摘要（getuploadurl.rawfilemd5 用）。 */
expect fun md5Hex(bytes: ByteArray): String

/**
 * PKCS7 密文尺寸公式（aes-ecb.js `aesEcbPaddedSize`）：
 * `ceil((n+1)/16)*16`。n 为 16 倍数时补一整块；否则补到 16 边界。
 * getuploadurl.filesize / image_item.mid_size / video_item.video_size 均为此值。
 */
fun aesEcbPaddedSize(plaintextSize: Long): Long = ((plaintextSize + 1 + 15) / 16) * 16

/** Int 便捷重载。 */
fun aesEcbPaddedSize(plaintextSize: Int): Int = aesEcbPaddedSize(plaintextSize.toLong()).toInt()

@OptIn(ExperimentalEncodingApi::class)
fun ByteArray.encodeBase64(): String = Base64.encode(this)

/** 宽松 base64 解码（容忍缺 padding / URL-safe 变体），见 [AesKeyCodec]。 */
@OptIn(ExperimentalEncodingApi::class)
fun String.decodeBase64(): ByteArray = Base64.decode(this)
