package goto.channel.ilink.media

import co.touchlab.kermit.Logger
import goto.channel.LocalMediaFile

/**
 * 入站媒体落盘：`{dataDir}/media/inbound/{ulid}.{ext}`（CHANNEL-DESIGN §2.8/§2.9）。
 * 上限 100MB（media-download.js WEIXIN_MEDIA_MAX_BYTES）。
 *
 * ULID 生成：48bit 时间戳 + 80bit 随机 → 26 位 Crockford base32（commonMain 纯实现，
 * 依赖注入 [RandomSource] 便于测试；时间戳由 [nowEpochMs] 提供）。
 */
class MediaStorage(
    private val dataDir: String,
    private val random: RandomSource = RandomSource.Default,
) {
    private val log = Logger.withTag("ilink")

    /** 入站目录：{dataDir}/media/inbound。 */
    val inboundDir: String by lazy {
        val dir = PlatformFiles.joinPath(dataDir, "media", "inbound")
        PlatformFiles.mkdirs(dir)
        dir
    }

    /**
     * 保存入站媒体明文。
     * @param mime 决定扩展名；null → 按 octet-stream（.bin）。
     * @param suggestedName 保留原始文件名（仅 file_item.file_name 用；扩展名不在已知表时回落 mime 推断）。
     * @throws MediaTooLargeException 超过 100MB。
     */
    fun saveInbound(plaintext: ByteArray, mime: String?, suggestedName: String?): LocalMediaFile {
        if (plaintext.size.toLong() > MAX_INBOUND_MEDIA_BYTES) {
            throw MediaTooLargeException("inbound media ${plaintext.size} exceeds $MAX_INBOUND_MEDIA_BYTES")
        }
        val ext = suggestedName?.let { MimeMap.extensionOf(it) }
            ?.takeIf { it.isNotEmpty() && it in MimeMap.knownExtensions }
            ?: MimeMap.getExtensionFromMime(mime ?: MimeMap.DEFAULT_MIME)
        val name = ulid() + ext
        val path = PlatformFiles.joinPath(inboundDir, name)
        PlatformFiles.writeBytesAtomic(path, plaintext)
        log.d { "media saved: $path (${plaintext.size} bytes, ext=$ext)" }
        return LocalMediaFile(
            path = path,
            mime = mime ?: MimeMap.DEFAULT_MIME,
            sizeBytes = plaintext.size.toLong(),
        )
    }

    /** 读回本地媒体文件（上传回显等场景）。 */
    fun readFile(file: LocalMediaFile): ByteArray = PlatformFiles.readBytes(file.path)

    /**
     * ULID：26 字符 Crockford base32（48bit 毫秒时间戳 + 80bit 随机）。
     *
     * 编码按 LSB 对齐 5bit 分组（char25 = bits 0..4，char0 = bits 125..127 仅 3bit 有效），
     * 即 char[i] = (V ushr (125 - 5*i)) & 0x1f，V 为 16 字节大端 128bit 整数。
     */
    fun ulid(): String {
        val bytes = ByteArray(16)
        val ts = nowEpochMs()
        bytes[0] = ((ts ushr 40) and 0xff).toByte()
        bytes[1] = ((ts ushr 32) and 0xff).toByte()
        bytes[2] = ((ts ushr 24) and 0xff).toByte()
        bytes[3] = ((ts ushr 16) and 0xff).toByte()
        bytes[4] = ((ts ushr 8) and 0xff).toByte()
        bytes[5] = (ts and 0xff).toByte()
        random.nextBytes(bytes, 6, 16)
        var hi = 0UL
        var lo = 0UL
        for (i in 0 until 8) hi = (hi shl 8) or (bytes[i].toLong() and 0xff).toULong()
        for (i in 8 until 16) lo = (lo shl 8) or (bytes[i].toLong() and 0xff).toULong()
        val out = CharArray(26)
        for (i in 0 until 26) {
            val s = 125 - 5 * i
            val v: ULong = when {
                s >= 64 -> (hi shr (s - 64)) and 0x1fUL
                s + 4 <= 63 -> (lo shr s) and 0x1fUL
                else -> ((lo shr s) or (hi shl (64 - s))) and 0x1fUL // s == 60 的跨界组
            }
            out[i] = CROCKFORD[v.toInt()]
        }
        return String(out)
    }

    companion object {
        /** media-download.js WEIXIN_MEDIA_MAX_BYTES。 */
        const val MAX_INBOUND_MEDIA_BYTES: Long = 100L * 1024 * 1024

        private const val CROCKFORD = "0123456789ABCDEFGHJKMNPQRSTVWXYZ"
    }
}

/** 超过入站 100MB 上限。 */
class MediaTooLargeException(message: String) : Exception(message)

/** 随机源抽象（便于测试注入固定序列）。 */
interface RandomSource {
    fun nextBytes(bytes: ByteArray, fromIndex: Int, toIndex: Int)

    companion object {
        val Default: RandomSource = object : RandomSource {
            override fun nextBytes(bytes: ByteArray, fromIndex: Int, toIndex: Int) {
                kotlin.random.Random.Default.nextBytes(bytes, fromIndex, toIndex)
            }
        }
    }
}
