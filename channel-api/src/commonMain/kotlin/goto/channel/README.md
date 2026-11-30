package goto.channel

/**
 * channel-api：渠道适配器 SPI。
 *
 * 设计原则（docs/CHANNEL-DESIGN.md §1.1）：
 * 1. 零渠道耦合：不出现任何具体渠道私有概念
 *    （context_token → replyTicket；bot_token → ChannelAccount.secret opaque blob）
 * 2. 媒体以本地文件为准：适配器负责下载/解密，上层拿不到渠道 CDN URL
 * 3. KMP 纯接口：commonMain 无平台依赖
 * 4. 单人自用：一个 ChannelAdapter 实例 = 一个已登录渠道连接
 */
