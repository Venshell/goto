package com.goto.memory.llm

import io.ktor.client.HttpClient
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.contentType
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

/**
 * OpenAI 兼容 HTTP 实现（Android）。
 *
 * 与 jvmMain `OpenAiCompatClient` 语义一致，差异只在 HTTP 载体：
 * JVM 用 JDK `java.net.http.HttpClient`，而**该 API 在 Android 上不可用**
 * （Android 没有 java.net.http 包），故这里改用 Ktor CIO 引擎
 * （android-app 已带 ktor-client-cio）。
 *
 * 两条实现故意不从 commonMain 共享：
 * - JVM 侧要保持零额外依赖、行为已被 703 个测试锁定；
 * - Android 侧需要 Ktor 的连接池与超时策略。
 * 两者都只实现 [LlmClient]/[EmbeddingClient] 契约，上层无感知。
 */
class AndroidOpenAiClient(
    private val llmConfig: LlmConfig,
    private val embeddingConfig: EmbeddingConfig? = null,
    private val http: HttpClient = HttpClient(),
) : LlmClient, EmbeddingClient {

    private val json = Json { ignoreUnknownKeys = true; isLenient = true; explicitNulls = false }

    override suspend fun chat(req: ChatRequest): ChatResponse {
        val body = buildChatBody(req, stream = false)
        val resp = post("/chat/completions", llmConfig.baseUrl, llmConfig.apiKey, body)
        val root = json.parseToJsonElement(resp).jsonObject
        val first = (root["choices"] as? JsonArray)?.firstOrNull()?.jsonObject
        val message = first?.get("message")?.jsonObject
        val toolCalls = (message?.get("tool_calls") as? JsonArray)?.map { tc ->
            val fn = tc.jsonObject["function"]!!.jsonObject
            ToolCall(
                id = tc.jsonObject["id"]?.jsonPrimitive?.content ?: "",
                name = fn["name"]?.jsonPrimitive?.content ?: "",
                argumentsJson = fn["arguments"]?.jsonPrimitive?.content ?: "{}",
            )
        } ?: emptyList()
        return ChatResponse(
            content = message?.get("content")?.jsonPrimitive?.content?.takeIf { it.isNotBlank() },
            toolCalls = toolCalls,
            finishReason = first?.get("finish_reason")?.jsonPrimitive?.content,
            usageTokens = root["usage"]?.jsonObject?.get("total_tokens")?.jsonPrimitive?.content?.toIntOrNull(),
        )
    }

    /**
     * 流式增量。
     *
     * 说明：与 JVM 版一样按 SSE 行解析，但 Ktor 的 `bodyAsText` 会缓冲整个响应，
     * 因此这里**不是真正的低延迟流**（逐 token 打字机效果）。对记忆引擎链路无影响
     * ——提取/整理/检索都是非流式调用；仅 gateway 的回复展示会一次性到达。
     * 需要真流式时改用 `bodyAsChannel()` 逐行读取（本轮未做，属已知限制）。
     */
    override fun stream(req: ChatRequest): Flow<ChatDelta> = flow {
        val body = buildChatBody(req, stream = true)
        val resp = post("/chat/completions", llmConfig.baseUrl, llmConfig.apiKey, body)
        resp.lineSequence().forEach { line ->
            if (!line.startsWith("data:")) return@forEach
            val payload = line.removePrefix("data:").trim()
            if (payload == "[DONE]") return@forEach
            val obj = runCatching { json.parseToJsonElement(payload).jsonObject }.getOrNull() ?: return@forEach
            val choice = (obj["choices"] as? JsonArray)?.firstOrNull()?.jsonObject
            val delta = choice?.get("delta")?.jsonObject
            emit(
                ChatDelta(
                    contentDelta = delta?.get("content")?.jsonPrimitive?.content,
                    finishReason = choice?.get("finish_reason")?.jsonPrimitive?.content,
                )
            )
        }
    }.flowOn(Dispatchers.IO)

    override suspend fun embed(texts: List<String>): List<FloatArray> {
        val cfg = embeddingConfig ?: error("EmbeddingConfig not provided")
        val body = buildJsonObject {
            put("model", cfg.model)
            put("input", JsonArray(texts.map { JsonPrimitive(it) }))
        }.toString()
        val resp = post("/embeddings", cfg.baseUrl, cfg.apiKey, body)
        val root = json.parseToJsonElement(resp).jsonObject
        return root["data"]!!.jsonArray.map { d ->
            val arr = d.jsonObject["embedding"]!!.jsonArray
            FloatArray(arr.size) { i -> arr[i].jsonPrimitive.content.toFloat() }
        }
    }

    private fun buildChatBody(req: ChatRequest, stream: Boolean): String = buildJsonObject {
        put("model", req.model)
        put("messages", JsonArray(req.messages.map { m ->
            buildJsonObject {
                put("role", m.role)
                m.content?.let { put("content", it) }
                if (m.toolCallsJson != null) {
                    put("tool_calls", json.parseToJsonElement(m.toolCallsJson))
                }
                m.toolCallId?.let { put("tool_call_id", it) }
                m.name?.let { put("name", it) }
            }
        }))
        req.temperature?.let { put("temperature", it) }
        req.maxTokens?.let { put("max_tokens", it) }
        req.tools?.let { tools ->
            put("tools", JsonArray(tools.map { t ->
                buildJsonObject {
                    put("type", t.type)
                    put("function", buildJsonObject {
                        put("name", t.function.name)
                        put("description", t.function.description)
                        put("parameters", json.parseToJsonElement(t.function.parametersJson))
                    })
                }
            }))
        }
        if (req.responseFormatJson) {
            put("response_format", buildJsonObject { put("type", "json_object") })
        }
        if (stream) put("stream", true)
    }.toString()

    private suspend fun post(path: String, baseUrl: String, apiKey: String, body: String): String =
        kotlinx.coroutines.withContext(Dispatchers.IO) {
            val response = http.post(baseUrl.trimEnd('/') + path) {
                contentType(ContentType.Application.Json)
                header("Authorization", "Bearer $apiKey")
                setBody(body)
            }
            val text = response.bodyAsText()
            check(response.status.value in 200..299) {
                "LLM HTTP ${response.status.value}: ${text.take(500)}"
            }
            text
        }
}
