package goto.channel.ilink.protocol

import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** base_info / client_version / bot_agent 净化 / X-WECHAT-UIN 编码测试（事实锚点：api.js）。 */
@OptIn(ExperimentalEncodingApi::class)
class BaseInfoTest {

    // ------------------------------------------------------------------
    // client_version（0x00MMNNPP）
    // ------------------------------------------------------------------

    @Test
    fun `client version 2_4_10 encodes to 132106`() {
        // 0x0002040A = 132106（CHANNEL-DESIGN §2.1 事实锚点）
        assertEquals(132106, BaseInfo.buildClientVersion("2.4.10"))
        assertEquals("132106", BaseInfo.clientVersionHeader("2.4.10"))
    }

    @Test
    fun `client version 1_0_11 encodes to 65547`() {
        // api.js 注释事实："1.0.11" -> 0x0001000B = 65547
        assertEquals(65547, BaseInfo.buildClientVersion("1.0.11"))
    }

    @Test
    fun `client version handles missing and non-numeric parts`() {
        assertEquals(BaseInfo.buildClientVersion("2.4"), BaseInfo.buildClientVersion("2.4.0"))
        assertEquals(BaseInfo.buildClientVersion("x.y.z"), 0)
        assertEquals(0x00010000, BaseInfo.buildClientVersion("1"))
    }

    // ------------------------------------------------------------------
    // bot_agent 净化
    // ------------------------------------------------------------------

    @Test
    fun `sanitize falls back to OpenClaw for blank input`() {
        assertEquals("OpenClaw", BaseInfo.sanitizeBotAgent(null))
        assertEquals("OpenClaw", BaseInfo.sanitizeBotAgent(""))
        assertEquals("OpenClaw", BaseInfo.sanitizeBotAgent("   "))
        assertEquals("OpenClaw", BaseInfo.sanitizeBotAgent("!!!@@@"))
    }

    @Test
    fun `sanitize keeps valid product tokens`() {
        assertEquals("goto/0.1.0", BaseInfo.sanitizeBotAgent("goto/0.1.0"))
        assertEquals("a/1 b/2", BaseInfo.sanitizeBotAgent("a/1 b/2"))
    }

    @Test
    fun `sanitize drops invalid tokens but keeps valid ones`() {
        assertEquals("good/1.0", BaseInfo.sanitizeBotAgent("bad token!! good/1.0"))
    }

    @Test
    fun `sanitize handles comment attach and detach`() {
        assertEquals("a/1 (comment)", BaseInfo.sanitizeBotAgent("a/1 (comment)"))
        // 非法 product 携带 comment：两者皆弃
        assertEquals("OpenClaw", BaseInfo.sanitizeBotAgent("a! (comment)"))
        // orphan comment 无前置 product → 丢弃；后续合法 product 保留
        assertEquals("b/2", BaseInfo.sanitizeBotAgent("(orphan) b/2"))
    }

    @Test
    fun `sanitize multiword comment`() {
        assertEquals("a/1 (two words)", BaseInfo.sanitizeBotAgent("a/1 (two words)"))
    }

    @Test
    fun `sanitize truncates to 256 bytes by dropping trailing tokens`() {
        val token = "a/1"
        val many = List(150) { token }.joinToString(" ")
        val result = BaseInfo.sanitizeBotAgent(many)
        assertTrue(result.encodeToByteArray().size <= 256, "sanitized length must be <= 256 bytes")
        assertTrue(result.startsWith("$token $token"))
    }

    // ------------------------------------------------------------------
    // X-WECHAT-UIN：随机 uint32 → 十进制字符串 → base64
    // ------------------------------------------------------------------

    @Test
    fun `wechat uin encodes uint32 big endian bytes to decimal base64`() {
        // bytes = 00 01 E2 40 → uint32 = 123456 → "123456" → base64("123456")
        assertEquals(
            Base64.encode("123456".encodeToByteArray()),
            BaseInfo.randomWechatUin { b ->
                b[0] = 0x00.toByte()
                b[1] = 0x01.toByte()
                b[2] = 0xE2.toByte()
                b[3] = 0x40.toByte()
            },
        )
    }

    @Test
    @OptIn(ExperimentalEncodingApi::class)
    fun `wechat uin handles high bit set - no sign extension`() {
        // uint32 = 4294967295（全 1）；错误实现会符号扩展成 -1。
        assertEquals(
            Base64.encode("4294967295".encodeToByteArray()),
            BaseInfo.randomWechatUin { b ->
                b[0] = 0xFF.toByte()
                b[1] = 0xFF.toByte()
                b[2] = 0xFF.toByte()
                b[3] = 0xFF.toByte()
            },
        )
        // 0x80000000 = 2147483648
        assertEquals(
            Base64.encode("2147483648".encodeToByteArray()),
            BaseInfo.randomWechatUin { b ->
                b[0] = 0x80.toByte()
                b[1] = 0
                b[2] = 0
                b[3] = 0
            },
        )
    }

    @Test
    fun `default random uin produces decodable decimal strings`() {
        repeat(20) {
            val header = BaseInfo.randomWechatUin()
            val decoded = Base64.decode(header).decodeToString()
            assertTrue(decoded.all { it in '0'..'9' }, "decoded uin must be decimal: $decoded")
            val value = decoded.toUInt()
            assertTrue(value <= 4294967295u)
        }
    }

    // ------------------------------------------------------------------
    // base_info 组装
    // ------------------------------------------------------------------

    @Test
    fun `build assembles payload with sanitized agent`() {
        val payload = BaseInfo.build("2.4.10", "goto/0.1.0")
        assertEquals("2.4.10", payload.channel_version)
        assertEquals("goto/0.1.0", payload.bot_agent)
        val fallback = BaseInfo.build("2.4.10", null)
        assertEquals("OpenClaw", fallback.bot_agent)
    }

    @Test
    fun `base info dto serializes with snake case field names`() {
        val dto = BaseInfoDto(channel_version = "2.4.10", bot_agent = "OpenClaw")
        val s = IlinkJson.json.encodeToString(BaseInfoDto.serializer(), dto)
        assertTrue(s.contains("\"channel_version\""))
        assertTrue(s.contains("\"bot_agent\""))
    }
}
