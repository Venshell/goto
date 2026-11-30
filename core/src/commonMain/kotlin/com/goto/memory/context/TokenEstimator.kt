package com.goto.memory.context

/**
 * Token 估算（MEMORY-DESIGN §5.3）：
 * 启发式——CJK 字符 ≈1 token/字，其他字符按 ≈4 chars/token（向下取整）。
 * LLM usage 回填校准系数属于上层职责（缓存在 schema_meta），本类保持纯启发式。
 */
class TokenEstimator {

    /**
     * 估算 [text] 的 token 数。
     * 规则：逐字符扫描——CJK（汉字/假名/谚文/全角标点等）计 1 token；
     * 非 CJK 累积 4 个字符折 1 token（不足 4 的尾段按 1 token 计，空串为 0）。
     */
    fun estimate(text: String): Int {
        if (text.isEmpty()) return 0
        var cjk = 0
        var other = 0
        for (ch in text) {
            if (isCjk(ch)) cjk++ else other++
        }
        val otherTokens = (other + 3) / 4   // 向上取整：任何非空非 CJK 文本至少 1 token
        return cjk + otherTokens
    }

    /** CJK 判定：汉字、平假名/片假名、谚文、全角形式（含全角标点）按 1 token/字。
     *  注：增补平面汉字（扩展 B+）以 UTF-16 代理对出现，两个代理 char 各计为非 CJK，
     *  每个汉字约折 0.5+0.5=1 token，与启发式近似成立，无需单独分支。 */
    private fun isCjk(ch: Char): Boolean {
        val c = ch.code
        return (c in 0x4E00..0x9FFF) ||      // CJK 统一表意文字
            (c in 0x3400..0x4DBF) ||         // 扩展 A
            (c in 0x3000..0x303F) ||         // CJK 标点（，。、「」…）
            (c in 0x3040..0x30FF) ||         // 平假名/片假名
            (c in 0xFF00..0xFFEF) ||         // 全角形式（全角字母/数字/标点）
            (c in 0xAC00..0xD7AF) ||         // 谚文音节
            (c in 0xF900..0xFAFF)            // CJK 兼容表意文字
    }
}
