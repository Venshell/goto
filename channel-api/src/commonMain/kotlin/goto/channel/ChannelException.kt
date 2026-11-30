package goto.channel

/** 渠道错误严重度：决定上层处理方式。 */
enum class ChannelErrorSeverity {
    /** 网络抖动/超时 → 渠道内部退避重试。 */
    RETRYABLE,

    /** 凭据失效 → 渠道暂停，管理端提示重登。 */
    TOKEN_STALE,

    /** 配置缺失/协议不兼容 → 停止适配器。 */
    FATAL,
}

class ChannelException(
    val severity: ChannelErrorSeverity,
    message: String,
    cause: Throwable? = null,
) : Exception(message, cause)
