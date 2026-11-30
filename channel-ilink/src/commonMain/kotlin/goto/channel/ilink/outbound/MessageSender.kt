package goto.channel.ilink.outbound

import co.touchlab.kermit.Logger
import goto.channel.ContentPart
import goto.channel.LocalMediaFile
import goto.channel.OutboundMessage
import goto.channel.PeerId
import goto.channel.ProviderMessageId
import goto.channel.SendReceipt
import goto.channel.ilink.media.CdnClient
import goto.channel.ilink.media.UploadResult
import goto.channel.ilink.protocol.CdnMedia
import goto.channel.ilink.protocol.FileItem
import goto.channel.ilink.protocol.ImageItem
import goto.channel.ilink.protocol.MessageItem
import goto.channel.ilink.protocol.MessageItemTypeValues
import goto.channel.ilink.protocol.MessageTypeValues
import goto.channel.ilink.protocol.SendMessageMsg
import goto.channel.ilink.protocol.SendMessageResp
import goto.channel.ilink.protocol.TextItem
import goto.channel.ilink.protocol.UploadMediaTypeValues
import goto.channel.ilink.protocol.VideoItem
import goto.channel.ilink.store.ContextTokenStore

/**
 * 出站发送（对齐 `messaging/send.js` + `send-media.js`）：
 *
 * - text 4000 字分片成多次 sendmessage（每次一个 TEXT item；channel.js textChunkLimit=4000）。
 * - 媒体走 [CdnClient.uploadFile] 后组装 item：
 *   mime 路由（video 前缀）→media_type=2+video_item（video_size=密文）、
 *   （image 前缀）→1+image_item（mid_size=密文）、其余→3+file_item
 *   （len=**明文**尺寸字符串——不对称事实）；
 *   media.aes_key=base64(raw16)、encrypt_type=1。媒体 item 恒单元素单请求
 *   （sendMediaItems 事实：caption 文本也是独立 TEXT 消息）。
 * - 每条消息带 client_id（"goto:" 前缀）/context_token（优先 [OutboundMessage.replyTicket]，
 *   缺省查 [ContextTokenStore]，对齐 send.js "sending without context" 仅告警）。
 * - run_id：同一 OutboundMessage 的全部分片共用（上游 runId 逐请求透传）。
 */
class MessageSender(
    private val sendMessage: suspend (SendMessageMsg) -> SendMessageResp,
    private val cdnClient: CdnClient,
    private val contextTokenStore: ContextTokenStore,
) {
    private val logger = Logger.withTag("ilink")

    /**
     * 发送一条出站消息（可拆成多次渠道请求）。
     * @return 每次实际 sendmessage 的回执（分片数 = 回执数）
     */
    suspend fun send(peerId: PeerId, message: OutboundMessage): List<SendReceipt> {
        val to = peerId.value
        val contextToken = message.replyTicket ?: contextTokenStore.get(to)
        if (contextToken == null) {
            logger.w { "send: context_token missing for to=$to, sending without context" }
        }
        val receipts = mutableListOf<SendReceipt>()
        for (part in message.parts) {
            when (part) {
                is ContentPart.Text -> receipts += sendTextChunks(
                    to, part.text, contextToken, message.runId,
                )
                is ContentPart.Image -> receipts += sendMedia(
                    to, part.file, UploadMediaTypeValues.IMAGE, contextToken, message.runId,
                ) { uploaded ->
                    MessageItem(
                        type = MessageItemTypeValues.IMAGE,
                        image_item = ImageItem(
                            media = mediaOf(uploaded),
                            // mid_size = 密文字节数（send.js 事实）
                            mid_size = uploaded.fileSizeCiphertext,
                        ),
                    )
                }
                is ContentPart.Video -> receipts += sendMedia(
                    to, part.file, UploadMediaTypeValues.VIDEO, contextToken, message.runId,
                ) { uploaded ->
                    MessageItem(
                        type = MessageItemTypeValues.VIDEO,
                        video_item = VideoItem(
                            media = mediaOf(uploaded),
                            // video_size = 密文字节数
                            video_size = uploaded.fileSizeCiphertext,
                        ),
                    )
                }
                is ContentPart.FileAttachment -> receipts += sendMedia(
                    to, part.file, UploadMediaTypeValues.FILE, contextToken, message.runId,
                ) { uploaded ->
                    MessageItem(
                        type = MessageItemTypeValues.FILE,
                        file_item = FileItem(
                            media = mediaOf(uploaded),
                            file_name = basenameOf(part.file.path).ifEmpty { "file.bin" },
                            // len = 明文字节数的十进制字符串（不对称：getuploadurl 用数字）
                            len = uploaded.rawSize.toString(),
                        ),
                    )
                }
                // VOICE 出站路径上游不存在（send-media.js 无 voice 分支）→ 能力声明不含 VOICE
                is ContentPart.Voice -> logger.w { "send: VOICE outbound unsupported, part dropped" }
                // M0 不做引用回复发送（§4 明确不做）
                is ContentPart.Quoted -> logger.w { "send: Quoted part not supported for outbound (M0), dropped" }
            }
        }
        return receipts
    }

    /** text 4000 字分片；每片独立 sendmessage（client_id 每片新生成）。 */
    private suspend fun sendTextChunks(
        to: String,
        text: String,
        contextToken: String?,
        runId: String?,
    ): List<SendReceipt> {
        if (text.isEmpty()) return emptyList()
        val receipts = mutableListOf<SendReceipt>()
        for (chunk in chunkText(text, MAX_OUTBOUND_TEXT_CHARS)) {
            receipts += dispatch(to, listOf(textItem(chunk)), contextToken, runId)
        }
        return receipts
    }

    /**
     * 媒体发送（sendMediaItems 事实）：媒体 item 恒单元素单请求；
     * caption（Text part）由调用方作为相邻部件单独发送。
     */
    private suspend fun sendMedia(
        to: String,
        file: LocalMediaFile,
        mediaType: Int,
        contextToken: String?,
        runId: String?,
        buildItem: (UploadResult) -> MessageItem,
    ): List<SendReceipt> {
        logger.i { "uploading media: ${file.path} (${file.sizeBytes} bytes, mediaType=$mediaType)" }
        val uploaded = cdnClient.uploadFile(file, mediaType, to)
        return listOf(dispatch(to, listOf(buildItem(uploaded)), contextToken, runId))
    }

    /** 组装 media 对象（send.js 事实：aes_key=base64(raw16)、encrypt_type=1）。 */
    private fun mediaOf(uploaded: UploadResult) = CdnMedia(
        encrypt_query_param = uploaded.downloadEncryptedQueryParam,
        aes_key = uploaded.aesKeyBase64,
        encrypt_type = 1,
    )

    private fun textItem(text: String) = MessageItem(
        type = MessageItemTypeValues.TEXT,
        text_item = TextItem(text = text),
    )

    /** 单次 sendmessage：恒 message_type=2(BOT)、message_state=2(FINISH)、item_list 单元素。 */
    private suspend fun dispatch(
        to: String,
        items: List<MessageItem>,
        contextToken: String?,
        runId: String?,
    ): SendReceipt {
        val clientId = generateClientId()
        val msg = SendMessageMsg(
            from_user_id = "",
            to_user_id = to,
            client_id = clientId,
            message_type = MessageTypeValues.BOT,
            message_state = 2, // FINISH
            item_list = items,
            context_token = contextToken,
            run_id = runId,
        )
        val resp = try {
            sendMessage(msg)
        } catch (e: Exception) {
            logger.e { "send failed to=$to clientId=$clientId: ${e.message}" }
            throw e
        }
        logger.d { "send ok to=$to clientId=$clientId serverId=${resp.message_id ?: "none"}" }
        return SendReceipt(
            clientMessageId = clientId,
            serverMessageId = resp.message_id?.let { ProviderMessageId(it) },
        )
    }

    companion object {
        /** channel.js `outbound.textChunkLimit`（上游事实）。 */
        const val MAX_OUTBOUND_TEXT_CHARS: Int = 4000

        /** 按字符数切分（Kotlin String 索引即 UTF-16 code unit；与 JS slice 语义一致）。 */
        internal fun chunkText(text: String, limit: Int): List<String> {
            if (text.length <= limit) return listOf(text)
            val out = mutableListOf<String>()
            var start = 0
            while (start < text.length) {
                val end = minOf(start + limit, text.length)
                out += text.substring(start, end)
                start = end
            }
            return out
        }

        /** basename（兼容 / 与 \\ 分隔符）。 */
        private fun basenameOf(path: String): String =
            path.substringAfterLast('/').substringAfterLast('\\')
    }
}
