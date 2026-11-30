package com.goto.memory.tools

import com.goto.memory.model.Confidence
import com.goto.memory.model.CorePeerId
import com.goto.memory.model.MemoryDraft
import com.goto.memory.model.MemoryId
import com.goto.memory.model.MemoryKind
import com.goto.memory.model.RetrievalQuery
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put

/**
 * ToolExecutor（MEMORY-DESIGN §6；DESIGN.md §5 Memory Tools 表）。
 *
 * tool_call 分发：接收 (name, argumentsJson) → 参数校验（长度/枚举/必填/additionalProperties）→
 * 调 MemoryEnginePort 对应方法 → 统一信封 {ok: bool, data: …}（§6.5 返回值约定）。
 * 校验失败/引擎异常返回 {ok:false, error:…}，永不抛出——gateway 直接把信封
 * 序列化为 role=tool 消息回填。
 *
 * memory_save 的 confidence 固定 user_stated（模型转述一律按 user_stated 落库），
 * 但标注「仍走 processor 校验管线」：draft 进 MemoryEnginePort.saveFromTool →
 * 同一 ConsolidationStage（DESIGN.md §5 工具表约定）。
 */
class ToolExecutor(
    private val engine: MemoryEnginePort,
) {

    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    /** 支持的工具名集合（与 MemoryTools 常量一一对应）。 */
    val supportedTools: Set<String> = MemoryTools.ALL.map { it.function.name }.toSet()

    /** 各工具允许的参数键（additionalProperties: false 的服务端镜像）。 */
    private val knownKeys: Map<String, Set<String>> = mapOf(
        "memory_save" to setOf("content", "kind", "tags"),
        "memory_search" to setOf("query", "kind", "limit"),
        "memory_about_user" to setOf("aspect"),
        "memory_provenance" to setOf("memory_id"),
    )

    private val KINDS = setOf("episodic", "semantic", "procedural", "user_model")

    /**
     * 执行一次工具调用。
     * @param peerId 会话所属用户（gateway 从当前会话取）。
     * @param name 工具名（未知工具 → {ok:false,error}）。
     * @param argumentsJson 模型给的参数 JSON 字符串（非法 JSON → {ok:false,error}）。
     */
    suspend fun execute(peerId: CorePeerId, name: String, argumentsJson: String): JsonObject = try {
        val data: JsonElement = when (name) {
            "memory_save" -> save(peerId, parseArgs(name, argumentsJson))
            "memory_search" -> search(peerId, parseArgs(name, argumentsJson))
            "memory_about_user" -> aboutUser(peerId, parseArgs(name, argumentsJson))
            "memory_provenance" -> provenance(parseArgs(name, argumentsJson))
            else -> return err("unknown tool: $name")
        }
        ok(data)
    } catch (e: ValidationException) {
        err(e.message ?: "invalid arguments")
    } catch (e: kotlin.coroutines.cancellation.CancellationException) {
        throw e   // 协程取消不吞（信封化仅针对业务失败）
    } catch (e: Exception) {
        err("tool execution failed: ${e.message}")
    }

    // ---- 工具实现 ----

    private suspend fun save(peerId: CorePeerId, args: JsonObject): JsonElement {
        // required: content/kind/tags（§6.1）
        val content = requireString(args, "content", minLen = 2, maxLen = 120)
        val kindStr = requireEnum(args, "kind", KINDS)
        val tags = requireStringArray(args, "tags", minItems = 1, maxItems = 5)

        val draft = MemoryDraft(
            content = content,
            kind = MemoryKind.valueOf(kindStr.uppercase()),
            // confidence 不作为参数：模型转述一律 user_stated（§6.1），仍走 processor 校验管线
            confidence = Confidence.USER_STATED,
            // importance 由 processor 管线复评（工具层不猜，宁缺勿猜）；中性初值 0.5
            importance = 0.5f,
            tags = tags,
            sourceMessageIds = emptyList(),   // 工具路径无来源消息 id；审计落在 session 维度
            draftReason = "memory_save 工具写入（模型转述，待校验管线核对）",
        )
        val outcome = engine.saveFromTool(peerId, draft)
        return buildJsonObject {
            put("memory_id", outcome.memoryId.value)
            put("action", outcome.action)   // created/merged/superseded（§6.5）
        }
    }

    private suspend fun search(peerId: CorePeerId, args: JsonObject): JsonElement {
        val query = requireString(args, "query", minLen = 1, maxLen = 200)
        val kindStr = optionalEnum(args, "kind", KINDS)
        val limit = optionalInt(args, "limit", min = 1, max = 20, default = 5)

        val results = engine.retrieve(
            RetrievalQuery(
                peerId = peerId,
                queryText = query,
                kind = kindStr?.let { MemoryKind.valueOf(it.uppercase()) },
                topN = limit,
            ),
        )
        return JsonArray(results.map { r -> entryJson(r) })
    }

    private suspend fun aboutUser(peerId: CorePeerId, args: JsonObject): JsonElement {
        val aspect = optionalString(args, "aspect", maxLen = 50)
        val results = engine.aboutUser(peerId, aspect)
        return JsonArray(results.map { r -> entryJson(r) })
    }

    private suspend fun provenance(args: JsonObject): JsonElement {
        val memoryId = requireString(args, "memory_id", minLen = 1)
        val p = engine.explainMemory(MemoryId(memoryId))
        return buildJsonObject {
            put("memory_id", p.memoryId.value)
            put("sources", JsonArray(p.sources.map { s ->
                buildJsonObject {
                    put("message_id", s.messageId.value)
                    s.sessionId?.let { put("session_id", it.value) }
                    put("ts", s.ts)
                    put("excerpt", s.excerpt)
                }
            }))
            put("versions", JsonArray(p.versions.map { v ->
                buildJsonObject {
                    put("version_no", v.versionNo)
                    put("content", v.content)
                    put("confidence", v.confidence.name.lowercase())
                    put("change_kind", v.changeKind)
                    v.changeNote?.let { put("change_note", it) }
                    put("created_at", v.createdAt)
                    put("actor", v.actor)
                }
            }))
            put("conflict_with", JsonArray(p.conflictWith.map { JsonPrimitive(it.value) }))
        }
    }

    /** search/about_user 条目形态（§6.5：id/content/confidence/kind/updated_at/score/provenance_hint）。 */
    private suspend fun entryJson(r: com.goto.memory.model.RetrievedMemory): JsonObject = buildJsonObject {
        put("id", r.memory.id.value)
        put("content", r.memory.content)
        put("confidence", r.memory.confidence.name.lowercase())
        put("kind", r.memory.kind.name.lowercase())
        put("updated_at", r.memory.updatedAt)
        put("score", r.score)
        put("provenance_hint", engine.sourceCounts(listOf(r.memory.id))[r.memory.id.value] ?: 0)
    }

    // ---- 信封（§6.5 统一 {ok, data} / {ok, error}）----

    private fun ok(data: JsonElement): JsonObject = buildJsonObject {
        put("ok", true)
        put("data", data)
    }

    private fun err(message: String): JsonObject = buildJsonObject {
        put("ok", false)
        put("error", message)
    }

    // ---- 参数校验（长度/枚举/必填；§6 schema 约束的服务端镜像）----

    private class ValidationException(message: String) : RuntimeException(message)

    private fun parseArgs(toolName: String, argumentsJson: String): JsonObject {
        val element = try {
            json.parseToJsonElement(argumentsJson)
        } catch (e: Exception) {
            throw ValidationException("arguments is not valid JSON: ${e.message}")
        }
        if (element !is JsonObject) throw ValidationException("arguments must be a JSON object")
        // additionalProperties: false——未知键拒绝，防模型越权注入
        val allowed = knownKeys[toolName] ?: emptySet()
        val unknown = element.keys - allowed
        if (unknown.isNotEmpty()) throw ValidationException("unknown properties: $unknown")
        return element
    }

    private fun requireString(args: JsonObject, key: String, minLen: Int = 0, maxLen: Int = Int.MAX_VALUE): String {
        val v = args[key] ?: throw ValidationException("missing required parameter: $key")
        if (v !is JsonPrimitive || !v.isString) throw ValidationException("parameter $key must be a string")
        val s = v.content
        if (s.length < minLen) throw ValidationException("parameter $key length < $minLen")
        if (s.length > maxLen) throw ValidationException("parameter $key length > $maxLen")
        return s
    }

    private fun optionalString(args: JsonObject, key: String, maxLen: Int = Int.MAX_VALUE): String? {
        val v = args[key] ?: return null
        if (v is JsonNull) return null
        if (v !is JsonPrimitive || !v.isString) throw ValidationException("parameter $key must be a string")
        val s = v.content
        if (s.length > maxLen) throw ValidationException("parameter $key length > $maxLen")
        return s
    }

    private fun requireEnum(args: JsonObject, key: String, allowed: Set<String>): String {
        val v = requireString(args, key)
        if (v !in allowed) throw ValidationException("parameter $key must be one of $allowed")
        return v
    }

    private fun optionalEnum(args: JsonObject, key: String, allowed: Set<String>): String? {
        val v = optionalString(args, key) ?: return null
        if (v !in allowed) throw ValidationException("parameter $key must be one of $allowed")
        return v
    }

    private fun requireStringArray(args: JsonObject, key: String, minItems: Int, maxItems: Int): List<String> {
        val v = args[key] ?: throw ValidationException("missing required parameter: $key")
        if (v !is JsonArray) throw ValidationException("parameter $key must be an array")
        val items = v.map {
            if (it !is JsonPrimitive || !it.isString) throw ValidationException("parameter $key items must be strings")
            it.content
        }
        if (items.size < minItems) throw ValidationException("parameter $key needs at least $minItems items")
        if (items.size > maxItems) throw ValidationException("parameter $key allows at most $maxItems items")
        return items
    }

    private fun optionalInt(args: JsonObject, key: String, min: Int, max: Int, default: Int): Int {
        val v = args[key] ?: return default
        if (v is JsonNull) return default
        if (v !is JsonPrimitive || v.isString) throw ValidationException("parameter $key must be an integer")
        val i = v.content.toIntOrNull() ?: throw ValidationException("parameter $key must be an integer")
        if (i < min || i > max) throw ValidationException("parameter $key out of range [$min, $max]")
        return i
    }
}
