package goto.channel.ilink.protocol

import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi

/**
 * `base_info` 构造 + `bot_agent` 净化 + `iLink-App-ClientVersion` 计算。
 * 对齐 `api.js`：`buildBaseInfo` / `sanitizeBotAgent` / `buildClientVersion`。
 */
object BaseInfo {

    /** 所有 POST body 公共字段（api.js `buildBaseInfo`）。 */
    @Suppress("MemberVisibilityCanBePrivate")
    data class BaseInfoPayload(
        val channel_version: String,
        val bot_agent: String,
    )

    /**
     * 构造 base_info。
     * botAgent 为 null/空白/全部 token 非法 → 默认 "OpenClaw"（api.js `DEFAULT_BOT_AGENT`）。
     */
    fun build(channelVersion: String, botAgent: String?): BaseInfoPayload =
        BaseInfoPayload(channel_version = channelVersion, bot_agent = sanitizeBotAgent(botAgent))

    /**
     * UA 文法净化（api.js `sanitizeBotAgent` 逐行对齐）。
     *
     * Grammar:
     *   bot_agent = product *( SP product )
     *   product   = name "/" version [ SP "(" comment ")" ]
     *   name      = 1*32( ALPHA / DIGIT / "_" / "." / "-" )
     *   version   = 1*32( ALPHA / DIGIT / "_" / "." / "+" / "-" )
     *   comment   = 1*64( printable ASCII minus "(" ")" )
     * 非法 token 丢弃（不留半截）；结果超 256 字节时按 token 截断；空结果回退默认值。
     */
    const val DEFAULT_BOT_AGENT: String = "OpenClaw"
    const val BOT_AGENT_MAX_LEN: Int = 256

    fun sanitizeBotAgent(raw: String?): String {
        if (raw.isNullOrEmpty()) return DEFAULT_BOT_AGENT
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return DEFAULT_BOT_AGENT
        // Tokenize on whitespace; re-attach any token that starts with "(" to the preceding product.
        val rawTokens = trimmed.split(Regex("\\s+"))
        val tokens = mutableListOf<String>()
        var i = 0
        while (i < rawTokens.size) {
            val tok = rawTokens[i]
            if (tok.startsWith("(") && !tok.endsWith(")")) {
                var acc = tok
                while (i + 1 < rawTokens.size && !acc.endsWith(")")) {
                    i++
                    acc += " " + rawTokens[i]
                }
                tokens.add(acc)
            } else {
                tokens.add(tok)
            }
            i++
        }
        val accepted = mutableListOf<String>()
        var pendingProduct: String? = null
        for (tok in tokens) {
            if (tok.startsWith("(") && tok.endsWith(")")) {
                val inner = tok.substring(1, tok.length - 1)
                if (pendingProduct != null && COMMENT_CHAR_REGEX.matches(inner)) {
                    accepted.add("$pendingProduct ($inner)")
                    pendingProduct = null
                } else if (pendingProduct != null) {
                    accepted.add(pendingProduct)
                    pendingProduct = null
                }
                continue
            }
            if (pendingProduct != null) {
                accepted.add(pendingProduct)
                pendingProduct = null
            }
            if (PRODUCT_REGEX.matches(tok)) {
                pendingProduct = tok
            }
        }
        pendingProduct?.let { accepted.add(it) }
        if (accepted.isEmpty()) return DEFAULT_BOT_AGENT
        val joined = accepted.joinToString(" ")
        if (joined.encodeToByteArray().size <= BOT_AGENT_MAX_LEN) return joined
        // Truncate by dropping trailing tokens until under the cap.
        val truncated = mutableListOf<String>()
        var len = 0
        for (t in accepted) {
            val add = (if (truncated.isEmpty()) 0 else 1) + t.encodeToByteArray().size
            if (len + add > BOT_AGENT_MAX_LEN) break
            truncated.add(t)
            len += add
        }
        return if (truncated.isNotEmpty()) truncated.joinToString(" ") else DEFAULT_BOT_AGENT
    }

    private val PRODUCT_REGEX = Regex("^[A-Za-z0-9_.\\-]{1,32}/[A-Za-z0-9_.+\\-]{1,32}$")
    private val COMMENT_CHAR_REGEX = Regex("^[\\x20-\\x27\\x2A-\\x7E]{1,64}$")

    /**
     * `iLink-App-ClientVersion`：uint32 编码 0x00MMNNPP（major<<16 | minor<<8 | patch）。
     * 2.4.10 → 0x0002040A = 132106；请求中以十进制字符串形式放 header。
     * 非数字段按 0 处理（对齐 `parseInt` 的 NaN→?? 行为：上游 `parts[0] ?? 0` 只防缺项，
     * NaN 参与位运算结果为 0；这里直接用 toIntOrNull() ?: 0 等价实现）。
     */
    fun buildClientVersion(version: String): Int {
        val parts = version.split(".").map { it.trim().toIntOrNull() ?: 0 }
        val major = parts.getOrElse(0) { 0 } and 0xff
        val minor = parts.getOrElse(1) { 0 } and 0xff
        val patch = parts.getOrElse(2) { 0 } and 0xff
        return (major shl 16) or (minor shl 8) or patch
    }

    /** header 形式的 client version（十进制字符串）。 */
    fun clientVersionHeader(version: String): String = buildClientVersion(version).toString()

    /** 2.4.10 期望值 132106（0x0002040A），测试用。 */
    const val VERSION_2_4_10_CLIENT_VERSION: Int = 132_106

    /**
     * X-WECHAT-UIN：随机 uint32 → 十进制字符串 → base64（api.js `randomWechatUin`，每次请求随机）。
     * uinGenerator 可注入以便测试。
     */
    @OptIn(ExperimentalEncodingApi::class)
    fun randomWechatUin(random: (ByteArray) -> Unit = { bytes ->
        // commonMain 无 crypto API；由各平台注入。默认用 kotlin.random，分布均匀即可。
        val v = kotlin.random.Random.nextInt().toUInt().toInt() // 任意 int 的位模式即 uint32
        bytes[0] = (v ushr 24).toByte()
        bytes[1] = (v ushr 16).toByte()
        bytes[2] = (v ushr 8).toByte()
        bytes[3] = v.toByte()
    }): String {
        val bytes = ByteArray(4)
        random(bytes)
        // 位模式即 uint32；toLong() 会符号扩展，必须掩码回无符号 32 位再转十进制字符串。
        val uint32 =
            (bytes[0].toInt() and 0xff shl 24) or
            (bytes[1].toInt() and 0xff shl 16) or
            (bytes[2].toInt() and 0xff shl 8) or
            (bytes[3].toInt() and 0xff)
        val decimal = (uint32.toLong() and 0xFFFFFFFFL).toString()
        return Base64.encode(decimal.encodeToByteArray())
    }
}
