package goto.channel

/** 渠道能力声明。上层据此决定消息路由与 UI 提示。 */
data class ChannelCapabilities(
    val chatScopes: Set<ChatScope>,
    val inboundKinds: Set<ContentKind>,
    val outboundKinds: Set<ContentKind>,
    /** 出站文本最大字符数（适配器负责分片）。 */
    val maxOutboundTextChars: Int?,
    val maxInboundMediaBytes: Long?,
    val maxOutboundMediaBytes: Long?,
    val supportsTyping: Boolean,
    val supportsQuote: Boolean,
    /** 是否支持流式/草稿消息。 */
    val supportsStreaming: Boolean,
)
