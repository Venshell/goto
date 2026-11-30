package goto.channel.ilink.media

import kotlin.test.Test
import kotlin.test.assertEquals

class SilkTranscoderTest {

    @Test
    fun `NoOp returns null`() = kotlinx.coroutines.test.runTest {
        val t = NoOpSilkTranscoder()
        assertEquals(null, t.silkToWav(ByteArray(10)))
        assertEquals(null, t.silkToWav("#!SILK_V3".encodeToByteArray()))
    }

    @Test
    fun `pcmBytesToWav - header layout (44 bytes, 24kHz mono s16le)`() {
        val pcm = ByteArray(10) { it.toByte() }
        val wav = pcmBytesToWav(pcm, SILK_SAMPLE_RATE)
        assertEquals(44 + 10, wav.size)
        // ASCII 头
        assertEquals("RIFF", wav.decodeToString(0, 4))
        assertEquals("WAVE", wav.decodeToString(8, 12))
        assertEquals("fmt ", wav.decodeToString(12, 16))
        assertEquals("data", wav.decodeToString(36, 40))
        // RIFF size = totalSize - 8
        assertEquals(46, readU32LE(wav, 4))
        // fmt chunk size = 16
        assertEquals(16, readU32LE(wav, 16))
        // PCM format = 1
        assertEquals(1, readU16LE(wav, 20))
        // channels = 1
        assertEquals(1, readU16LE(wav, 22))
        // sample rate = 24000
        assertEquals(24000, readU32LE(wav, 24))
        // byte rate = sampleRate * 2
        assertEquals(48000, readU32LE(wav, 28))
        // block align = 2
        assertEquals(2, readU16LE(wav, 32))
        // bits per sample = 16
        assertEquals(16, readU16LE(wav, 34))
        // data size
        assertEquals(10, readU32LE(wav, 40))
        // payload 原样拷贝
        assertEquals(0, wav[44])
        assertEquals(9, wav[53])
    }

    @Test
    fun `pcmBytesToWav - empty payload`() {
        val wav = pcmBytesToWav(ByteArray(0), 24000)
        assertEquals(44, wav.size)
        assertEquals(36, readU32LE(wav, 4)) // riffSize = 44 - 8
        assertEquals(0, readU32LE(wav, 40))
    }

    private fun readU32LE(b: ByteArray, off: Int): Int =
        (b[off].toInt() and 0xff) or
            ((b[off + 1].toInt() and 0xff) shl 8) or
            ((b[off + 2].toInt() and 0xff) shl 16) or
            ((b[off + 3].toInt() and 0xff) shl 24)

    private fun readU16LE(b: ByteArray, off: Int): Int =
        (b[off].toInt() and 0xff) or ((b[off + 1].toInt() and 0xff) shl 8)
}
