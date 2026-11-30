package goto.channel

import kotlinx.serialization.json.JsonObject

/** 已登录渠道账号。secret 是渠道私有凭据 blob（适配器负责加密落盘）。 */
data class ChannelAccount(
    val accountId: String,
    val displayName: String?,
    /** 渠道侧长期 API 地址提示（ilink: baseurl），可为 null。 */
    val endpointHint: String?,
    /** 扫码绑定者（默认放行的消息来源）。 */
    val ownerPeerId: PeerId?,
    val secret: JsonObject,
)
