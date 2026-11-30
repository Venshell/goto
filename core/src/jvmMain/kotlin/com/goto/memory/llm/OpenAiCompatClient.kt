package com.goto.memory.llm

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration

/**
 * OpenAI 兼容 HTTP 实现（JVM）。用 JDK HttpClient 避免与 ktor client 的
 * 传递依赖纠缠；core 已声明 ktor-client-core（JVM）作为备选。
 */
class OpenAiCompatClient(
    private val llmConfig: LlmConfig,
    private val embeddingConfig: EmbeddingConfig? = null,
) : LlmClient, EmbeddingClient {

    private val json = Json { ignoreUnknownKeys = true; isLenient = true; explicitNulls = false }
    private val http: HttpClient = HttpClient.newBuilder()
        .connectTimeout(Duration.ofMillis(15_000))
        .build()

    override suspend fun chat(req: ChatRequest): ChatResponse {
        val body = buildChatBody(req, stream = false)
        val resp = post("/chat/completions", llmConfig.baseUrl, llmConfig.apiKey, body, llmConfig.timeoutMs)
        val root = json.parseToJsonElement(resp).jsonObject
        val choices = root["choices"]?.jsonArray ?: JsonArray(emptyList())
        val first = choices.firstOrNull()?.jsonObject
        val message = first?.get("message")?.jsonObject
        val toolCalls = message?.get("tool_calls")?.jsonArray?.map { tc ->
            val fn = tc.jsonObject["function"]!!.jsonObject
            ToolCall(
                id = tc.jsonObject["id"]?.jsonPrimitive?.content ?: "",
                name = fn["name"]?.jsonPrimitive?.content ?: "",
                argumentsJson = fn["arguments"]?.jsonPrimitive?.content ?: "{}",
            )
        } ?: emptyList()
        return ChatResponse(
            content = message?.get("content")?.jsonPrimitive?.takeIf { !it.isString || it.content.isNotBlank() }?.jsonPrimitive?.content,
            toolCalls = toolCalls,
            finishReason = first?.get("finish_reason")?.jsonPrimitive?.content,
            usageTokens = root["usage"]?.jsonObject?.get("total_tokens")?.jsonPrimitive?.content?.toIntOrNull(),
        )
    }

    override fun stream(req: ChatRequest): Flow<ChatDelta> = flow {
        val body = buildChatBody(req, stream = true)
        val resp = postRaw("/chat/completions", llmConfig.baseUrl, llmConfig.apiKey, body, llmConfig.timeoutMs)
        // SSE 解析：data: {...} 行流
        resp.body().lines().forEach { line ->
            if (!line.startsWith("data:")) return@forEach
            val payload = line.removePrefix("data:").trim()
            if (payload == "[DONE]") return@forEach
            val obj = runCatching { json.parseToJsonElement(payload).jsonObject }.getOrNull() ?: return@forEach
            val delta = obj["choices"]?.jsonArray?.firstOrNull()?.jsonObject?.get("delta")?.jsonObject
            emit(ChatDelta(
                contentDelta = delta?.get("content")?.jsonPrimitive?.content,
                finishReason = obj["choices"]?.jsonArray?.firstOrNull()?.jsonObject?.get("finish_reason")?.jsonPrimitive?.content,
            ))
        }
    }.flowOn(Dispatchers.IO)

    override suspend fun embed(texts: List<String>): List<FloatArray> {
        val cfg = embeddingConfig ?: error("EmbeddingConfig not provided")
        val body = buildJsonObject {
            put("model", cfg.model)
            put("input", JsonArray(texts.map { kotlinx.serialization.json.JsonPrimitive(it) }))
        }.toString()
        val resp = post("/embeddings", cfg.baseUrl, cfg.apiKey, body, cfg.timeoutMs)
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

    private suspend fun post(path: String, baseUrl: String, apiKey: String, body: String, timeoutMs: Long): String =
        postRaw(path, baseUrl, apiKey, body, timeoutMs).body()

    private suspend fun postRaw(path: String, baseUrl: String, apiKey: String, body: String, timeoutMs: Long): HttpResponse<String> {
        val request = HttpRequest.newBuilder()
            .uri(URI.create(baseUrl.trimEnd('/') + path))
            .header("Content-Type", "application/json")
            .header("Authorization", "Bearer $apiKey")
            .timeout(Duration.ofMillis(timeoutMs))
            .POST(HttpRequest.BodyPublishers.ofString(body))
            .build()
        return kotlinx.coroutines.withContext(Dispatchers.IO) {
            http.send(request, HttpResponse.BodyHandlers.ofString())
        }.also { resp ->
            check(resp.statusCode() in 200..299) {
                "LLM HTTP ${resp.statusCode()}: ${resp.body().take(500)}"
            }
        }
    }
}
