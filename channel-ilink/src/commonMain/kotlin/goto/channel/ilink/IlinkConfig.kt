package goto.channel.ilink

import kotlinx.serialization.json.Json

/**
 * iLink 渠道配置。一切落盘路径以 dataDir 为根。
 */
data class IlinkConfig(
    /** QR 阶段固定网关；账号阶段以登录返回的 baseurl 为准（凭据存储）。 */
    val defaultBaseUrl: String = "https://ilinkai.weixin.qq.com",
    val cdnBaseUrl: String = "https://novac2c.cdn.weixin.qq.com/c2c",
    /** 路由标签（可选，官方插件读 openclaw 配置；goto 留空即可）。 */
    val routeTag: String? = null,
    /** bot_agent 标识（UA 风格，上限 256 字节）。 */
    val botAgent: String = "goto/0.1.0",
    /** 应用 ID：来自官方插件 package.json 的 ilink_appid 字段。 */
    val ilinkAppId: String = DEFAULT_ILINK_APP_ID,
    /** 应用版本（编码为 0x00MMNNPP）。 */
    val appVersion: String = "2.4.10",
    /** 数据目录（凭证/游标/context token/媒体落盘根）。 */
    val dataDir: String = "./data/ilink",
    /** 长轮询默认超时。 */
    val longPollTimeoutMs: Long = 35_000,
    /** 常规 API 超时。 */
    val apiTimeoutMs: Long = 15_000,
    /** 轻量 API 超时。 */
    val configTimeoutMs: Long = 10_000,
) {
    companion object {
        /**
         * 官方插件 @tencent-weixin/openclaw-weixin 2.4.10 的 ilink_appid。
         * 来源：research/package/package.json 顶层字段，值就是 "bot"。
         */
        const val DEFAULT_ILINK_APP_ID: String = "bot"
    }

    /** 共享 JSON 实例：宽松解析，uint64 由 DTO 用 String 承载。 */
    val json: Json = Json {
        ignoreUnknownKeys = true
        isLenient = true
        explicitNulls = false
        encodeDefaults = true
    }
}
