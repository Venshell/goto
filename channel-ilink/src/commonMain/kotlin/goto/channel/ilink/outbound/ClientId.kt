package goto.channel.ilink.outbound

import kotlin.random.Random

/**
 * 生成 client_id。格式与官方插件一致：`{prefix}:{timestamp}-{8位hex}`。
 * 前缀用 "goto"。
 */
internal fun generateClientId(prefix: String = "goto"): String =
    "$prefix:${System.currentTimeMillis()}-${randomHex(4)}"

internal fun randomHex(bytes: Int): String =
    Random.Default.nextBytes(bytes).joinToString("") { "%02x".format(it) }
