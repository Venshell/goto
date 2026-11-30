package goto.channel

/** 渠道运行状态（管理端 /api/status 消费）。 */
data class ChannelStatus(
    val running: Boolean,
    /** TOKEN_STALE 暂停到期时间，null 表示未暂停。 */
    val pausedUntilMs: Long?,
    val lastInboundAtMs: Long?,
    val lastOutboundAtMs: Long?,
    val lastError: String?,
)
