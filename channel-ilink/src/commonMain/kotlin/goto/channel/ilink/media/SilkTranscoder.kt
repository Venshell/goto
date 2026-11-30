package goto.channel.ilink.media

import co.touchlab.kermit.Logger

/**
 * SILK → WAV 转码接口（CHANNEL-DESIGN §2.8 / M0 决策）。
 *
 * 上游用 silk-wasm（Node 生态）解码 24kHz → pcm_s16le mono → 44 字节 WAV 头包装。
 * JVM/Android 侧 SILK 解码选型为 UNKNOWN（U11），M0 提供接口 + NoOp：
 * 返回 null → 保存原始 .silk（mime audio/silk）并使用 voice_item.text（渠道 ASR）。
 * 真实转码器作为 M1+ 的独立平台实现。
 */
interface SilkTranscoder {
    /**
     * SILK 裸流 → WAV（24000Hz mono s16le）。
     * @return WAV 字节；转码器不可用或解码失败返回 null（调用方回退存 .silk）。
     */
    suspend fun silkToWav(silk: ByteArray): ByteArray?
}

/** M0 实现：恒返回 null（不转码）。 */
class NoOpSilkTranscoder : SilkTranscoder {
    override suspend fun silkToWav(silk: ByteArray): ByteArray? {
        LOG.d { "SilkTranscoder: NoOp (${silk.size} bytes), keep raw silk" }
        return null
    }

    companion object {
        private val LOG = Logger.withTag("ilink")
    }
}

/**
 * 纯函数：pcm_s16le mono 包装为 44 字节 WAV 头容器（silk-transcode.js `pcmBytesToWav`）。
 * 公开以便 M1+ 平台转码器复用与单测 golden 校验。
 */
fun pcmBytesToWav(pcm: ByteArray, sampleRate: Int): ByteArray {
    val totalSize = 44 + pcm.size
    val buf = ByteArray(totalSize)
    var off = 0
    fun putAscii(s: String) {
        for (c in s) buf[off++] = c.code.toByte()
    }
    fun putU32LE(v: Int) {
        buf[off++] = (v and 0xff).toByte()
        buf[off++] = ((v ushr 8) and 0xff).toByte()
        buf[off++] = ((v ushr 16) and 0xff).toByte()
        buf[off++] = ((v ushr 24) and 0xff).toByte()
    }
    fun putU16LE(v: Int) {
        buf[off++] = (v and 0xff).toByte()
        buf[off++] = ((v ushr 8) and 0xff).toByte()
    }
    putAscii("RIFF")
    putU32LE(totalSize - 8)
    putAscii("WAVE")
    putAscii("fmt ")
    putU32LE(16) // fmt chunk size
    putU16LE(1) // PCM format
    putU16LE(1) // mono
    putU32LE(sampleRate)
    putU32LE(sampleRate * 2) // byte rate（mono 16-bit）
    putU16LE(2) // block align
    putU16LE(16) // bits per sample
    putAscii("data")
    putU32LE(pcm.size)
    pcm.copyInto(buf, off)
    return buf
}

/** Weixin 语音默认采样率。 */
const val SILK_SAMPLE_RATE = 24_000
