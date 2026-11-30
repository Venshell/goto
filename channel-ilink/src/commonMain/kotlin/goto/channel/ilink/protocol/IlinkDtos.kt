package goto.channel.ilink.protocol

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * 协议 DTO（CHANNEL-DESIGN §2.2/§2.3；字段名全部来自官方插件源码提取，勿自行发明）。
 * uint64 字段（message_id/msg_id/svr_id）一律 String。
 *
 * 所有响应 DTO 用 ignoreUnknownKeys 宽松解析（IlinkJson.json），UNKNOWN 字段不会丢。
 */

// ---------------------------------------------------------------------------
// base_info
// ---------------------------------------------------------------------------

@Serializable
data class BaseInfoDto(
    val channel_version: String,
    val bot_agent: String,
) {
    fun toPayload(): BaseInfo.BaseInfoPayload = BaseInfo.BaseInfoPayload(channel_version, bot_agent)

    companion object {
        fun from(payload: BaseInfo.BaseInfoPayload) = BaseInfoDto(payload.channel_version, payload.bot_agent)
    }
}

// ---------------------------------------------------------------------------
// QR 登录（§2.2.1 / §2.2.2；login-qr.js）
// ---------------------------------------------------------------------------

/** POST ilink/bot/get_bot_qrcode?bot_type=3 —— 请求 body（无 base_info，事实）。 */
@Serializable
data class GetBotQrcodeReq(
    /** 本地已登录账号 bot token（0 或 1 个），服务端据此识别"已绑定"。 */
    val local_token_list: List<String> = emptyList(),
)

/** get_bot_qrcode 响应；除两字段外 UNKNOWN（U2）。 */
@Serializable
data class QrCodeResponse(
    val qrcode: String? = null,
    val qrcode_img_content: String? = null,
)

/** GET ilink/bot/get_qrcode_status?qrcode=...[&verify_code=...] —— 响应（U3：confirmed 其余字段 UNKNOWN）。 */
@Serializable
data class QrStatusResponse(
    val status: String? = null,
    /** confirmed 时返回。 */
    val bot_token: String? = null,
    /** confirmed 必需；缺失视为登录失败。 */
    val ilink_bot_id: String? = null,
    /** confirmed 时返回，账号长期 API base。 */
    val baseurl: String? = null,
    /** confirmed 时返回，扫码绑定者用户 ID。 */
    val ilink_user_id: String? = null,
    /** scaned_but_redirect 时返回，IDC 跳转 host。 */
    val redirect_host: String? = null,
)

// ---------------------------------------------------------------------------
// getupdates（§2.2.3）
// ---------------------------------------------------------------------------

@Serializable
data class GetUpdatesReq(
    val get_updates_buf: String = "",
    val base_info: BaseInfoDto,
)

/** getupdates 响应；ret/errcode 双错误字段并存（monitor 两者都检查）。 */
@Serializable
data class GetUpdatesResp(
    val ret: Int = 0,
    val errcode: Int? = null,
    val errmsg: String? = null,
    val msgs: List<WeixinMessage> = emptyList(),
    val get_updates_buf: String = "",
    /** >0 时服务端建议的下轮客户端超时。 */
    val longpolling_timeout_ms: Long? = null,
) {
    /** 有效错误码：ret 优先非 0，其次 errcode（monitor.js 语义）。 */
    val effectiveErrorCode: Int get() = if (ret != 0) ret else (errcode ?: 0)
}

// ---------------------------------------------------------------------------
// WeixinMessage 与 MessageItem（§2.3；types.js 枚举）
// ---------------------------------------------------------------------------

/** MessageType（types.js）。入站解析用 1 TEXT / 2 BOT。 */
object MessageTypeValues {
    const val NONE = 0
    const val TEXT = 1
    const val BOT = 2
}

/** MessageItem type 判别值（types.js）。 */
object MessageItemTypeValues {
    const val NONE = 0
    const val TEXT = 1
    const val IMAGE = 2
    const val VOICE = 3
    const val FILE = 4
    const val VIDEO = 5
    const val TOOL_CALL_START = 11
    const val TOOL_CALL_RESULT = 12
}

/** CDN 媒体引用（§2.3 media 对象）。 */
@Serializable
data class CdnMedia(
    val encrypt_query_param: String? = null,
    /** base64（双编码：raw16 或 hex32，见 §2.4）。 */
    val aes_key: String? = null,
    /** 出站恒 1。 */
    val encrypt_type: Int? = null,
    val full_url: String? = null,
)

/** TEXT item 正文。 */
@Serializable
data class TextItem(val text: String? = null)

/** IMAGE item（aeskey 为入站图片特有的 hex 键，注意与 media.aes_key 键名不同）。 */
@Serializable
data class ImageItem(
    val media: CdnMedia? = null,
    val aeskey: String? = null,
    val mid_size: Long? = null,
)

/** VOICE item（时长等字段 UNKNOWN，U8）。 */
@Serializable
data class VoiceItem(
    val media: CdnMedia? = null,
    /** 渠道侧 ASR 转写。 */
    val text: String? = null,
)

/** FILE item（入站尺寸字段 UNKNOWN，U12）。 */
@Serializable
data class FileItem(
    val media: CdnMedia? = null,
    val file_name: String? = null,
    /** 出站：明文字节数的十进制字符串（不对称：getuploadurl 用数字）。 */
    val len: String? = null,
)

/** VIDEO item。 */
@Serializable
data class VideoItem(
    val media: CdnMedia? = null,
    /** 出站：密文字节数。 */
    val video_size: Long? = null,
)

/** TOOL_CALL_START item。 */
@Serializable
data class ToolCallStartItem(
    val tool_name: String? = null,
    val tool_call_id: String? = null,
)

/** TOOL_CALL_RESULT item。 */
@Serializable
data class ToolCallResultItem(
    val tool_name: String? = null,
    val tool_call_id: String? = null,
    val status: String? = null,
)

/** 引用消息（挂在任意 item 上的 ref_msg）。 */
@Serializable
data class RefMsg(
    /** uint64。 */
    val svr_id: String? = null,
    val title: String? = null,
    val message_item: MessageItem? = null,
    val partial_text: String? = null,
)

/** MessageItem：按 type 判别的多态 item（判别字段是 int 而非 tag，用默认 null 承载）。 */
@Serializable
data class MessageItem(
    val type: Int = MessageItemTypeValues.NONE,
    val text_item: TextItem? = null,
    val image_item: ImageItem? = null,
    val voice_item: VoiceItem? = null,
    val file_item: FileItem? = null,
    val video_item: VideoItem? = null,
    val tool_call_start_item: ToolCallStartItem? = null,
    val tool_call_result_item: ToolCallResultItem? = null,
    val ref_msg: RefMsg? = null,
    /** uint64 → String；inbound.js 以 ref_msg.message_item.msg_id 作为引用消息 ID 回退。 */
    val msg_id: String? = null,
    /** TOOL_CALL_* item 上出现。 */
    val create_time_ms: Long? = null,
    val is_completed: Boolean? = null,
)

/** WeixinMessage（§2.3 已观察字段集；其余 UNKNOWN，U1）。 */
@Serializable
data class WeixinMessage(
    /** uint64 → String。 */
    val message_id: String? = null,
    val from_user_id: String? = null,
    val item_list: List<MessageItem> = emptyList(),
    val context_token: String? = null,
    val create_time_ms: Long? = null,
    val seq: Long? = null,
    val session_id: String? = null,
)

// ---------------------------------------------------------------------------
// sendmessage（§2.2.4）
// ---------------------------------------------------------------------------

@Serializable
data class SendMessageReq(
    val msg: SendMessageMsg,
    val base_info: BaseInfoDto,
)

@Serializable
data class SendMessageMsg(
    /** 恒传 ""。 */
    val from_user_id: String = "",
    val to_user_id: String,
    /** 客户端生成：goto 用 "goto:{timestamp}-{8hex}"。 */
    val client_id: String,
    /** 恒 2（BOT）。 */
    val message_type: Int = MessageTypeValues.BOT,
    /** 恒 2（FINISH）。 */
    val message_state: Int = 2,
    val item_list: List<MessageItem> = emptyList(),
    /** 入站 replyTicket 原样回传；缺失也允许发送。 */
    val context_token: String? = null,
    val run_id: String? = null,
)

/** sendmessage 响应：ret != 0 抛错；message_id 为 uint64 字符串（U4 其余 UNKNOWN）。 */
@Serializable
data class SendMessageResp(
    val ret: Int = 0,
    val errmsg: String? = null,
    val message_id: String? = null,
)

// ---------------------------------------------------------------------------
// getuploadurl（§2.2.5）
// ---------------------------------------------------------------------------

/** UploadMediaType（types.js）：1 IMAGE / 2 VIDEO / 3 FILE / 4 VOICE。 */
object UploadMediaTypeValues {
    const val IMAGE = 1
    const val VIDEO = 2
    const val FILE = 3
    const val VOICE = 4
}

@Serializable
data class GetUploadUrlReq(
    /** 16 随机字节 → 32 位 hex。 */
    val filekey: String,
    val media_type: Int,
    val to_user_id: String,
    /** 明文字节数。 */
    val rawsize: Long,
    /** 明文 MD5 hex。 */
    val rawfilemd5: String,
    /** 密文字节数 = ceil((rawsize+1)/16)*16。 */
    val filesize: Long,
    val thumb_rawsize: Long? = null,
    val thumb_rawfilemd5: String? = null,
    val thumb_filesize: Long? = null,
    /** 上游恒 true。 */
    val no_need_thumb: Boolean = true,
    /** 16 随机字节的 **hex** 字符串（注意与发送 item 中 base64 形态不同）。 */
    val aeskey: String,
    val base_info: BaseInfoDto,
)

@Serializable
data class GetUploadUrlResp(
    /** 预签名完整上传 URL（优先使用）。 */
    val upload_full_url: String? = null,
    /** 回退拼 URL：{cdnBase}/upload?encrypted_query_param={upload_param}&filekey={filekey}。 */
    val upload_param: String? = null,
)

// ---------------------------------------------------------------------------
// getconfig / sendtyping / notify*（§2.2.6-§2.2.8）
// ---------------------------------------------------------------------------

@Serializable
data class GetConfigReq(
    val ilink_user_id: String,
    /** 即入站 replyTicket。 */
    val context_token: String,
    val base_info: BaseInfoDto,
)

@Serializable
data class GetConfigResp(
    val ret: Int = 0,
    val typing_ticket: String? = null,
)

/** TypingStatus：1 typing / 2 cancel。 */
object TypingStatusValues {
    const val TYPING = 1
    const val CANCEL = 2
}

@Serializable
data class SendTypingReq(
    val ilink_user_id: String,
    val typing_ticket: String,
    val status: Int,
    val base_info: BaseInfoDto,
)

@Serializable
data class NotifyReq(val base_info: BaseInfoDto)

@Serializable
data class NotifyResp(
    val ret: Int = 0,
    val errmsg: String? = null,
)
