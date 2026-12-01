package com.goto.memory.store

/**
 * FTS5 查询构造纯函数（平台无关）。
 *
 * 为什么抽到 commonMain：JVM（[JdbcFtsSupport]）与 Android（AndroidFtsSupport）共用同一套
 * MATCH 表达式规则。这份规则有历史教训——**重复 quote 会变成 `""词组""` 导致永不命中**，
 * 而这类 bug 只在检索结果悄悄变空时才暴露，两份副本必然漂移且极难发现。
 * 故规则只此一份，两平台实现均调用本对象。
 *
 * 不做 IO、不持有连接，纯字符串计算，可在任何平台直接单测。
 */
object FtsQuery {

    /** trigram 分词下限：<3 字符 MATCH 不命中，需回退 LIKE（MEMORY-DESIGN §2.3）。 */
    const val TRIGRAM_MIN: Int = 3

    /**
     * 构造 FTS5 MATCH 表达式：按空白拆词，每词双引号包裹（内部引号转义为两个），词间 AND。
     *
     * trigram 分词器下双引号短语即「子串匹配」。词项短于 [TRIGRAM_MIN] 一律丢弃
     * ——trigram 索引里根本不会有这种词，留着只会让整个 AND 表达式永不命中；
     * 若所有词项都被丢弃则返回 null，调用方应改走 [searchLikeTerms] 的 LIKE 回退。
     *
     * @return 形如 `"严重过敏"` 或 `"词一" AND "词二"` 的表达式；无可用词项时为 null
     */
    fun buildMatchExpr(query: String): String? {
        val terms = query.trim().split(WHITESPACE)
            .filter { it.isNotBlank() && codePointLength(it) >= TRIGRAM_MIN }
        if (terms.isEmpty()) return null
        return terms.joinToString(" AND ") { "\"" + it.replace("\"", "\"\"") + "\"" }
    }

    /**
     * 是否应回退 LIKE：查询整体或最长词项短于 trigram 下限。
     *
     * 整体长度也参与判断——单字符、双字符查询整体就不够，模型对它的最长词项判断是一致的，
     * 但保留整体判断可覆盖「整体很短却含空白」的边角输入。
     */
    fun needsLikeFallback(query: String): Boolean {
        val cleaned = query.trim()
        if (cleaned.isEmpty()) return true
        if (codePointLength(cleaned) < TRIGRAM_MIN) return true
        val terms = cleaned.split(WHITESPACE).filter { it.isNotBlank() }
        if (terms.isEmpty()) return true
        val longest = terms.maxOfOrNull { codePointLength(it) } ?: 0
        return longest < TRIGRAM_MIN
    }

    /**
     * LIKE 回退的检索词项（按空白拆，保留全部，含短词）。
     *
     * 与 MATCH 不同，LIKE 用 `instr` 子串匹配，短词同样有效，故**不做** trigram 长度过滤；
     * 空查询返回空列表，调用方据此直接返回空结果。
     */
    fun searchLikeTerms(query: String): List<String> {
        val cleaned = query.trim()
        if (cleaned.isEmpty()) return emptyList()
        return cleaned.split(WHITESPACE).filter { it.isNotBlank() }
    }

    /** bm25 归一：bm25 越负匹配越好，取绝对值单调映射到 (0,1]；0 映射为 0（MEMORY-DESIGN §4）。 */
    fun normalizeBm25(bm25: Double): Float {
        val abs = kotlin.math.abs(bm25)
        return (abs / (abs + 1.0)).toFloat()
    }

    /**
     * Unicode 码点长度（非 UTF-16 Char 数）。
     *
     * 不能用 `java.lang.String.codePointCount`——commonMain 无 JVM 专有 API。
     * emoji 等补充平面字符占两个 Char，按码点算才是「用户看到的字符数」，
     * 否则单个 emoji 会被误判为够长（2 Char）而进入 trigram MATCH，实际永不命中。
     */
    fun codePointLength(s: String): Int {
        var count = 0
        var i = 0
        while (i < s.length) {
            val c = s[i]
            // 高代理项后紧跟低代理项 = 一个补充平面码点，整体前进 2
            i += if (c.isHighSurrogate() && i + 1 < s.length && s[i + 1].isLowSurrogate()) 2 else 1
            count += 1
        }
        return count
    }

    /** 空白切分（与既有 `Regex("\\s+")` 行为一致）。 */
    private val WHITESPACE = Regex("\\s+")
}
