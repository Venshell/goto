package goto.gateway

import com.goto.memory.model.SessionId
import com.goto.memory.model.newUlid

/**
 * Q11 会话分段阈值与 gateway 运行参数（config.json 可配，热生效）。
 */
data class GatewayConfig(
    /** 活跃→保温阈值（Q11：5min）。静默超过即视为「会话关闭」，触发 T1 提取。 */
    val warmGapMs: Long = 5 * 60 * 1000L,
    /** 保温→归档阈值（Q11：1h）。冷启动边界。 */
    val archiveGapMs: Long = 60 * 60 * 1000L,
    /** Compact 触发：会话内原文消息数超过此值时压最旧轮次（Q11 独立机制）。 */
    val compactThresholdMessages: Int = 20,
    /** Compact 保留：压缩后保留最近 N 条原文。 */
    val compactKeepRecent: Int = 10,
    /** 注入检索条数（top-n）。 */
    val retrievalTopN: Int = 8,
    /** 模型上下文窗口（token），注入预算取 min(1200, 20% 窗口)。 */
    val contextWindowTokens: Int = 8192,
    /** 上下文中保留的最近原文消息数（超出部分靠 compact 摘要）。 */
    val recentWindowMessages: Int = 16,
    /** LLM 模型名（Q3 OpenAI 兼容底座）。 */
    val model: String = "deepseek-chat",
    /** 回复温度。 */
    val temperature: Double = 0.7,
)

/** 人格模板（Q9：人格在 gateway，core 不存人格）。 */
data class Persona(
    /** 人格名（bot 自称）。 */
    val name: String = "小 goto",
    /** 人格 system prompt 骨架。占位符：{bot_name}。 */
    val systemPrompt: String = DEFAULT_PERSONA,
) {
    companion object {
        val DEFAULT_PERSONA = """
            你是 {bot_name}，用户身边的人工智能伙伴。你通过微信与用户日常聊天。
            要求：
            - 回复自然、口语化、简短（微信风格，通常 1~3 句），不用 markdown 格式符号
            - 记住用户的偏好与经历，让对话有连续性；但不要生硬罗列记忆
            - 引用记忆时如实说明「我记得你说过…」，不得把推断当作用户原话
            - 有 memory 工具可用：用户明确表达稳定事实/偏好时可调用 memory_save；
              需要回顾用户过往时调用 memory_search；不确定记忆依据时调用 memory_provenance
        """.trimIndent()
    }
}

/** 会话状态（与 sessions.state 一致）。 */
enum class SessionState { ACTIVE, WARM, ARCHIVED }

/**
 * Q11 状态机判定（纯函数，可测）。
 * 真实状态持久化在 sessions 表，本机不做状态缓存——每次判定按 lastMsgAt 与 now 计算。
 */
object SessionRules {

    sealed interface TouchDecision {
        /** 继续当前会话（active）。 */
        data class Continue(val sessionId: SessionId) : TouchDecision

        /** 会话已关闭（静默超 warm_gap）但未归档：关闭旧会话（T1 提取），回归同一会话继续。 */
        data class ReopenAfterGap(val sessionId: SessionId, val closedForExtraction: Boolean) : TouchDecision

        /** 冷启动：旧会话归档，新会话开始。 */
        data class ColdStart(val archivedSessionId: SessionId?, val newSessionId: SessionId) : TouchDecision
    }

    /**
     * 触碰判定：lastMsgAt 与 now 的间隔决定会话连续性（Q11 表格）。
     */
    fun decide(
        sessionId: SessionId?,
        lastMsgAt: Long?,
        now: Long,
        config: GatewayConfig,
    ): TouchDecision = when {
        sessionId == null || lastMsgAt == null ->
            TouchDecision.ColdStart(null, SessionId(newUlid()))
        now - lastMsgAt <= config.warmGapMs ->
            TouchDecision.Continue(sessionId)
        now - lastMsgAt <= config.archiveGapMs ->
            TouchDecision.ReopenAfterGap(sessionId, closedForExtraction = true)
        else ->
            TouchDecision.ColdStart(sessionId, SessionId(newUlid()))
    }
}
