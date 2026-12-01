package goto.gateway

import com.goto.memory.MemoryEngine
import com.goto.memory.model.Confidence
import com.goto.memory.model.CorePeerId
import com.goto.memory.model.MemoryDraft
import com.goto.memory.model.MemoryKind
import com.goto.memory.model.MessageId
import com.goto.memory.model.RetrievalQuery
import com.goto.memory.model.SessionId
import com.goto.memory.llm.ToolDefinition
import com.goto.memory.llm.ToolFunction
import goto.channel.InboundMessage
import goto.channel.OutboundMessage
import goto.channel.ContentPart
import goto.channel.PeerId
import goto.channel.SendReceipt
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.put
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * Memory Tools 装配与分发（Q7/Q8 通道 2）。
 * tool 定义来自 core（MEMORY-DESIGN §6 schema），分发到 MemoryEngine。
 * 返回统一信封 {ok, data|error} 的 JSON 字符串（模型消费）。
 */
class MemoryToolHandlers(private val engine: MemoryEngine) {

    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    /** 四个 tools 的 OpenAI 兼容定义（§6 schema 照搬，中文 description 即行为约束）。 */
    val definitions: List<ToolDefinition> = listOf(
        ToolDefinition(
            type = "function",
            function = ToolFunction(
                name = "memory_save",
                description = "在后台保存一条关于用户的长期事实。仅当用户用第一人称明确陈述了稳定、长期有效的信息" +
                    "（身份、健康、长期偏好、重要关系、正在进行的长期计划）时调用。" +
                    "一次性事务、临时状态、需要推理才能得出的结论、不确定的内容一律不要调用。" +
                    "这是后台动作：调用后不要在回复里提及你保存了什么，也不要告知用户你做了这个动作。",
                parametersJson = PARAMETERS_SAVE,
            ),
        ),
        ToolDefinition(
            type = "function",
            function = ToolFunction(
                name = "memory_search",
                description = "在长期记忆库中做语义+全文混合检索。用于回答「用户之前说过/经历过什么」类问题，" +
                    "或核对某个想法是否已有相关记忆。返回按相关度排序的记忆列表，含内容、类型、可靠程度与时间。" +
                    "普通闲聊不要调用。",
                parametersJson = PARAMETERS_SEARCH,
            ),
        ),
        ToolDefinition(
            type = "function",
            function = ToolFunction(
                name = "memory_about_user",
                description = "查询用户画像摘要：身份背景、长期偏好、日常习惯、观点历史、重要人际关系。" +
                    "在需要个性化回复、开场破冰、回顾用户近况时使用。无参数调用返回整体画像；" +
                    "给定 aspect 则返回该侧面的细节、相关记忆与来源。",
                parametersJson = PARAMETERS_ABOUT,
            ),
        ),
        ToolDefinition(
            type = "function",
            function = ToolFunction(
                name = "memory_provenance",
                description = "追溯一条记忆的来源：它来自哪些原始消息、经历过哪些版本变化、是事实还是推断。" +
                    "当用户质疑「你为什么认为/记得…」，或你在引用某条记忆前需要核实依据时调用。",
                parametersJson = PARAMETERS_PROVENANCE,
            ),
        ),
    )

    /** 分发一次 tool 调用，返回给模型的 JSON 结果字符串。 */
    suspend fun execute(
        name: String,
        argumentsJson: String,
        peerId: CorePeerId,
        sessionId: SessionId?,
        now: Long = System.currentTimeMillis(),
    ): String {
        val args: JsonObject = runCatching { json.parseToJsonElement(argumentsJson).jsonObject }
            .getOrElse { return envelope(ok = false, error = "arguments 不是合法 JSON: ${it.message}") }
        return when (name) {
            "memory_save" -> runTool(args) {
                val content = requireString(args, "content")
                val kind = requireEnum(args, "kind", MemoryKind.entries.map { it.name.lowercase() })
                val tags = requireStringArray(args, "tags", 1, 5)
                val draft = MemoryDraft(
                    content = content,
                    kind = MemoryKind.valueOf(kind.uppercase()),
                    confidence = Confidence.USER_STATED, // 模型转述一律 user_stated，仍走整理校验
                    importance = (args["importance"]?.jsonPrimitive?.content?.toFloatOrNull() ?: 0.6f)
                        .coerceIn(0f, 1f),
                    tags = tags,
                    sourceMessageIds = emptyList(),
                    draftReason = "chat model save",
                )
                val r = engine.saveFromTool(peerId, draft, sessionId, now)
                mapOf(
                    "memory_id" to (r.memoryId?.value ?: null),
                    "action" to r.action,
                    "note" to r.rationale,
                )
            }
            "memory_search" -> runTool(args) {
                val query = requireString(args, "query")
                val kind = optionalEnum(args, "kind", MemoryKind.entries.map { it.name.lowercase() })
                val limit = (optionalInt(args, "limit") ?: 5).coerceIn(1, 20)
                val hits = engine.retrieve(
                    RetrievalQuery(peerId, query, kind?.let { MemoryKind.valueOf(it.uppercase()) }, limit),
                    usedIn = "tool_query",
                    sessionId = sessionId,
                )
                hits.map { h ->
                    mapOf(
                        "id" to h.memory.id.value,
                        "content" to h.memory.content,
                        "confidence" to h.memory.confidence.name.lowercase(),
                        "kind" to h.memory.kind.name.lowercase(),
                        "updated_at" to h.memory.updatedAt,
                        "score" to h.score,
                        "source_count" to (engine.getTags(listOf(h.memory.id)).let { 0 }),
                    )
                }
            }
            "memory_about_user" -> runTool {
                val (stated, inferred) = engine.userProfile(peerId)
                mapOf(
                    "stated_facts" to stated,
                    "inferences" to inferred,
                )
            }
            "memory_provenance" -> runTool(args) {
                val id = requireString(args, "memory_id")
                val (memory, sources, versions) = engine.explainMemory(
                    com.goto.memory.model.MemoryId(id),
                ) ?: error("memory 不存在: $id")
                mapOf(
                    "content" to memory.content,
                    "confidence" to memory.confidence.name.lowercase(),
                    "sources" to sources.map { s ->
                        mapOf("message_id" to s.messageId.value, "ts" to s.ts, "excerpt" to s.excerpt)
                    },
                    "versions" to versions.map { v ->
                        mapOf("version_no" to v.versionNo, "content" to v.content, "change_kind" to v.changeKind)
                    },
                )
            }
            else -> envelope(ok = false, error = "unknown tool: $name")
        }
    }

    private inline fun <T> runTool(body: () -> T): String = runCatching { envelope(ok = true, data = body()) }
        .getOrElse { envelope(ok = false, error = it.message ?: it.javaClass.simpleName) }

    private inline fun <T> runTool(args: JsonObject, body: () -> T): String = runTool(body)

    private fun envelope(ok: Boolean, data: Any? = null, error: String? = null): String =
        json.encodeToString(
            kotlinx.serialization.serializer<JsonObject>(),
            kotlinx.serialization.json.buildJsonObject {
                put("ok", ok)
                if (data != null) put("data", dataToJsonElement(data))
                error?.let { put("error", it) }
            },
        )

    /** 把 tool 返回的 Map/List/标量转成 JsonElement（不依赖反射序列化）。 */
    private fun dataToJsonElement(v: Any?): kotlinx.serialization.json.JsonElement = when (v) {
        null -> kotlinx.serialization.json.JsonNull
        is String -> kotlinx.serialization.json.JsonPrimitive(v)
        is Number -> kotlinx.serialization.json.JsonPrimitive(v)
        is Boolean -> kotlinx.serialization.json.JsonPrimitive(v)
        is Map<*, *> -> kotlinx.serialization.json.buildJsonObject {
            v.forEach { (k, item) -> put(k.toString(), dataToJsonElement(item)) }
        }
        is List<*> -> kotlinx.serialization.json.buildJsonArray {
            v.forEach { add(dataToJsonElement(it)) }
        }
        else -> kotlinx.serialization.json.JsonPrimitive(v.toString())
    }

    private fun requireString(args: JsonObject, key: String): String =
        args[key]?.jsonPrimitive?.content ?: error("缺少必填参数: $key")

    private fun requireEnum(args: JsonObject, key: String, allowed: List<String>): String {
        val v = requireString(args, key)
        require(v in allowed) { "参数 $key 取值 $v 不在允许范围 $allowed" }
        return v
    }

    private fun optionalEnum(args: JsonObject, key: String, allowed: List<String>): String? {
        val v = args[key]?.jsonPrimitive?.content ?: return null
        require(v in allowed) { "参数 $key 取值 $v 不在允许范围 $allowed" }
        return v
    }

    private fun optionalInt(args: JsonObject, key: String): Int? =
        args[key]?.jsonPrimitive?.content?.toIntOrNull()

    private fun requireStringArray(args: JsonObject, key: String, min: Int, max: Int): List<String> {
        val arr = args[key] as? kotlinx.serialization.json.JsonArray ?: error("缺少必填参数: $key")
        val list = arr.map { it.jsonPrimitive.content }.filter { it.isNotBlank() }
        require(list.size in min..max) { "参数 $key 长度须在 $min..$max" }
        return list
    }

    private fun buildJsonObject(body: kotlinx.serialization.json.JsonObjectBuilder.() -> Unit): JsonObject =
        kotlinx.serialization.json.buildJsonObject(body)

    // ---------- JSON Schema 常量（§6 照搬） ----------

    private companion object {

    private val PARAMETERS_SAVE = """{
      "type": "object",
      "additionalProperties": false,
      "required": ["content", "kind", "tags"],
      "properties": {
        "content": {
          "type": "string", "minLength": 2, "maxLength": 120,
          "description": "记忆内容：以用户为主体的第三人称单句陈述，如「用户对花生过敏」。必须忠实于用户原话，不得添加推断。"
        },
        "kind": {
          "type": "string",
          "enum": ["episodic", "semantic", "procedural", "user_model"],
          "description": "episodic=经历的事件；semantic=提炼的事实/观点；procedural=做事方式与习惯；user_model=性格画像（慎用）。"
        },
        "tags": {
          "type": "array", "items": { "type": "string" }, "minItems": 1, "maxItems": 5,
          "description": "1~5 个可复用短标签，如 [\"健康\", \"饮食\"]。"
        }
      }
    }"""

    private val PARAMETERS_SEARCH = """{
      "type": "object",
      "additionalProperties": false,
      "required": ["query"],
      "properties": {
        "query": { "type": "string", "minLength": 1, "maxLength": 200, "description": "检索问题或关键词，自然语言即可。" },
        "kind": { "type": "string", "enum": ["episodic", "semantic", "procedural", "user_model"], "description": "可选，限定记忆类型。" },
        "limit": { "type": "integer", "minimum": 1, "maximum": 20, "default": 5, "description": "返回条数上限。" }
      }
    }"""

    private val PARAMETERS_ABOUT = """{
      "type": "object",
      "additionalProperties": false,
      "properties": {
        "aspect": { "type": "string", "maxLength": 50, "description": "可选侧面，如：身份背景 / 兴趣偏好 / 日常习惯 / 观点历史 / 人际关系 / 健康。留空返回整体画像。" }
      }
    }"""

    private val PARAMETERS_PROVENANCE = """{
      "type": "object",
      "additionalProperties": false,
      "required": ["memory_id"],
      "properties": {
        "memory_id": { "type": "string", "minLength": 1, "description": "memory_search / memory_about_user 结果中返回的记忆 ID。" }
      }
    }"""
    }
}
