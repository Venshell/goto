package goto.channel.ilink.tools

import co.touchlab.kermit.Logger
import goto.channel.ContentPart
import goto.channel.InboundListener
import goto.channel.OutboundMessage
import goto.channel.ilink.IlinkChannelAdapter
import goto.channel.ilink.IlinkConfig
import goto.channel.ilink.store.CredentialStore
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

/**
 * M0 验收 EchoBot（M0-CONTRACT tools；§4 验收步骤 2-4）。
 *
 * 用法（统一入口）：
 * ```
 * gradle :channel-ilink:run                 # 默认 echo（EchoBot）
 * gradle :channel-ilink:run -Pargs=echo
 * # 或 java -cp ... goto.channel.ilink.tools.IlinkToolsKt echo [dataDir]
 * ```
 *
 * 行为：
 * - 读凭据 → start（凭据缺失提示先跑 QrLoginCli）；
 * - owner_peer_id 放行过滤（非 owner 的入站消息丢弃，计数日志）；
 * - 文本原样回发（context_token 优先 replyTicket 回传）；
 * - 图片消息：InboundPipeline 已下载解密落盘 → 重新上传 → 图片发回同 peer（回显图片）；
 * - -14 暂停时打印可见日志（观察 status.pausedUntilMs）；
 * - Ctrl+C 优雅 stop（shutdown hook 取消主协程，finally 中 adapter.stop）。
 */
fun runEchoBot(args: Array<String>) = runBlocking {
    val config = if (args.isNotEmpty()) IlinkConfig(dataDir = args[0]) else IlinkConfig()
    val log = Logger.withTag("ilink")
    log.i { "EchoBot starting, dataDir=${config.dataDir}" }

    val adapter = IlinkChannelAdapter(config)
    val credential = CredentialStore(config.dataDir).load()
    if (credential == null) {
        println("未找到凭据（${config.dataDir}/credentials/ilink-account.json）。请先运行 QrLoginCli 完成登录。")
        return@runBlocking
    }
    val ownerPeerId = credential.ownerPeerId
    println(
        "EchoBot 启动：account=${credential.accountId} owner=${ownerPeerId ?: "(any)"} " +
            "baseUrl=${credential.baseUrl ?: config.defaultBaseUrl}",
    )

    val droppedCount = AtomicInteger(0)

    adapter.start(InboundListener { msg ->
        // owner 放行过滤（§2.9：非 owner 的入站消息默认丢弃）
        val from = msg.peerId.value
        if (ownerPeerId != null && from != ownerPeerId) {
            val n = droppedCount.incrementAndGet()
            log.i { "dropped inbound from non-owner $from (count=$n)" }
            return@InboundListener
        }
        val textPart = msg.parts.filterIsInstance<ContentPart.Text>().firstOrNull()
        val imagePart = msg.parts.filterIsInstance<ContentPart.Image>().firstOrNull()
        try {
            when {
                // 图片回显：下载解密已由 InboundPipeline 完成（落盘 inbound 目录），
                // 这里重新上传同一 LocalMediaFile 发回同 peer
                imagePart != null -> {
                    println("[echo] 图片 ${imagePart.file.path}（${imagePart.file.sizeBytes} bytes）→ 重新上传回发")
                    adapter.send(
                        msg.peerId,
                        OutboundMessage(parts = listOf(ContentPart.Image(imagePart.file)), replyTicket = msg.replyTicket),
                    )
                    println("[echo] 图片已回发")
                }
                // 文本原样回发
                textPart != null -> {
                    println("[echo] $from: ${textPart.text.take(200)}")
                    adapter.send(
                        msg.peerId,
                        OutboundMessage(parts = listOf(ContentPart.Text(textPart.text)), replyTicket = msg.replyTicket),
                    )
                }
                else -> println("[echo] $from: （无文本/图片部件）parts=${msg.parts.map { it::class.simpleName }}")
            }
        } catch (e: Exception) {
            println("[echo] 发送失败：${e.message}")
            log.e { "echo send failed: ${e.message}" }
        }
    })

    // -14 暂停可见日志：观察 status.pausedUntilMs 变化
    launch {
        var lastPaused: Long? = -1L
        while (isActive) {
            val paused = adapter.status.value.pausedUntilMs
            if (paused != lastPaused) {
                if (paused != null) {
                    val minutes = (paused - System.currentTimeMillis()) / 60_000
                    println("[警告] errcode -14：token 失效，全部收发暂停约 $minutes 分钟（至 $paused）")
                    log.w { "session paused until $paused" }
                }
                lastPaused = paused
            }
            delay(1_000)
        }
    }

    println("EchoBot 已就绪，等待消息（Ctrl+C 退出）…")

    // Ctrl+C 优雅 stop：shutdown hook 取消主协程；finally 中 adapter.stop()
    val mainJob = coroutineContext.job
    val hook = thread(name = "echobot-shutdown", isDaemon = true) {
        println()
        println("收到退出信号，正在优雅停止…")
        mainJob.cancel()
    }
    try {
        while (isActive) delay(500)
    } finally {
        runCatching { hook.join(500) }
        runCatching {
            adapter.stop()
            println("EchoBot 已停止。")
        }
    }
}
