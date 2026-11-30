package goto.channel.ilink.media

import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi

/**
 * aes_key 双编码解析（CHANNEL-DESIGN §2.4 关键事实；对齐 cdn/pic-decrypt.js `parseAesKey`）。
 *
 * 野外见到的两种编码：
 * - `base64(原始 16 字节)` → 图片 `media.aes_key` 的形态；
 * - `base64(32 位 ASCII hex)` → file/voice/video 的形态：base64 解码得 32 个 hex 字符，再 hex-decode 得 16 字节。
 *
 * 两种都兼容；解码长度既非 16 亦非合法 hex-32 → 抛 [AesKeyException]。
 */
@OptIn(ExperimentalEncodingApi::class)
object AesKeyCodec {

    /**
     * 解析 CDNMedia.aes_key（base64 形态）为 16 字节原始密钥。
     */
    fun parseAesKey(aesKeyBase64: String): ByteArray {
        val decoded = runCatching { decodeBase64Loose(aesKeyBase64) }
            .getOrElse { throw AesKeyException("aes_key is not valid base64: ${aesKeyBase64.length} chars") }
        if (decoded.size == 16) return decoded
        if (decoded.size == 32) {
            val ascii = decoded.toString(Charsets.US_ASCII)
            if (ascii.length == 32 && ascii.all { it.isHexDigit() }) {
                return hexToBytes(ascii)
            }
        }
        throw AesKeyException(
            "aes_key must decode to 16 raw bytes or 32-char hex string, got ${decoded.size} bytes",
        )
    }

    /**
     * 入站图片特例：`image_item.aeskey`（键名不同、值为 hex 字符串）优先于 `media.aes_key`。
     * 对齐 media-download.js L19-21：`Buffer.from(img.aeskey, "hex").toString("base64")`
     * 归一成 base64 后仍走 [parseAesKey]。
     *
     * @param imageItemHexKey image_item.aeskey（hex 字符串，可空）
     * @param mediaAesKey media.aes_key（base64 形态，可空）
     * @return 16 字节原始密钥；两个来源都缺失/非法组合时返回 null（调用方降级为明文下载）。
     */
    fun resolveImageKey(imageItemHexKey: String?, mediaAesKey: String?): ByteArray? {
        if (!imageItemHexKey.isNullOrBlank()) {
            val normalized = runCatching { hexToBytes(imageItemHexKey.trim()) }
                .getOrNull()
                ?.encodeBase64()
            if (normalized != null) {
                return runCatching { parseAesKey(normalized) }.getOrNull()
            }
            // hex 非法时按上游行为不回退：上游 Buffer.from(非法hex,"hex") 会截断出错误字节，
            // 我们选择显式失败优于静默错钥 —— 返回 null 交给调用方走明文/降级路径。
            return null
        }
        if (mediaAesKey.isNullOrBlank()) return null
        return runCatching { parseAesKey(mediaAesKey) }.getOrNull()
    }

    /** 32 位小写 hex（与 getuploadurl.aeskey / filekey 形态一致）。 */
    fun bytesToHex(bytes: ByteArray): String = buildString(bytes.size * 2) {
        for (b in bytes) {
            val v = b.toInt() and 0xff
            append(HEX[v ushr 4])
            append(HEX[v and 0x0f])
        }
    }

    fun hexToBytes(hex: String): ByteArray {
        val h = hex.trim()
        if (h.length % 2 != 0) throw AesKeyException("hex string must have even length: ${h.length}")
        val out = ByteArray(h.length / 2)
        for (i in out.indices) {
            val hi = h[i * 2].hexDigitValueOrNull()
                ?: throw AesKeyException("invalid hex char at $i*2")
            val lo = h[i * 2 + 1].hexDigitValueOrNull()
                ?: throw AesKeyException("invalid hex char at ${i * 2}+1")
            out[i] = ((hi shl 4) or lo).toByte()
        }
        return out
    }

    private val HEX = "0123456789abcdef"

    private fun Char.isHexDigit(): Boolean = this in '0'..'9' || this in 'a'..'f' || this in 'A'..'F'

    private fun Char.hexDigitValueOrNull(): Int? = when (this) {
        in '0'..'9' -> this - '0'
        in 'a'..'f' -> this - 'a' + 10
        in 'A'..'F' -> this - 'A' + 10
        else -> null
    }

    /**
     * 宽松 base64 解码：容忍缺 padding 与无换行的 URL-safe 变体（`-`→`+`，`_`→`/`）。
     * js `Buffer.from(s, "base64")` 对这两类都宽容；kotlin.io.encoding.Base64 默认严格。
     */
    private fun decodeBase64Loose(input: String): ByteArray {
        var s = input.trim().replace('-', '+').replace('_', '/')
        // js 会忽略非法字符并按余数补齐 padding；这里只处理最常见的缺 padding 情形。
        val rem = s.length % 4
        if (rem == 1) throw AesKeyException("base64 length mod 4 == 1")
        if (rem == 2) s += "=="
        if (rem == 3) s += "="
        return Base64.decode(s)
    }
}
