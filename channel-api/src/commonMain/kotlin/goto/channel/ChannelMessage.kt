package goto.channel

import kotlinx.serialization.json.JsonObject

/** 渠道对端 ID（对上层不透明，如 ilink 的 xxx@im.wechat）。 */
@JvmInline
value class PeerId(val value: String) {
    override fun toString(): String = value
}

/** 渠道消息 ID（uint64 一律按字符串传递，避免 JS/JSON 精度丢失）。 */
@JvmInline
value class ProviderMessageId(val value: String) {
    override fun toString(): String = value
}

/** 已落盘的本地媒体文件（上层永远拿不到渠道 CDN URL）。 */
data class LocalMediaFile(
    val path: String,
    val mime: String,
    val sizeBytes: Long,
)

/** 内容部件（入站与出站共用；渠道能力决定哪些可用）。 */
sealed interface ContentPart {
    data class Text(val text: String) : ContentPart
    data class Image(val file: LocalMediaFile) : ContentPart
    data class Video(val file: LocalMediaFile) : ContentPart
    /** transcript = 渠道侧 ASR 转写文本（如 ilink voice_item.text），可能为 null。 */
    data class Voice(val file: LocalMediaFile, val transcript: String?) : ContentPart
    data class FileAttachment(val file: LocalMediaFile) : ContentPart
    /** 引用消息（渠道侧已解析正文）。 */
    data class Quoted(
        val quotedMessageId: ProviderMessageId?,
        val title: String?,
        val body: String?,
        val partialText: String?,
    ) : ContentPart
}

enum class ContentKind { TEXT, IMAGE, VOICE, FILE, VIDEO }

/** 会话范围。当前所有渠道仅 DIRECT（私聊）。 */
enum class ChatScope { DIRECT }

/** 入站消息：渠道侧已完成媒体下载/引用展开，parts 可直接供上层消费。 */
data class InboundMessage(
    val id: ProviderMessageId?,
    val peerId: PeerId,
    /** 渠道侧会话标识（不透明），可为 null。 */
    val providerSessionId: String?,
    val timestampMs: Long?,
    val receivedAtMs: Long,
    val parts: List<ContentPart>,
    /** 回复凭据：出站时应原样回传（ilink: context_token）。 */
    val replyTicket: String?,
    /** 原始报文，供审计落库（messages.raw_json）。 */
    val raw: JsonObject,
)

/** 出站消息。 */
data class OutboundMessage(
    val parts: List<ContentPart>,
    /** 通常取自触发回复的 InboundMessage.replyTicket。 */
    val replyTicket: String?,
    /** 同一轮回复的关联 ID（可选）。 */
    val runId: String? = null,
)

/** 发送回执：一条 OutboundMessage 可能被拆成多条渠道消息。 */
data class SendReceipt(
    val clientMessageId: String,
    val serverMessageId: ProviderMessageId?,
)
