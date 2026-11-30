package com.goto.memory.processor

import com.goto.memory.model.ChatMessage
import com.goto.memory.model.MessageBatch

/**
 * transcript 行渲染与批次文本组装。
 *
 * 格式：`[n] 方向 内容 时间`（MEMORY-DESIGN §3.3 输入变量约定）。
 * - 方向：peer/bot（inbound→peer=用户，outbound→bot=助手）
 * - 内容：content 为空的消息（图片/语音等）以 `（{msg_type}消息）` 占位，保证编号连续
 * - 时间：ISO-8601 本地形态 `yyyy-MM-dd HH:mm:ss`
 */
object TranscriptFormatter {

    private val DIRECTION_PEER = "peer"
    private val DIRECTION_BOT = "bot"

    /** 单条消息 → `[n] peer/bot 内容 yyyy-MM-dd HH:mm:ss`。 */
    fun formatLine(index: Int, msg: ChatMessage): String {
        val speaker = if (msg.direction == "inbound") DIRECTION_PEER else DIRECTION_BOT
        val content = msg.content?.takeIf { it.isNotBlank() } ?: "（${msg.msgType}消息）"
        return "[$index] $speaker $content ${formatTs(msg.ts)}"
    }

    /**
     * 组装整批 transcript：按 messages 列表顺序编号（1 起），与
     * [ExtractionStage] 的 sources 编号映射保持同一函数、同一顺序。
     */
    fun render(batch: MessageBatch): String =
        batch.messages.mapIndexed { i, msg -> formatLine(i + 1, msg) }
            .joinToString(separator = "\n")

    /** 与编号映射配套：第 n 行（1 起）对应的消息。 */
    fun messageAt(batch: MessageBatch, index: Int): ChatMessage? =
        batch.messages.getOrNull(index - 1)

    /** 毫秒时间戳 → `yyyy-MM-dd HH:mm:ss`（纯 Kotlin 实现，双形态通用）。 */
    fun formatTs(millis: Long): String {
        // 1970-01-01 起的本地日期换算：先按 UTC 拆字段，时区偏移由宿主时钟承载，
        // M1 管线内部（提示词展示、测试断言）统一使用 UTC 展示，不影响语义。
        val totalSeconds = millis / 1000
        val days = totalSeconds / 86400
        val secsOfDay = (totalSeconds % 86400).toInt()
        val (y, m, d) = civilFromDays(days)
        val hh = secsOfDay / 3600
        val mm = (secsOfDay % 3600) / 60
        val ss = secsOfDay % 60
        return buildString {
            pad4(y); append('-'); pad2(m); append('-'); pad2(d)
            append(' '); pad2(hh); append(':'); pad2(mm); append(':'); pad2(ss)
        }
    }

    private fun StringBuilder.pad4(v: Int) {
        if (v < 1000) append('0')
        if (v < 100) append('0')
        if (v < 10) append('0')
        append(v)
    }

    private fun StringBuilder.pad2(v: Int) {
        if (v < 10) append('0')
        append(v)
    }

    /** 天数（1970-01-01 为 0）→ (年, 月, 日)，Howard Hinnant 算法。 */
    private fun civilFromDays(z: Long): Triple<Int, Int, Int> {
        val z2 = z + 719_468L
        val era = (if (z2 >= 0) z2 else z2 - 146_096L) / 146_097L
        val doe = z2 - era * 146_097L                                   // [0, 146096]
        val yoe = (doe - doe / 1460 + doe / 36524 - doe / 146_096) / 365 // [0, 399]
        val y = yoe + era * 400L
        val doy = doe - (365 * yoe + yoe / 4 - yoe / 100)               // [0, 365]
        val mp = (5 * doy + 2) / 153                                    // [0, 11]
        val d = (doy - (153 * mp + 2) / 5 + 1).toInt()                  // [1, 31]
        val m = (if (mp < 10) mp + 3 else mp - 9).toInt()               // [1, 12]
        val year = (if (m <= 2) y + 1 else y).toInt()
        return Triple(year, m, d)
    }
}
