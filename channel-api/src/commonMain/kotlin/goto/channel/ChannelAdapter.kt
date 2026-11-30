package goto.channel

import kotlinx.coroutines.flow.StateFlow

/**
 * 渠道适配器 SPI。
 * 一个实例 = 一个已登录渠道连接（单人自用，不做多租户管理面）。
 * SPI 中不出现任何具体渠道的私有概念。
 */
interface ChannelAdapter {
    val channelId: String
    val capabilities: ChannelCapabilities
    val status: StateFlow<ChannelStatus>

    /**
     * QR 登录；UI 通过 LoginUiFlow 回调驱动。
     * 成功返回账号（含凭据，由适配器落盘）；ALREADY_BOUND/TIMEOUT 等返回 null。
     */
    suspend fun login(ui: LoginUiFlow): ChannelAccount?

    /**
     * 启动收消息循环（登录态必须已存在，否则抛 ChannelException(FATAL)）。
     * 重复调用幂等。
     */
    suspend fun start(listener: InboundListener)

    /** 停止：取消在途长轮询，通知渠道侧生命周期停止。 */
    suspend fun stop()

    /**
     * 发送。媒体走 ContentPart 中的 LocalMediaFile；内部完成上传+加密+CDN。
     * 超长文本由适配器分片，返回多条回执。
     */
    suspend fun send(peerId: PeerId, message: OutboundMessage): List<SendReceipt>

    /** 可选能力（capabilities.supportsTyping 为 true 时有效）。 */
    suspend fun setTyping(peerId: PeerId, typing: Boolean)
}

/** 入站消息监听器。 */
fun interface InboundListener {
    suspend fun onMessage(msg: InboundMessage)
}
