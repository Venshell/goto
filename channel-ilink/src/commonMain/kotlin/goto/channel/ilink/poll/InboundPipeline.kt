package goto.channel.ilink.poll

import co.touchlab.kermit.Logger
import goto.channel.ContentPart
import goto.channel.InboundMessage
import goto.channel.LocalMediaFile
import goto.channel.PeerId
import goto.channel.ProviderMessageId
import goto.channel.ilink.media.CdnClient
import goto.channel.ilink.media.MediaStorage
import goto.channel.ilink.media.SilkTranscoder
import goto.channel.ilink.media.MimeMap
import goto.channel.ilink.protocol.CdnMedia
import goto.channel.ilink.protocol.MessageItem
import goto.channel.ilink.protocol.MessageItemTypeValues
import goto.channel.ilink.protocol.WeixinMessage
import goto.channel.ilink.store.ContextTokenStore
import kotlinx.serialization.json.JsonObject

/**
 * §2.6 消息管线（poller → listener 之间；对齐 `messaging/inbound.js`）：
 *
 * 1. 幂等检查：`message_id`（uint64 字符串）已在本次运行集 → 丢弃
 *    （buf 语义是 at-least-once，崩溃重启会重放；跨运行幂等由上层 DB 做）。
 * 2. `context_token` 写 [ContextTokenStore]（内存 + 盘，键 peerId）→ replyTicket。
 * 3. 媒体解析：优先级 `IMAGE > VIDEO > FILE > VOICE(无text)` 找首个含
 *    `encrypt_query_param` 或 `full_url` 的 item；主 item_list 无媒体时回退
 *    TEXT item 的 `ref_msg.message_item`（引用媒体）；下载 + 解密落盘。
 * 4. 引用展开（ref_msg）→ [ContentPart.Quoted]。
 * 5. 组装 [InboundMessage]（raw = 完整原始 JSON）。
 *
 * 媒体下载/解密失败按 §2.10 降级为占位文本，不中断消息投递。
 */
class InboundPipeline(
    private val cdnClient: CdnClient,
    private val storage: MediaStorage,
    private val contextTokenStore: ContextTokenStore,
    private val silkTranscoder: SilkTranscoder,
    private val nowMs: () -> Long = { System.currentTimeMillis() },
) {
    private val logger = Logger.withTag("ilink")

    /** 本次运行已处理的 message_id 集合（幂等，内存态）。 */
    private val seenIds = HashSet<String>()

    /** 媒体 item 类型集合（IMAGE/VIDEO/FILE/VOICE）。 */
    private val MEDIA_TYPES = setOf(
        MessageItemTypeValues.IMAGE,
        MessageItemTypeValues.VIDEO,
        MessageItemTypeValues.FILE,
        MessageItemTypeValues.VOICE,
    )

    /**
     * 处理一条入站消息。
     * @return 组装完成的 [InboundMessage]；幂等命中返回 null（调用方跳过）。
     */
    suspend fun process(msg: WeixinMessage, raw: JsonObject): InboundMessage? {
        val messageId = resolveMessageId(msg)
        if (messageId != null && !seenIds.add(messageId)) {
            logger.d { "duplicate message_id=$messageId dropped (at-least-once replay)" }
            return null
        }

        val fromUserId = msg.from_user_id.orEmpty()
        val peerId = PeerId(fromUserId)
        // context_token 存 store（重启后仍能对老用户主动发送）→ 即 replyTicket
        val contextToken = msg.context_token
        if (!contextToken.isNullOrEmpty()) {
            contextTokenStore.put(fromUserId, contextToken)
        }

        val parts = buildParts(msg)

        return InboundMessage(
            id = messageId?.let { ProviderMessageId(it) },
            peerId = peerId,
            providerSessionId = msg.session_id,
            timestampMs = msg.create_time_ms,
            receivedAtMs = nowMs(),
            parts = parts,
            replyTicket = contextToken,
            raw = raw,
        )
    }

    /** inbound.js `getWeixinMessageId`：顶层 message_id → 首个 item.msg_id 回退。 */
    private fun resolveMessageId(msg: WeixinMessage): String? {
        msg.message_id?.trim()?.takeIf { it.isNotEmpty() }?.let { return it }
        for (item in msg.item_list) {
            item.msg_id?.trim()?.takeIf { it.isNotEmpty() }?.let { return it }
        }
        return null
    }

    // ------------------------------------------------------------------
    // 部件组装
    // ------------------------------------------------------------------

    private suspend fun buildParts(msg: WeixinMessage): List<ContentPart> {
        val parts = mutableListOf<ContentPart>()
        val body = bodyFromItemList(msg.item_list)
        if (body.isNotEmpty()) parts += ContentPart.Text(body)

        val mediaPart = resolveMediaPart(msg)
        mediaPart?.let { parts += it }

        val quoted = expandQuote(msg)
        quoted?.let { parts += it }
        return parts
    }

    /**
     * inbound.js `bodyFromItemList`：第一条 TEXT 的 text → VOICE 的 text（ASR）→
     * 媒体占位标签（[图片]/[视频]/[文件]/[语音]）。
     */
    private fun bodyFromItemList(itemList: List<MessageItem>): String {
        if (itemList.isEmpty()) return ""
        for (item in itemList) {
            if (item.type == MessageItemTypeValues.TEXT) {
                item.text_item?.text?.let { return it }
            }
            // 语音转文字：语音消息带 ASR text 时直接用文字内容
            if (item.type == MessageItemTypeValues.VOICE && !item.voice_item?.text.isNullOrEmpty()) {
                return item.voice_item!!.text!!
            }
            if (isMediaItem(item)) return mediaLabel(item.type)
        }
        return ""
    }

    private fun isMediaItem(item: MessageItem): Boolean = item.type in MEDIA_TYPES

    private fun mediaLabel(type: Int): String = when (type) {
        MessageItemTypeValues.IMAGE -> "[图片]"
        MessageItemTypeValues.VIDEO -> "[视频]"
        MessageItemTypeValues.FILE -> "[文件]"
        MessageItemTypeValues.VOICE -> "[语音]"
        else -> ""
    }

    /**
     * 媒体解析（media-download.js + weixinMessageToMsgContext 事实）：
     * 每条消息至多解析一个媒体 item，优先级 IMAGE > VIDEO > FILE > VOICE(无text)；
     * 主 item_list 无可下载媒体时回退 TEXT item 的 `ref_msg.message_item`（引用媒体）。
     */
    private suspend fun resolveMediaPart(msg: WeixinMessage): ContentPart? {
        val target = msg.item_list.firstOrNull { hasDownloadableMedia(it) }
            ?: msg.item_list.firstOrNull { it.type == MessageItemTypeValues.TEXT }
                ?.ref_msg?.message_item
            ?.takeIf { hasDownloadableMedia(it) }
        return target?.let { downloadAsPart(it) }
    }

    /** 有 encrypt_query_param 或 full_url 才视为可下载（inbound.js/downloadMediaFromItem 门槛一致）。 */
    private fun hasDownloadableMedia(item: MessageItem): Boolean {
        val media: CdnMedia? = when (item.type) {
            MessageItemTypeValues.IMAGE -> item.image_item?.media
            MessageItemTypeValues.VIDEO -> item.video_item?.media
            MessageItemTypeValues.FILE -> item.file_item?.media
            MessageItemTypeValues.VOICE -> item.voice_item?.media
            else -> null
        }
        // VOICE 且带 ASR text 时不作为媒体解析（上游优先级 VOICE(无 text)）
        if (item.type == MessageItemTypeValues.VOICE && !item.voice_item?.text.isNullOrEmpty()) return false
        return media != null && (!media.encrypt_query_param.isNullOrEmpty() || !media.full_url.isNullOrEmpty())
    }

    /** 下载 + 解密 + 落盘 → 对应 ContentPart；失败返回 null（调用方按 §2.10 降级）。 */
    private suspend fun downloadAsPart(item: MessageItem): ContentPart? {
        return try {
            when (item.type) {
                MessageItemTypeValues.IMAGE -> {
                    val img = item.image_item ?: return null
                    val media = img.media ?: return null
                    val file = cdnClient.downloadMedia(
                        media = media,
                        imageHexKey = img.aeskey,
                        mime = "image/*",
                    ) ?: return null
                    ContentPart.Image(file)
                }
                MessageItemTypeValues.VIDEO -> {
                    val media = item.video_item?.media ?: return null
                    val file = cdnClient.downloadMedia(media, imageHexKey = null, mime = "video/mp4")
                        ?: return null
                    ContentPart.Video(file)
                }
                MessageItemTypeValues.FILE -> {
                    val fi = item.file_item ?: return null
                    val media = fi.media ?: return null
                    val mime = MimeMap.getMimeFromFilename(fi.file_name ?: "file.bin")
                    val file = cdnClient.downloadMedia(
                        media = media,
                        imageHexKey = null,
                        mime = mime,
                        suggestedName = fi.file_name,
                    ) ?: return null
                    ContentPart.FileAttachment(file)
                }
                MessageItemTypeValues.VOICE -> {
                    val vi = item.voice_item ?: return null
                    val media = vi.media ?: return null
                    // 下载解密得 SILK 裸流；转码可用 → WAV，否则存原始 .silk + ASR 文本
                    val silk = cdnClient.downloadBytes(media, imageHexKey = null)
                        ?: return null
                    val wav = silkTranscoder.silkToWav(silk)
                    val file: LocalMediaFile = if (wav != null) {
                        storage.saveInbound(wav, mime = "audio/wav", suggestedName = null)
                    } else {
                        storage.saveInbound(silk, mime = "audio/silk", suggestedName = null)
                    }
                    ContentPart.Voice(file = file, transcript = vi.text)
                }
                else -> null
            }
        } catch (e: Exception) {
            logger.e { "media download/decrypt failed (type=${item.type}): ${e.message} — degrading to placeholder" }
            null
        }
    }

    /**
     * 引用展开（inbound.js `applyInlineQuoteContext` + `inlineQuoteBody`）：
     * `title` 与引用 item 正文以 " | " 连接；正文按 bodyFromItemList 解析；
     * svr_id ?? message_item.msg_id 作为引用消息 ID。
     */
    private fun expandQuote(msg: WeixinMessage): ContentPart.Quoted? {
        val ref = msg.item_list.firstOrNull { it.ref_msg != null }?.ref_msg ?: return null
        val quotedId = ref.svr_id?.trim()?.takeIf { it.isNotEmpty() }
            ?: ref.message_item?.msg_id?.trim()?.takeIf { it.isNotEmpty() }
        val bodyParts = mutableListOf<String>()
        ref.title?.trim()?.takeIf { it.isNotEmpty() }?.let { bodyParts += it }
        ref.message_item?.let { item ->
            bodyFromItemList(listOf(item)).takeIf { it.isNotEmpty() }?.let { bodyParts += it }
        }
        return ContentPart.Quoted(
            quotedMessageId = quotedId?.let { ProviderMessageId(it) },
            title = ref.title,
            body = bodyParts.joinToString(" | ").takeIf { it.isNotEmpty() },
            partialText = ref.partial_text,
        )
    }
}
