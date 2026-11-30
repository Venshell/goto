package com.goto.memory.processor

/**
 * 启发式 token 估算（MEMORY-DESIGN §5.3 / §3.3：CJK ≈ 1 token/字，其他 ≈ 4 chars/token）。
 *
 * 与 context 包（实现者 R）的 TokenEstimator 为同一启发式的消费者侧独立实现——
 * 设计约定「估算器接口定义在消费者侧」（MEMORY-DESIGN §1.1 context/TokenEstimator），
 * processor 分块与 context 预算互不依赖，各自持有实现。
 */
object TokenEstimator {

    private const val CHARS_PER_TOKEN_NON_CJK = 4

    /** 估算文本 token 数：CJK 字符逐字计 1，其余字符每 4 个计 1。 */
    fun estimate(text: String): Int {
        var cjk = 0
        var other = 0
        for (c in text) {
            if (isCjk(c)) cjk++ else other++
        }
        return cjk + (other + CHARS_PER_TOKEN_NON_CJK - 1) / CHARS_PER_TOKEN_NON_CJK
    }

    /** CJK 判定：表意文字、假名、谚文、CJK 标点与全角形式均按 1 token/字。 */
    fun isCjk(c: Char): Boolean = when (c) {
        in '\u4E00'..'\u9FFF' -> true   // CJK 统一表意文字
        in '\u3400'..'\u4DBF' -> true   // 扩展 A
        in '\uF900'..'\uFAFF' -> true   // 兼容表意文字
        in '\u3000'..'\u303F' -> true   // CJK 标点
        in '\uFF00'..'\uFFEF' -> true   // 全角形式
        in '\u3040'..'\u30FF' -> true   // 平假名/片假名
        in '\uAC00'..'\uD7AF' -> true   // 谚文音节
        else -> false
    }
}
