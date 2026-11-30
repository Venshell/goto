package com.goto.memory.llm

import kotlinx.serialization.Serializable

/**
 * LLM 抽象（DESIGN.md §5 LlmClient）。llm 包与 model 互不引用：
 * 需要记忆内容时由调用方组装成字符串（MEMORY-DESIGN §1.2 规则 1）。
 */

@Serializable
data class ToolFunction(
    val name: String,
    val description: String,
    /** JSON Schema 对象（原始 JSON 字符串）。 */
    val parametersJson: String,
)

@Serializable
data class ToolDefinition(
    val type: String = "function",
    val function: ToolFunction,
)

@Serializable
data class ChatMessageDto(
    val role: String,            // system|user|assistant|tool
    val content: String?,
    val toolCallsJson: String? = null,   // assistant 的 tool_calls 原始 JSON
    val toolCallId: String? = null,      // role=tool 时
    val name: String? = null,            // role=tool 时
)

@Serializable
data class ChatRequest(
    val model: String,
    val messages: List<ChatMessageDto>,
    val temperature: Double? = null,
    val maxTokens: Int? = null,
    val tools: List<ToolDefinition>? = null,
    /** 强制 JSON 输出（提取/仲裁管线用）。 */
    val responseFormatJson: Boolean = false,
)

/** 模型返回的工具调用。 */
data class ToolCall(
    val id: String,
    val name: String,
    val argumentsJson: String,
)

data class ChatResponse(
    val content: String?,
    val toolCalls: List<ToolCall>,
    val finishReason: String?,
    val usageTokens: Int?,
)

/** 流式增量（gateway 回复用）。 */
data class ChatDelta(
    val contentDelta: String?,
    val finishReason: String?,
)

interface LlmClient {
    suspend fun chat(req: ChatRequest): ChatResponse
    fun stream(req: ChatRequest): kotlinx.coroutines.flow.Flow<ChatDelta>
}

/**
 * OpenAI 兼容配置（Q3 底座）。endpoint 形如 https://api.deepseek.com/v1
 */
data class LlmConfig(
    val baseUrl: String,
    val apiKey: String,
    val model: String,
    val temperature: Double? = null,
    val timeoutMs: Long = 120_000,
)

/** Embedding 配置（MEMORY-DESIGN §7.1）。 */
data class EmbeddingConfig(
    val baseUrl: String,
    val apiKey: String,
    val model: String,
    val dim: Int = 768,
    val batchSize: Int = 16,
    val timeoutMs: Long = 60_000,
)

/** 嵌入客户端接口；不可用时 retriever/processor 走降级（§7.2）。 */
interface EmbeddingClient {
    /** 批量嵌入，返回向量与输入顺序一致。 */
    suspend fun embed(texts: List<String>): List<FloatArray>
}
