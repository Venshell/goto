package com.goto.memory.context

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** TokenEstimator 启发式（§5.3：CJK≈1 token/字，其他≈4 chars/token）。 */
class TokenEstimatorTest {

    private val est = TokenEstimator()

    @Test
    fun emptyText_zeroTokens() {
        assertEquals(0, est.estimate(""))
    }

    @Test
    fun pureCjk_oneTokenPerChar() {
        // 7 个汉字 → 7 token
        assertEquals(7, est.estimate("用户对花生过敏"))
        // 单个汉字
        assertEquals(1, est.estimate("好"))
        // 汉字 + 全角句号（。在 CJK 标点区）→ 6 token
        assertEquals(6, est.estimate("今天天气好。"))
    }

    @Test
    fun pureAscii_fourCharsPerToken() {
        // 4 字符 → 1 token
        assertEquals(1, est.estimate("abcd"))
        // 8 字符 → 2 token
        assertEquals(2, est.estimate("abcdefgh"))
        // 1 字符 → 至少 1 token（向上取整）
        assertEquals(1, est.estimate("a"))
        // 5 字符 → 2 token
        assertEquals(2, est.estimate("abcde"))
    }

    @Test
    fun mixedText_cjkPlusAscii() {
        // 「用户ID是abc，属于团队X」
        // CJK: 用 户 是 ， 属 于 团 队 = 8；ASCII: I D a b c X = 6 chars → ceil(6/4)=2
        assertEquals(10, est.estimate("用户ID是abc，属于团队X"))
    }

    @Test
    fun mixedText_numbersAndPunctuation() {
        // "2026年" → ASCII "2026"(4)→1 token + 年(1) = 2
        assertEquals(2, est.estimate("2026年"))
        // "v1.2版本" → ASCII "v1.2"(4)→1 + 版本(2) = 3
        assertEquals(3, est.estimate("v1.2版本"))
    }

    @Test
    fun whitespaceCountsAsOther() {
        // 空格按非 CJK 计：4 个空格 = 1 token
        assertEquals(1, est.estimate("    "))
        // "a b" → 3 chars → 1 token
        assertEquals(1, est.estimate("a b"))
    }

    @Test
    fun kanaAndHangulCountAsCjk() {
        // 平假名：こ ん に ち は = 5 字
        assertEquals(5, est.estimate("こんにちは"))
        // 谚文
        assertEquals(2, est.estimate("안녕"))
    }

    @Test
    fun monotonicGrowth() {
        // 长度单调不减
        val t1 = est.estimate("abc")
        val t2 = est.estimate("abcdef")
        val t3 = est.estimate("abc用户")
        assertTrue(t2 > t1)
        assertTrue(t3 > t1)
    }
}
