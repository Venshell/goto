package com.goto.memory.processor

import co.touchlab.kermit.Logger
import com.goto.memory.llm.ChatMessageDto
import com.goto.memory.llm.ChatRequest
import com.goto.memory.llm.LlmClient
import com.goto.memory.model.ChatMessage
import com.goto.memory.model.MessageBatch
import com.goto.memory.processor.prompts.Prompts
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * LLM 调用封装（MEMORY-DESIGN §3.1 / M1-CONTRACT 实现者 P）：
 * - 强制 JSON mode（responseFormatJson=true）
 * - JSON 解析失败重试 1 次；仍失败本块跳过并日志告警——**不静默丢批次**
 * - 超长 transcript 按 ~2000 token 窗口分块，块间重叠 1–2 条消息
 */
class PromptRunner(
    private val llm: LlmClient,
    private val model: String,
    private val temperature: Double? = 0.0,
    private val maxTokens: Int? = 4_096,
    /** 分块窗口（token），MEMORY-DESIGN §3.3：~2k token 窗口。 */
    private val chunkTokens: Int = 2_000,
    /** 块间重叠消息数（1–2 条防边界截断）。 */
    private val overlapMessages: Int = 2,
) {

    private val logger = Logger.withTag("memory")

    private val json = Json { ignoreUnknownKeys = true }

    /**
     * 对一批消息提取：渲染 transcript（含 peer/bot 名与上段摘要变量）→ 超长分块 →
     * 每块一次 LLM 调用 → JSON 数组解析。
     *
     * 返回 [ChunkedExtraction]：`arrays` 仅为成功块的输出；失败块日志 WARN 告警并计入
     * `failedChunkCount`——块级跳过，批次其余块继续（§3.1「不静默丢弃整个批次」）。
     *
     * @param messages 参与提取的消息（默认整批；Pipeline 可传增量窗口。
     *                 编号 = 在 messages 中的下标+1，与 [ExtractionStage] 的
     *                 sources 编号映射同一约定）
     */
    suspend fun extractJsonArrays(
        batch: MessageBatch,
        messages: List<ChatMessage> = batch.messages,
    ): ChunkedExtraction {
        if (messages.isEmpty()) return ChunkedExtraction(emptyList(), 0)

        val arrays = mutableListOf<JsonArray>()
        var failed = 0

        for ((window, windowStart) in chunkTranscript(messages)) {
            val transcript = window.mapIndexed { i, msg ->
                TranscriptFormatter.formatLine(windowStart + i + 1, msg)
            }.joinToString("\n")
            val prompt = Prompts.renderExtraction(
                peerName = batch.peerDisplayName,
                botName = batch.botName,
                prevSummary = batch.prevSummary,
                transcript = transcript,
            )
            val array = runJsonOnce(prompt)
            if (array == null) failed++ else arrays.add(array)
        }
        return ChunkedExtraction(arrays, failed)
    }

    /** 分块提取结果。 */
    data class ChunkedExtraction(
        /** 成功块的 JSON 数组（顺序与块顺序一致）。 */
        val arrays: List<JsonArray>,
        /** 解析/调用失败被跳过的块数（含重试后仍失败）。 */
        val failedChunkCount: Int,
    )

    /**
     * 超长分块（§3.3：~2000 token 窗口，块间重叠 1–2 条消息）。
     * 返回 (窗口消息列表, 窗口在原列表中的起始下标)——起始下标保证块内编号
     * 与全局编号一致，重叠消息在相邻块中携带相同 [n]。
     */
    fun chunkTranscript(messages: List<ChatMessage>): List<Pair<List<ChatMessage>, Int>> {
        if (messages.isEmpty()) return emptyList()

        // 每条消息 token 代价：内容 + 行格式开销（[n] 方向 时间 ≈ 8 token 余量）
        val costs = messages.map { TokenEstimator.estimate(it.content ?: "") + 8 }
        // §3.3 模板自身开销（角色/判定表等）保守估算，窗口预算 = chunkTokens - 开销
        val promptOverhead = 600
        val budget = (chunkTokens - promptOverhead).coerceAtLeast(200)

        val windows = mutableListOf<Pair<List<ChatMessage>, Int>>()
        var start = 0
        while (start < messages.size) {
            var end = start
            var acc = 0
            while (end < messages.size && acc + costs[end] <= budget) {
                acc += costs[end]
                end++
            }
            if (end == start) end = start + 1 // 单条超预算仍强制入窗，防死循环
            windows.add(messages.subList(start, end) to start)
            if (end >= messages.size) break
            start = (end - overlapMessages).coerceAtLeast(start + 1)
        }
        return windows
    }

    /**
     * 单块 LLM 调用 + JSON 数组解析：解析失败重试 1 次；两次均失败返回 null（告警由调用方汇总）。
     */
    internal suspend fun runJsonOnce(prompt: String): JsonArray? {
        var lastFailReason: String? = null
        for (attempt in 1..2) {
            val resp = try {
                llm.chat(
                    ChatRequest(
                        model = model,
                        messages = listOf(ChatMessageDto(role = "user", content = prompt)),
                        temperature = temperature,
                        maxTokens = maxTokens,
                        responseFormatJson = true,
                    ),
                )
            } catch (e: Exception) {
                logger.w("memory 提取 LLM 调用异常（第 $attempt/2 次）：${e.message}")
                lastFailReason = "LLM 调用异常: ${e.message?.take(120)}"
                continue
            }
            val content = resp.content ?: ""
            val parsed = parseJsonArrayLenient(content)
            if (parsed is ParseOk) return parsed.array
            lastFailReason = (parsed as ParseFail).reason
            logger.w("memory 提取 JSON 解析失败（第 $attempt/2 次）：$lastFailReason")
        }
        logger.w("memory 提取两次尝试均失败，本块跳过：$lastFailReason")
        return null
    }

    /**
     * 单次 LLM 调用 + JSON 对象解析（M2-A 仲裁管线专用；MEMORY-DESIGN §3.4 仲裁输出为单个对象）。
     * 解析失败重试 1 次，两次均失败返回 null（调用方按 §3.4 兜底独立新建并告警）——
     * 与提取同款「失败重试 1 次、块级跳过告警」语义。强制 JSON mode。
     */
    internal suspend fun runJsonObjectOnce(prompt: String): JsonObject? {
        var lastFailReason: String? = null
        for (attempt in 1..2) {
            val resp = try {
                llm.chat(
                    ChatRequest(
                        model = model,
                        messages = listOf(ChatMessageDto(role = "user", content = prompt)),
                        temperature = temperature,
                        maxTokens = maxTokens,
                        responseFormatJson = true,
                    ),
                )
            } catch (e: Exception) {
                logger.w("memory 仲裁 LLM 调用异常（第 $attempt/2 次）：${e.message}")
                lastFailReason = "LLM 调用异常: ${e.message?.take(120)}"
                continue
            }
            val content = resp.content ?: ""
            val parsed = parseJsonObjectLenient(content)
            if (parsed is ObjectParseOk) return parsed.obj
            lastFailReason = (parsed as ObjectParseFail).reason
            logger.w("memory 仲裁 JSON 解析失败（第 $attempt/2 次）：$lastFailReason")
        }
        logger.w("memory 仲裁两次尝试均失败，兜底独立新建：$lastFailReason")
        return null
    }

    /** 宽容 JSON 数组解析：接受裸数组与 ```json 代码围栏包裹。 */
    internal fun parseJsonArrayLenient(text: String): ParseResult {
        val trimmed = text.trim()
            .removePrefix("```json").removePrefix("```")
            .removeSuffix("```").trim()
        return try {
            when (val element = json.parseToJsonElement(trimmed)) {
                is JsonArray -> ParseOk(element)
                is JsonObject -> {
                    // 模型把数组包进对象时的容错：取第一个数组型字段
                    val inner = element.values.filterIsInstance<JsonArray>().firstOrNull()
                    if (inner != null) ParseOk(inner) else ParseFail("JSON 为对象且不含数组字段")
                }
                else -> ParseFail("顶层不是 JSON 数组")
            }
        } catch (e: Exception) {
            ParseFail("非 JSON 输出：${e.message?.take(120)}")
        }
    }

    /** 宽容 JSON 对象解析：接受裸对象与 ```json 围栏包裹；返回数组时取首个对象元素。 */
    internal fun parseJsonObjectLenient(text: String): ObjectParseResult {
        val trimmed = text.trim()
            .removePrefix("```json").removePrefix("```")
            .removeSuffix("```").trim()
        return try {
            when (val element = json.parseToJsonElement(trimmed)) {
                is JsonObject -> ObjectParseOk(element)
                is JsonArray -> {
                    val first = element.firstOrNull() as? JsonObject
                    if (first != null) ObjectParseOk(first) else ObjectParseFail("JSON 为数组且不含对象元素")
                }
                else -> ObjectParseFail("顶层不是 JSON 对象")
            }
        } catch (e: Exception) {
            ObjectParseFail("非 JSON 输出：${e.message?.take(120)}")
        }
    }

    internal sealed class ParseResult
    internal data class ParseOk(val array: JsonArray) : ParseResult()
    internal data class ParseFail(val reason: String) : ParseResult()

    internal sealed class ObjectParseResult
    internal data class ObjectParseOk(val obj: JsonObject) : ObjectParseResult()
    internal data class ObjectParseFail(val reason: String) : ObjectParseResult()
}

/** JSON 元素辅助取值（ExtractionStage 解析用）。 */
internal fun JsonElement.asStringOrNull(): String? {
    val primitive = this as? JsonPrimitive ?: return null
    return primitive.takeIf { it !is JsonNull }?.content
}

internal fun JsonElement.asFloatOrNull(): Float? = when (this) {
    is JsonPrimitive -> content.toFloatOrNull()
    else -> null
}

internal fun JsonElement.asIntOrNull(): Int? = when (this) {
    is JsonPrimitive -> content.toIntOrNull()
    else -> null
}
