package goto.channel.ilink.protocol

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject

/**
 * uint64 安全解析测试（对齐 api.js parseWeixinApiJson 语义 + §3.4 测试矩阵）。
 *
 * 覆盖：
 * - >2^53 的 message_id/msg_id/svr_id 数字值保留为精确字符串（JS 双精度必丢精度）；
 * - 字符串内部同名文本不被误改写；
 * - 三个键之外的数字键（如 seq/create_time_ms）不改写；
 * - 嵌套对象/数组中的同名键均命中；
 * - 负数、字符串值、null 值原样保留。
 */
class IlinkJsonTest {

    /** 2^53：JS Number.MAX_SAFE_INTEGER 边界。 */
    private val twoPow53 = "9007199254740992"

    /** 2^64 - 1：uint64 上限。 */
    private val uint64Max = "18446744073709551615"

    private fun parseToJson(text: String): JsonObject = Json.parseToJsonElement(IlinkJson.scan(text)).jsonObject

    private fun assertStringField(obj: JsonObject, key: String, expected: String) {
        val v = obj[key] as? JsonPrimitive
        assertTrue(v != null && v.isString, "expected string value for key $key, got ${obj[key]}")
        assertEquals(expected, v!!.content)
    }

    @Test
    fun `uint64 max value preserved as exact string - message_id`() {
        val raw = """{"ret":0,"message_id":$uint64Max}"""
        val obj = parseToJson(raw)
        assertStringField(obj, "message_id", uint64Max)
    }

    @Test
    fun `uint64 max value preserved - msg_id and svr_id`() {
        val raw = """{"msg_id":$uint64Max,"svr_id":$uint64Max}"""
        val obj = parseToJson(raw)
        assertStringField(obj, "msg_id", uint64Max)
        assertStringField(obj, "svr_id", uint64Max)
    }

    @Test
    fun `above 2pow53 precision preserved`() {
        val raw = """{"message_id":$twoPow53}"""
        val obj = parseToJson(raw)
        assertStringField(obj, "message_id", twoPow53)
    }

    @Test
    fun `small numeric id still becomes string - semantics match upstream`() {
        // 上游对键命中即加引号，无论数值大小（JSON.parse 后均为字符串）。
        val raw = """{"message_id":123}"""
        val obj = parseToJson(raw)
        assertStringField(obj, "message_id", "123")
    }

    @Test
    fun `string value for id keys is not rewrapped`() {
        val raw = """{"message_id":"123"}"""
        val obj = parseToJson(raw)
        assertStringField(obj, "message_id", "123")
    }

    @Test
    fun `text inside string values is never rewritten`() {
        // 字符串内部出现 "message_id":123 形态文本：不得被改写。
        val raw = """{"text":"prefix \"message_id\":123 suffix","ret":0}"""
        val obj = parseToJson(raw)
        assertStringField(obj, "text", """prefix "message_id":123 suffix""")
    }

    @Test
    fun `string containing quoted id-looking text survives`() {
        val raw = """{"errmsg":"bad field message_id:123 near end"}"""
        val obj = parseToJson(raw)
        assertStringField(obj, "errmsg", "bad field message_id:123 near end")
    }

    @Test
    fun `other numeric keys are not rewritten`() {
        val raw = """{"seq":42,"create_time_ms":1712345678901,"ret":0}"""
        val obj = Json.parseToJsonElement(IlinkJson.scan(raw)).jsonObject
        assertEquals(JsonPrimitive(42), obj["seq"])
        assertEquals(JsonPrimitive(1712345678901L), obj["create_time_ms"])
    }

    @Test
    fun `nested message_id and svr_id preserved as strings`() {
        val raw = """
            {"ret":0,"msgs":[{"message_id":$uint64Max,
              "item_list":[{"type":1,"ref_msg":{"svr_id":$twoPow53,"message_item":{"msg_id":$uint64Max}}}]}]}
        """.trimIndent()
        val resp = IlinkJson.json.decodeFromString(GetUpdatesResp.serializer(), IlinkJson.parse(raw).toString())
        val msg = resp.msgs.single()
        assertEquals(uint64Max, msg.message_id)
        val ref = msg.item_list.single().ref_msg!!
        assertEquals(twoPow53, ref.svr_id)
        assertEquals(uint64Max, ref.message_item?.msg_id)
    }
    @Test
    fun `negative number preserved and quoted`() {
        val raw = """{"message_id":-12}"""
        val obj = parseToJson(raw)
        assertStringField(obj, "message_id", "-12")
    }

    @Test
    fun `null value untouched`() {
        val raw = """{"message_id":null}"""
        val obj = parseToJson(raw)
        assertTrue(obj["message_id"] is kotlinx.serialization.json.JsonNull)
    }

    @Test
    fun `unicode escaped key form also matches`() {
        // \u006d = m：键名经 JSON 解码后比对（api.js JSON.parse(stringToken) 语义）
        val raw = """{"\u006dessage_id":$uint64Max}"""
        val obj = parseToJson(raw)
        assertStringField(obj, "message_id", uint64Max)
    }

    @Test
    fun `whitespace between key and value tolerated`() {
        val raw = """{"message_id" :   $uint64Max}"""
        val obj = parseToJson(raw)
        assertStringField(obj, "message_id", uint64Max)
    }

    @Test
    fun `full getupdates response parses with string ids`() {
        val raw = """
            {"ret":0,"errmsg":"","msgs":[{"message_id":$uint64Max,"from_user_id":"a@im.wechat",
              "item_list":[{"type":1,"text_item":{"text":"hello"}}],
              "context_token":"CT","create_time_ms":1712345678901,"seq":7,"session_id":"S"}],
             "get_updates_buf":"BUF","longpolling_timeout_ms":35000}
        """.trimIndent()
        val resp = IlinkJson.json.decodeFromString(GetUpdatesResp.serializer(), IlinkJson.parse(raw).toString())
        assertEquals(0, resp.ret)
        assertEquals(uint64Max, resp.msgs.single().message_id)
        assertEquals("hello", resp.msgs.single().item_list.single().text_item?.text)
        assertEquals("BUF", resp.get_updates_buf)
        assertEquals(35000L, resp.longpolling_timeout_ms)
    }

    @Test
    fun `sendmessage response message_id uint64 as string`() {
        val raw = """{"ret":0,"message_id":$uint64Max}"""
        val resp = IlinkJson.json.decodeFromString(SendMessageResp.serializer(), IlinkJson.parse(raw).toString())
        assertEquals(uint64Max, resp.message_id)
    }

    @Test
    fun `scan is idempotent`() {
        val raw = """{"message_id":$uint64Max,"msg_id":123,"svr_id":"x","seq":1}"""
        val once = IlinkJson.scan(raw)
        assertEquals(once, IlinkJson.scan(once))
    }
}
