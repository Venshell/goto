package goto.channel.ilink.media

import goto.channel.ilink.IlinkConfig
import goto.channel.ilink.protocol.BaseInfoDto

/**
 * CdnClient 所需配置（从 IlinkConfig 派生；cdnBase 与 base_info 提供器由装配层注入）。
 */
data class CdnConfig(
    /** CDN base（默认 https://novac2c.cdn.weixin.qq.com/c2c，accounts.js CDN_BASE_URL）。 */
    val cdnBaseUrl: String,
    /** getuploadurl 请求的 base_info 提供器（A 的 BaseInfo.build）。 */
    val baseInfo: () -> BaseInfoDto,
) {
    companion object {
        fun from(config: IlinkConfig, baseInfo: () -> BaseInfoDto): CdnConfig =
            CdnConfig(cdnBaseUrl = config.cdnBaseUrl, baseInfo = baseInfo)
    }
}
