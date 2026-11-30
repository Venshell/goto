package goto.channel.ilink.protocol

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * uint64 安全 JSON 解析（对齐 `api.js parseWeixinApiJson` 语义）。
 *
 * 事实（CHANNEL-DESIGN §2.1 / api.js）：服务端把 `message_id` / `msg_id` / `svr_id` 三个键的值
 * 作为 uint64 数字下发；直接 JSON 解析会丢精度（> 2^53）。上游在 `JSON.parse` 前用流式扫描器
 * 给这三个键的裸数字值加引号（仅改写对象属性值，不改写字符串内容）。本实现为该扫描器的
 * Kotlin 等价移植；DTO 中这三个字段一律声明为 String。
 */
object IlinkJson {

    /** 需要无损处理的 uint64 字段（api.js `LOSSLESS_ID_FIELDS`）。 */
    val LOSSLESS_ID_FIELDS: Set<String> = setOf("message_id", "msg_id", "svr_id")

    /** 宽松 JSON 实例（与 IlinkConfig.json 同构；独立实例便于单测与扫描器的键名解码）。 */
    val json: Json = Json {
        ignoreUnknownKeys = true
        isLenient = true
    }

    /** 解析为 [JsonObject]：先做 uint64 数字加引号前置处理，再交给 JSON 解析。 */
    fun parse(rawText: String): JsonObject = json.parseToJsonElement(scan(rawText)).jsonObject

    /**
     * 扫描原文，对 [LOSSLESS_ID_FIELDS] 三个键的裸整数值加引号，返回改写后的 JSON 文本。
     *
     * 语义细节（与上游逐行对齐）：
     * - 字符串 token（含转义）整体消费后再检查其后续字符是否为 `:`，因此字符串内部的
     *   `"message_id":123` 形态文本不会被误改写；
     * - 键名经 JSON 字符串解码后比对（`\u006dessage_id` 也命中）；
     * - 值为负数（`-123`）时同样加引号；值不是裸整数（字符串/null/数组等）时原样保留；
     * - 值带小数/指数时上游会产生非法 JSON 并解析失败，本实现行为一致（这些键实际恒为整数）。
     */
    fun scan(rawText: String): String {
        val out = StringBuilder(rawText.length + 32)
        var index = 0
        while (index < rawText.length) {
            if (rawText[index] != '"') {
                out.append(rawText[index])
                index++
                continue
            }
            // 消费完整字符串 token（含转义处理）
            val stringStart = index
            index++
            var escaped = false
            while (index < rawText.length) {
                val ch = rawText[index]
                index++
                when {
                    escaped -> escaped = false
                    ch == '\\' -> escaped = true
                    ch == '"' -> break
                }
            }
            out.append(rawText, stringStart, index)
            // 仅当紧随（跳过空白）的是冒号（即对象属性键）才检查键名
            var cursor = index
            while (cursor < rawText.length && isJsonWhitespace(rawText[cursor])) cursor++
            if (cursor >= rawText.length || rawText[cursor] != ':') continue
            val key = runCatching {
                json.parseToJsonElement(rawText.substring(stringStart, index)).jsonPrimitive.content
            }.getOrNull()
            if (key == null || key !in LOSSLESS_ID_FIELDS) continue
            // 命中：输出 `key` 与 `:`（含其间空白），然后检查值是否为裸整数
            out.append(rawText, index, cursor + 1)
            index = cursor + 1
            while (index < rawText.length && isJsonWhitespace(rawText[index])) {
                out.append(rawText[index])
                index++
            }
            val numberStart = index
            if (index < rawText.length && rawText[index] == '-') index++
            val digitsStart = index
            while (index < rawText.length && rawText[index] in '0'..'9') index++
            if (index > digitsStart) {
                out.append('"')
                out.append(rawText, numberStart, index)
                out.append('"')
            } else {
                index = numberStart
            }
        }
        return out.toString()
    }

    /** JSON 合法空白（RFC 8259），比 JS `/\s/` 收窄为规范集合，行为对 JSON 输入等价。 */
    private fun isJsonWhitespace(c: Char): Boolean = c == ' ' || c == '\t' || c == '\r' || c == '\n'
}
