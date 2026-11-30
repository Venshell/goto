# 渠道层设计 — channel-api SPI 与 channel-ilink 实现

> 状态：设计稿 v1（2026-11-29）
> 事实来源：`F:\goto\research\package\dist\src\`（@tencent-weixin/openclaw-weixin **2.4.10**，dist 编译产物）
> 原则：**所有协议字段名均从源码提取**；源码未覆盖的字段标注 `UNKNOWN` 并注明确认位置。
> 本文档只写设计，不写实现代码（接口签名属于设计）。

---

## 0. 源码事实底账（阅读索引）

| 事实 | 源码位置 |
|---|---|
| `ilink_appid = "bot"`，版本 2.4.10 | `research/package/package.json` |
| HTTP 封装、公共 header、`base_info`、超时常量 | `api/api.js` |
| 枚举（MessageType/MessageItemType/MessageState/TypingStatus/UploadMediaType） | `api/types.js` |
| uint64 安全 JSON 解析（message_id/msg_id/svr_id 前置引号） | `api/api.js` `parseWeixinApiJson` |
| QR 登录全流程与状态机 | `auth/login-qr.js` |
| 账号/凭证/索引落盘格式 | `auth/accounts.js` |
| 长轮询循环、退避、-14 暂停 | `monitor/monitor.js`、`api/session-guard.js` |
| context_token 存取与消息映射 | `messaging/inbound.js` |
| 消息发送（text/image/video/file item 构造） | `messaging/send.js` |
| CDN 上传/下载/加解密 | `cdn/upload.js`、`cdn/cdn-upload.js`、`cdn/cdn-url.js`、`cdn/pic-decrypt.js`、`cdn/aes-ecb.js` |
| 入站媒体下载与 SILK 转码 | `media/media-download.js`、`media/silk-transcode.js` |
| typing 票据缓存 | `api/config-cache.js`、`messaging/process-message.js` |
| 插件装配（登录回调、启动/停止、能力声明） | `channel.js` |

---

## 1. channel-api SPI（Kotlin，channel-api 模块）

### 1.1 设计原则

1. **零渠道耦合**：SPI 中不出现 weixin/ilink/context_token/bot_token 等词。渠道私有概念一律映射为通用名：
   - `context_token` → `replyTicket`（"回复凭据"，每个入站消息携带、出站必须回传的不透明字符串）
   - `bot_token` → 存于 `ChannelAccount` 的私有凭据，SPI 只见 opaque blob
   - `client_id` / `run_id` → `SendReceipt.clientMessageId` / `OutboundMessage.runId`（可选）
2. **媒体以本地文件为准**：适配器负责下载/解密到本地并交付 `LocalMediaFile(path, mime, sizeBytes)`；上层永远拿不到渠道 CDN URL（上游事实：CDN URL 是加密的、鉴权后才能访问，`messaging/inbound.js` 注释明确 "We never pass MediaUrl"）。
3. **KMP 纯接口**：commonMain 无平台依赖；序列化只用 kotlinx.serialization 的 `JsonObject`（raw 审计用）。
4. **Q1 单人自用**：SPI 不设计多租户/多账号管理面；`ChannelAdapter` 实例 = 一个已登录渠道连接。多账号能力留白（future）。

### 1.2 基础模型

```kotlin
// 标识
@JvmInline value class PeerId(val value: String)        // 渠道对端 ID（ilink: xxx@im.wechat），对上层不透明
@JvmInline value class ProviderMessageId(val value: String)  // 渠道消息 ID（uint64 一律按字符串传递）

// 媒体引用：本地已落盘文件
data class LocalMediaFile(val path: String, val mime: String, val sizeBytes: Long)

// 内容部件（入站与出站共用；渠道能力决定哪些可用）
sealed interface ContentPart {
    data class Text(val text: String) : ContentPart
    data class Image(val file: LocalMediaFile) : ContentPart
    data class Video(val file: LocalMediaFile) : ContentPart
    data class Voice(val file: LocalMediaFile, val transcript: String?) : ContentPart   // transcript = 渠道侧 ASR 文本（ilink: voice_item.text）
    data class FileAttachment(val file: LocalMediaFile) : ContentPart
    data class Quoted(
        val quotedMessageId: ProviderMessageId?,   // ilink: ref_msg.svr_id ?? ref_msg.message_item.msg_id
        val title: String?,                        // ilink: ref_msg.title
        val body: String?,                         // 解析后的引用正文（渠道侧解析，见 2.3）
        val partialText: String?,                  // ilink: ref_msg.partial_text
    ) : ContentPart
}

enum class ContentKind { TEXT, IMAGE, VOICE, FILE, VIDEO }
enum class ChatScope { DIRECT }   // Q2: 仅私聊

data class InboundMessage(
    val id: ProviderMessageId?,
    val peerId: PeerId,
    val providerSessionId: String?,     // ilink: session_id（不透明）
    val timestampMs: Long?,             // ilink: create_time_ms
    val receivedAtMs: Long,
    val parts: List<ContentPart>,       // 渠道侧已解析（文本主体 + 媒体已下载 + 引用已展开）
    val replyTicket: String?,           // ilink: context_token —— 出站必须原样回传
    val raw: JsonObject,                // 原始报文 → messages.raw_json 审计
)

data class OutboundMessage(
    val parts: List<ContentPart>,
    val replyTicket: String?,           // 通常取自触发回复的 InboundMessage.replyTicket
    val runId: String? = null,          // 同一轮回复的关联 ID（ilink: run_id，UUID）
)

data class SendReceipt(
    val clientMessageId: String,        // 渠道侧生成的 client_id
    val serverMessageId: ProviderMessageId?,   // ilink: resp.message_id（uint64 字符串）
)
```

### 1.3 ChannelAdapter 接口

```kotlin
interface ChannelAdapter {
    val channelId: String                                   // "ilink"
    val capabilities: ChannelCapabilities
    val status: StateFlow<ChannelStatus>                    // 管理端 /api/status 消费

    /** QR 登录；UI 通过 LoginUiFlow 回调驱动。成功返回账号（含凭据，由适配器落盘）。 */
    suspend fun login(ui: LoginUiFlow): ChannelAccount?

    /** 启动收消息循环（登录态必须已存在）。重复调用返回失败或幂等。 */
    suspend fun start(listener: InboundListener)

    /** 停止：取消在途长轮询（外部 abort 语义）、通知渠道侧 notifystop。 */
    suspend fun stop()

    /** 发送。媒体走 ContentPart 中的 LocalMediaFile；内部完成上传+加密+CDN。 */
    suspend fun send(peerId: PeerId, message: OutboundMessage): List<SendReceipt>

    /** 可选能力（capabilities.supportsTyping 为 true 时有效） */
    suspend fun setTyping(peerId: PeerId, typing: Boolean)
}

fun interface InboundListener {
    suspend fun onMessage(msg: InboundMessage)
}
```

要点：
- `send` 返回 `List<SendReceipt>`：一条 OutboundMessage 可能被渠道实现拆成多条渠道消息（事实：上游媒体发送把 caption 与媒体拆成多次 `sendmessage`，`messaging/send.js` `sendMediaItems`）。
- 超长文本分片是适配器职责（上游 `textChunkLimit: 4000`，`channel.js`）；SPI 层不截断。
- `start` 前置条件：凭据存在；未登录时抛 `ChannelException(FATAL)`。
- **至少一次投递**：渠道实现基于游标（sync buf）恢复，重启后可能重放旧消息；上层以 `InboundMessage.id` 做幂等去重（写入 `messages` 表前查 provider_msg_id）。

### 1.4 登录流抽象（LoginUiFlow）

UI（终端 CLI / Compose）与适配器解耦：适配器发事件、UI 以挂起函数回填输入。

```kotlin
enum class LoginState {
    QR_READY,               // 二维码已生成
    WAIT_SCAN,              // 长轮询中，等待扫码
    WAIT_CONFIRM,           // 已扫码（scaned），等待手机确认
    NEED_VERIFY_CODE,       // 需要数字配对码（retry=true 表示上次输错）
    QR_REFRESHING,          // 二维码过期/验证码被封，正在刷新
    ALREADY_BOUND,          // 服务端判定该 bot 已绑定（终态：成功，无需重复登录）
    CONFIRMED,              // 登录成功
    TIMEOUT, FAILED         // 终态
}

/** 二维码展示数据：content 是需要编码为二维码图的字符串（ilink: qrcode_img_content，为一个 URL）。 */
data class QrCode(val content: String)

interface LoginUiFlow {
    suspend fun onQrCode(qr: QrCode)                       // UI 渲染二维码 + 备用链接
    suspend fun onState(state: LoginState)                 // 状态广播（fire-and-forget）
    suspend fun requestVerifyCode(retry: Boolean): String  // UI 收集数字配对码（挂起等待用户输入）
    fun isCancelled(): Boolean                             // UI 侧取消登录
}

data class ChannelAccount(
    val accountId: String,          // ilink: ilink_bot_id（如 "hex@im.bot"），渠道内唯一
    val displayName: String?,
    val endpointHint: String?,      // ilink: baseurl（登录确认返回的长期 API base）
    val ownerPeerId: PeerId?,       // ilink: ilink_user_id（扫码绑定者，默认放行消息的来源）
    val secret: JsonObject,         // opaque：凭据 blob，仅渠道实现可解释（加密落盘，见 2.9）
)
```

说明：
- `ALREADY_BOUND` 是**成功终态**（上游事实：本地凭据完好，重登流程直接判定成功，`channel.js` auth.login `alreadyConnected` 分支）。依赖请求 `get_bot_qrcode` 时携带 `local_token_list`（本地已有账号 token，最多 10 个）让服务端识别已绑定。
- `requestVerifyCode` 是唯一 UI→适配器的同步输入点，对应 QR 状态 `need_verifycode`（见 2.5）。

### 1.5 能力声明

```kotlin
data class ChannelCapabilities(
    val chatScopes: Set<ChatScope>,               // ilink: {DIRECT}
    val inboundKinds: Set<ContentKind>,           // ilink: TEXT/IMAGE/VOICE/FILE/VIDEO
    val outboundKinds: Set<ContentKind>,          // ilink: TEXT/IMAGE/VIDEO/FILE（VOICE 出站 UNKNOWN，见 §5）
    val maxOutboundTextChars: Int?,               // ilink: 4000（channel.js outbound.textChunkLimit）
    val maxInboundMediaBytes: Long?,              // ilink: 100MB（media-download.js WEIXIN_MEDIA_MAX_BYTES）
    val maxOutboundMediaBytes: Long?,             // UNKNOWN（源码未发现出站上限）
    val supportsTyping: Boolean,                  // ilink: true（getconfig→typing_ticket→sendtyping）
    val supportsQuote: Boolean,                   // ilink: true（ref_msg 入站引用）
    val supportsStreaming: Boolean,               // ilink: false（goto 恒以 FINISH 完整消息发送）
)
```

### 1.6 错误模型与状态

```kotlin
enum class ChannelErrorSeverity {
    RETRYABLE,          // 网络抖动/超时 → 内部退避重试
    TOKEN_STALE,        // 凭据失效（ilink: errcode -14）→ 暂停渠道，管理端提示重登
    FATAL,              // 配置缺失/协议不兼容 → 停止适配器
}
class ChannelException(val severity: ChannelErrorSeverity, message: String, cause: Throwable? = null)

data class ChannelStatus(
    val running: Boolean,
    val pausedUntilMs: Long?,       // TOKEN_STALE 暂停到期时间
    val lastInboundAtMs: Long?,
    val lastOutboundAtMs: Long?,
    val lastError: String?,
)
```

### 1.7 与 DESIGN.md §4 草案的差异

| DESIGN.md 草案 | 本设计 | 理由 |
|---|---|---|
| `login(flow): ChannelAccount` | `login(ui: LoginUiFlow): ChannelAccount?` | 参数命名明确 UI 方向；允许 ALREADY_BOUND/TIMEOUT 返回 null 而非抛异常 |
| `send(peerId, msg)` 无返回值 | 返回 `List<SendReceipt>` | 拆分发送 + 服务端消息 ID 是引用/审计必需 |
| 无 status 流 | `status: StateFlow<ChannelStatus>` | M3 管理端 /api/status 需要 |
| 无 typing | `setTyping` 可选方法 | 源码证实 typing 是独立 API，非必须能力 |

---

## 2. channel-ilink 详细设计

### 2.1 常量与 HTTP 传输约定（全部来自源码）

**固定常量**

| 常量 | 值 | 来源 |
|---|---|---|
| 默认 API base | `https://ilinkai.weixin.qq.com` | `accounts.js DEFAULT_BASE_URL`、`login-qr.js FIXED_BASE_URL` |
| 默认 CDN base | `https://novac2c.cdn.weixin.qq.com/c2c` | `accounts.js CDN_BASE_URL` |
| `iLink-App-Id` header | `"bot"`（package.json `ilink_appid`） | `api.js` |
| `iLink-App-ClientVersion` header | `(major&0xff)<<16 \| (minor&0xff)<<8 \| (patch&0xff)` 的十进制字符串；2.4.10 → `0x0002040A` = `"132106"` | `api.js buildClientVersion` |
| `AuthorizationType` header | `"ilink_bot_token"` | `api.js buildHeaders` |
| `Authorization` header | `Bearer {bot_token}`（**仅有 token 时携带**） | `api.js buildHeaders` |
| `X-WECHAT-UIN` header | 随机 uint32 → 十进制字符串的 UTF-8 字节 → Base64。每次请求随机生成 | `api.js randomWechatUin` |
| `SKRouteTag` header | 可选，来自配置 routeTag（IDC 路由用） | `api.js buildCommonHeaders` |
| 长轮询超时默认 | 35000 ms（服务端 `longpolling_timeout_ms` 可覆盖） | `api.js` / `monitor.js` |
| 普通 API 超时 | 15000 ms（sendmessage/getuploadurl） | `api.js DEFAULT_API_TIMEOUT_MS` |
| 轻量 API 超时 | 10000 ms（getconfig/sendtyping/notify*） | `api.js DEFAULT_CONFIG_TIMEOUT_MS` |

**请求 body 公共字段**：所有 POST 的 JSON body 附带
```json
{ "base_info": { "channel_version": "2.4.10", "bot_agent": "OpenClaw" } }
```
`bot_agent` 经 UA 文法净化（product token `name/version [ (comment) ]`，非法 token 丢弃，总长 ≤256 字节，默认 `"OpenClaw"`，`api.js sanitizeBotAgent`）。**例外**：`get_bot_qrcode` 的 body 不带 `base_info`（`login-qr.js fetchQRCode`，事实）。

**GET 请求 header 差异（事实）**：QR 状态轮询是全插件唯一的 GET，只带 `iLink-App-Id` / `iLink-App-ClientVersion` / `SKRouteTag?`，**不带** Authorization、AuthorizationType、X-WECHAT-UIN、Content-Type（`api.js apiGetFetch` 用 `buildCommonHeaders`，非 `buildHeaders`）。

**uint64 处理（关键事实）**：响应 JSON 中 `message_id`、`msg_id`、`svr_id` 三个键的数字值必须按 uint64 处理。上游在 `JSON.parse` 前用扫描器给这三个键的裸数字值加引号（`api.js parseWeixinApiJson`，仅改写对象属性，不改写字符串内容）。Kotlin 设计：实现 `IlinkJsonParser`——流式扫描 raw 文本、对上述三键的数字字面量加引号后再交给 kotlinx.serialization；DTO 中这三个字段声明为 `String`。

### 2.2 API 端点清单

所有端点相对 API base（默认 `https://ilinkai.weixin.qq.com`，QR 阶段可被 IDC redirect 改写，账号阶段用登录返回的 `baseurl`）。

#### 2.2.1 `POST ilink/bot/get_bot_qrcode?bot_type={botType}` — 获取登录二维码

- 无 Authorization header（不传 token）。`bot_type` 固定 `"3"`（`login-qr.js DEFAULT_ILINK_BOT_TYPE`）。
- 请求 body（**无 base_info**）：

| 字段 | 类型 | 说明 |
|---|---|---|
| `local_token_list` | string[] | 本地已登录账号的 bot token，最多 10 个、最新账号优先。用于服务端识别"已绑定"（配合 `binded_redirect`）。goto：传当前存储账号的 token（0 或 1 个） |

- 响应（`login-qr.js` 观察到的字段）：

| 字段 | 类型 | 说明 |
|---|---|---|
| `qrcode` | string | 二维码凭据（后续轮询用，需脱敏） |
| `qrcode_img_content` | string | 需渲染成二维码图的内容（日志称"二维码链接"，即一个 URL） |
| 其余 | — | **UNKNOWN**（如有效期字段），确认位置：`login-qr.js fetchQRCode` + 抓包 |

#### 2.2.2 `GET ilink/bot/get_qrcode_status?qrcode={qrcode}[&verify_code={code}]` — QR 状态长轮询

- GET，无 Authorization；客户端超时 35000 ms；网关错误（如 CF 524）一律按 `wait` 处理继续轮询（`login-qr.js pollQRStatus`）。
- 请求 query：`qrcode`（URL 编码）；`verify_code`（可选，输入配对码后附加）。
- 响应字段（`login-qr.js` 消费到的）：

| 字段 | 类型 | 说明 |
|---|---|---|
| `status` | string | 状态机输入，见 2.5 |
| `bot_token` | string? | `confirmed` 时返回 |
| `ilink_bot_id` | string? | `confirmed` 时返回，如 `"hex@im.bot"`；缺失视为登录失败 |
| `baseurl` | string? | `confirmed` 时返回，该账号的长期 API base |
| `ilink_user_id` | string? | `confirmed` 时返回，扫码绑定者的用户 ID |
| `redirect_host` | string? | `scaned_but_redirect` 时返回，IDC 跳转 host |
| 其余 | — | **UNKNOWN**（confirmed 是否含 ret/errmsg 等），确认位置：`login-qr.js pollQRStatus` |

#### 2.2.3 `POST ilink/bot/getupdates` — 长轮询收消息（带 token）

请求 body：

| 字段 | 类型 | 说明 |
|---|---|---|
| `get_updates_buf` | string | 游标。初始 `""`；每次响应非空时更新并持久化 |
| `base_info` | object | 公共 |

响应：

| 字段 | 类型 | 说明 |
|---|---|---|
| `ret` | number | 0 成功；非 0 错误（错误码见 2.10） |
| `errcode` | number? | 并存的可能错误字段（monitor 两者都检查） |
| `errmsg` | string? | |
| `msgs` | WeixinMessage[] | 消息列表，见 2.3 |
| `get_updates_buf` | string | 新游标（空表示不变） |
| `longpolling_timeout_ms` | number? | 服务端建议的下轮客户端超时（>0 时采纳） |
| 其余 | — | **UNKNOWN**（是否含 redirect/baseurl 变更字段），确认位置：`monitor/monitor.js`（上游未处理任何 redirect 字段） |

#### 2.2.4 `POST ilink/bot/sendmessage` — 发送消息（带 token，15s）

请求 body：

| 字段 | 类型 | 说明 |
|---|---|---|
| `msg` | object | SendMessageReq.msg，见下 |
| `base_info` | object | |

`msg` 结构（`messaging/send.js`，全部字段）：

| 字段 | 类型 | 说明 |
|---|---|---|
| `from_user_id` | string | 恒传 `""` |
| `to_user_id` | string | 对端 PeerId |
| `client_id` | string | 客户端生成，格式 `{prefix}:{timestamp}-{8hex}`（goto 用 `goto:` 前缀） |
| `message_type` | number | 恒 `2`（BOT） |
| `message_state` | number | 恒 `2`（FINISH）；`0 NEW / 1 GENERATING` 用途 **UNKNOWN**（types.js 定义了但本插件未用，疑似流式草稿） |
| `item_list` | MessageItem[] | 见 2.3；上游恒单元素（caption 也是独立消息） |
| `context_token` | string? | 入站 replyTicket 原样回传；缺失也允许发送（仅告警，`send.js`） |
| `run_id` | string? | 可选 UUID |

响应：`{ ret, errmsg?, message_id }`（`message_id` 为 uint64 → 字符串；`ret != 0` 抛错，`api.js sendMessage`）。其余字段 **UNKNOWN**。

#### 2.2.5 `POST ilink/bot/getuploadurl` — 取 CDN 预签名上传地址（带 token，15s）

请求 body（`api.js getUploadUrl`，全部字段）：

| 字段 | 类型 | 说明 |
|---|---|---|
| `filekey` | string | 16 随机字节 → 32 位 hex |
| `media_type` | number | 1 IMAGE / 2 VIDEO / 3 FILE / 4 VOICE（`types.js UploadMediaType`） |
| `to_user_id` | string | 接收者 |
| `rawsize` | number | 明文字节数 |
| `rawfilemd5` | string | 明文 MD5 hex |
| `filesize` | number | AES-ECB PKCS7 密文字节数 = ceil((rawsize+1)/16)*16 |
| `thumb_rawsize` / `thumb_rawfilemd5` / `thumb_filesize` | number/string? | 缩略图三元组；上游恒 `no_need_thumb=true` 不使用 → **UNKNOWN**（缩略图流程未验证） |
| `no_need_thumb` | bool | 上游恒 `true` |
| `aeskey` | string | 16 随机字节 → **hex 字符串**（注意与发送 item 中的 base64 形式不同） |
| `base_info` | object | |

响应（`cdn/upload.js` 消费到的字段）：

| 字段 | 类型 | 说明 |
|---|---|---|
| `upload_full_url` | string? | 预签名完整上传 URL（优先使用） |
| `upload_param` | string? | 回退拼 URL 用：`{cdnBase}/upload?encrypted_query_param={upload_param}&filekey={filekey}` |
| 其余 | — | **UNKNOWN**（是否含下载侧提示字段），确认位置：`cdn/upload.js uploadMediaToCdn` |

#### 2.2.6 `POST ilink/bot/getconfig` — 取用户级配置（typing 票据）（带 token，10s）

请求：`{ ilink_user_id, context_token, base_info }`（`context_token` 即 replyTicket）。
响应：`{ ret, typing_ticket? }`；其余 **UNKNOWN**。缓存策略见 2.7。

#### 2.2.7 `POST ilink/bot/sendtyping` — typing 指示（带 token，10s）

请求：`{ ilink_user_id, typing_ticket, status, base_info }`；`status`: `1` typing / `2` cancel（`types.js TypingStatus`）。响应 **UNKNOWN**（上游不解析）。

#### 2.2.8 `POST ilink/bot/msg/notifystart` / `POST ilink/bot/msg/notifystop` — 生命周期通知（带 token，10s）

请求：`{ base_info }`。响应：`{ ret, errmsg? }`。start/stop 时各调一次；失败仅告警不阻断（`channel.js` gateway.startAccount/stopAccount）。

### 2.3 数据模型：WeixinMessage 与 MessageItem

`api/types.js` 注释声明 "mirrors proto: GetUpdatesReq/Resp, WeixinMessage, SendMessageReq"，但 **dist 中不含 proto 定义** → WeixinMessage 字段集以源码实际消费为准。

**WeixinMessage（getupdates 的 msgs[] 元素）— 已观察字段**：

| 字段 | 类型 | 消费位置 |
|---|---|---|
| `message_id` | uint64（JSON 数字→按字符串处理） | `inbound.js getWeixinMessageId` |
| `from_user_id` | string | monitor/inbound |
| `item_list` | MessageItem[] | 全处 |
| `context_token` | string | inbound → replyTicket → 出站回传 |
| `create_time_ms` | number | 消息时间戳（ms） |
| `seq` | number | debug 日志出现（`process-message.js` L70） |
| `session_id` | string | debug 日志出现（同上） |
| 其余（to_user_id 入站方向等） | — | **UNKNOWN**，确认位置：`api.js getUpdates`（透传）+ 抓包/proto |

**MessageItem（按 `type` 判别）** — 枚举值（`types.js`）：

| type | 名称 | item 字段 |
|---|---|---|
| 0 | NONE | — |
| 1 | TEXT | `text_item.text` |
| 2 | IMAGE | `image_item`：`media{ encrypt_query_param?, aes_key?, encrypt_type?, full_url? }`、`aeskey?`（**hex 字符串**，入站图片特有键）、`mid_size?` |
| 3 | VOICE | `voice_item`：`media{...aes_key}`、`text?`（渠道侧 ASR 转写）；其余字段（时长等）**UNKNOWN** |
| 4 | FILE | `file_item`：`media{...}`、`file_name`、出站 `len`（明文尺寸字符串）；入站尺寸字段 **UNKNOWN** |
| 5 | VIDEO | `video_item`：`media{...}`、出站 `video_size`（密文字节数） |
| 11 | TOOL_CALL_START | `tool_call_start_item{ tool_name, tool_call_id? }`、`create_time_ms`、`is_completed:false` |
| 12 | TOOL_CALL_RESULT | `tool_call_result_item{ tool_name, tool_call_id?, status: completed|failed|blocked|unknown }`、`is_completed:true` |

`media` 对象（CDNMedia）：`encrypt_query_param`（下载参数）、`aes_key`（base64，双编码见 2.4）、`encrypt_type`（出站恒 1）、`full_url?`（完整下载 URL，出现时机 **UNKNOWN**，确认位置 `media-download.js`/`pic-decrypt.js`）。

**引用消息（ref_msg）**：挂在任意 item 上的 `ref_msg`：`{ svr_id?, title?, message_item?: MessageItem, partial_text? }`。正文拼接规则（`inbound.js inlineQuoteBody`）：`title` 与 `bodyFromItemList([ref_msg.message_item])` 以 `" | "` 连接。goto 设计：引用正文优先从自身 `messages.raw_json` 回查（替代上游独立 quote-store SQLite），回查不到显示 `[引用消息内容未缓存]` 语义的占位。

**入站文本主体提取顺序**（`inbound.js bodyFromItemList`）：第一条 TEXT 的 text → 否则 VOICE 的 text（ASR）→ 否则媒体占位标签（`[图片]/[视频]/[文件]/[语音]`）。

### 2.4 CDN 媒体协议（上传/下载/加密）

**加密算法**：AES-128-ECB + PKCS7（`cdn/aes-ecb.js`）。密文尺寸 = `ceil((n+1)/16)*16`。密钥 16 字节。

**上传流程**（`cdn/upload.js` + `cdn/cdn-upload.js`）：
1. 读文件 → MD5（hex）→ `aeskey = 16 随机字节` → `filekey = 16 随机字节 hex(32字符)` → 计算密文尺寸。
2. `getuploadurl`（aeskey 以 **hex** 上送）→ 得 `upload_full_url` 或 `upload_param`。
3. 整体加密后 POST 密文：
   - URL：优先 `upload_full_url`；否则 `{cdnBase}/upload?encrypted_query_param={upload_param}&filekey={filekey}`（`cdn-url.js buildCdnUploadUrl`）。
   - `Content-Type: application/octet-stream`，body = 密文字节。
4. 响应解析（**靠 header，非 body**）：`200` → `x-encrypted-param` header = 下载参数；`4xx/5xx` 错误信息在 `x-error-message` header。4xx 立即失败；5xx/网络错误重试最多 3 次。

**下载流程**（`cdn/pic-decrypt.js` + `cdn/cdn-url.js`）：
- URL：优先 `media.full_url`；否则 `{cdnBase}/download?encrypted_query_param={encrypt_query_param}`（`ENABLE_CDN_URL_FALLBACK=true`）。
- GET 明文?否——GET 得密文 → AES-ECB 解密。

**aes_key 双编码解析（关键事实，`pic-decrypt.js parseAesKey`）**：
- `base64(原始16字节)` → 图片 `media.aes_key` 的形态；
- `base64(32位ASCII hex)` → file/voice/video 的形态（base64 解码得 32 个 hex 字符，再 hex-decode 得 16 字节）。
- 两种都兼容；长度既非 16 亦非 hex-32 → 报错。
- **入站图片特例**：`image_item.aeskey`（注意键名不同、值为 hex 字符串）优先于 `media.aes_key`（`media-download.js` L19-21：`Buffer.from(img.aeskey, "hex").toString("base64")` 归一成 base64 再走 parseAesKey）。

**出站 item 中的 key 形态（`send.js`）**：`media.aes_key = base64(原始16字节)`，`encrypt_type=1`；`image_item.mid_size` / `video_item.video_size` = 密文字节数；`file_item.len` = **明文**字节数的十进制字符串（不对称，注意）。

**媒体大小上限**：入站保存上限 100MB（`media-download.js`）。出站上限 **UNKNOWN**。

### 2.5 QR 登录状态机

输入：`get_qrcode_status` 响应的 `status` 字段。上游实现（`login-qr.js waitForWeixinLogin`）+ goto 适配。

```
        ┌─────────┐  get_bot_qrcode   ┌──────────┐
        │  IDLE   │ ────────────────▶ │ QR_READY │
        └─────────┘                   └────┬─────┘
                    ┌──────────────────────┘ 长轮询(35s) + 轮次间 sleep 1s
                    ▼
  ┌─────────────┐   wait      ┌───────────────┐  scaned  ┌──────────────┐
  │ (继续轮询) ◀│──────────── │  POLLING      │────────▶ │ WAIT_CONFIRM │
  └─────────────┘             └──┬───┬───┬───┬┘          └──────┬───────┘
                                 │   │   │   │                   │ confirmed
        need_verifycode ─────────┘   │   │   └── scaned_but_redirect│
                 ▼                   │   │            ▼             ▼
        ┌──────────────────┐         │   │   切换轮询 host 为   ┌────────────┐
        │ NEED_VERIFY_CODE │         │   │   https://{redirect_│ CONFIRMED  │
        │ (UI 收集配对码,   │         │   │   host}，继续轮询   │ 落盘凭据   │
        │  立即带 verify_code│        │   │                    └────────────┘
        │  重新轮询,无 1s等待)│        │   │
        └──────────────────┘         │   │
             │ 再次 need_verifycode  │   │
             │ = 上次输错(retry=true) │   │
   expired ◀┘        verify_code_blocked
      │                        │
      ▼                        ▼
  ┌───────────────────────────────┐  刷新计数 >2（第3次失效）  ┌────────┐
  │ QR_REFRESHING（重新 get_bot_  │ ─────────────────────────▶ │ FAILED │
  │ qrcode，重置 pending 码与扫码态）│                            └────────┘
  └───────────────────────────────┘
      │ binded_redirect（任一时刻）
      ▼
  ┌───────────────┐   480s 总 deadline 到期
  │ ALREADY_BOUND │ ─────────────────────────▶ TIMEOUT
  └───────────────┘
```

**转移规则与事实细节**：

| 输入 | 动作 | 事实来源 |
|---|---|---|
| `wait` | 继续轮询 | login-qr.js |
| `scaned` | 若存在 pendingVerifyCode → 视为验证通过并清除；进入 WAIT_CONFIRM | 同上 |
| `need_verifycode` | 调 `LoginUiFlow.requestVerifyCode(retry=已有pending)`；存 pending；**立即**带 `&verify_code=` 重新轮询（跳过 1s sleep）；再次进入该状态即 retry=true（输错提示） | 同上 |
| `expired` | 刷新二维码（重新 get_bot_qrcode，替换 qrcode/qrcode_img_content，重置扫码态）。计数器初始 1，每次 expired/blocked 先自增再判断 `>3` 放弃 → 实际最多刷新 **2 次** | 同上 |
| `verify_code_blocked` | 清 pending 配对码 + 刷新二维码（同上计数）；UI 提示"多次输入错误" | 同上 |
| `binded_redirect` | 终态 ALREADY_BOUND：该 bot 已绑定，本地凭据视为有效，不落盘 | 同上（依赖 local_token_list 识别） |
| `scaned_but_redirect` | 读 `redirect_host` → 轮询 base 切为 `https://{redirect_host}`（仅 QR 轮询阶段；缺失时按原 host 继续） | 同上 |
| `confirmed` | **必须含 `ilink_bot_id`** 否则失败；提取 `bot_token`/`baseurl`/`ilink_user_id` → 落盘（2.9）→ 清理同 userId 的旧账号 → CONFIRMED | 同上 |
| 客户端 35s 超时 / 网关错误 | 一律视为 `wait` 继续轮询 | pollQRStatus catch |
| 会话新鲜度 | 登录会话 5 分钟 TTL（刷新二维码会重置 startedAt）；总等待 deadline 默认 480000 ms | ACTIVE_LOGIN_TTL_MS / waitForWeixinLogin |

goto 适配要点：
- CLI 形态：`requestVerifyCode` 走 stdin；Compose 形态走弹窗。`LoginUiFlow` 已抽象。
- 登录成功后触发 `notifystart`（对齐上游 gateway.startAccount）。

### 2.6 getupdates 长轮询循环设计（UpdatesPoller）

结构（对应 `monitor/monitor.js`，goto 用协程实现）：

```
启动:
  buf = SyncBufStore.load() ?: ""            // 持久化游标恢复
  loop:
    resp = getupdates(baseUrl, token, buf, timeout = nextTimeoutMs, 外部 abort 可取消)
    ├─ 客户端超时(AbortError) → 视为 { ret:0, msgs:[], buf 不变 }，继续   // 正常控制流
    ├─ ret!=0 或 errcode!=0:
    │    ├─ errcode/ret == -14 (STALE_TOKEN) → SessionPauseGuard.pause(1h)，
    │    │    暂停**全部**收发请求，sleep(剩余暂停时长) 后继续轮询；计数清零
    │    └─ 其他 → 失败计数 +1；<3 次: sleep 2s 重试；≥3 次: sleep 30s 退避（计数清零）
    ├─ 成功:
    │    resp.longpolling_timeout_ms > 0 → nextTimeoutMs = 该值（服务端自适应）
    │    resp.get_updates_buf 非空 → 立即持久化（崩溃安全点）并更新内存 buf
    │    逐条 msg → 消息管线(下) → listener.onMessage
    └─ 网络异常 → 同失败计数退避（DNS/TCP/TLS 分类仅用于日志）
stop:
  外部 abort → 取消在途长轮询（合并内部超时与外部 signal）→ notifyStop
```

**消息管线（poller → listener 之间）**：
1. 幂等检查：`message_id`（uint64 字符串）已在本次运行集/DB 中 → 丢弃（buf 语义是 at-least-once，崩溃重启会重放）。
2. `context_token` 写 ContextTokenStore（内存 + 磁盘，键 `peerId`）→ 即 InboundMessage.replyTicket。
3. 媒体解析：按优先级 `IMAGE > VIDEO > FILE > VOICE(无text)` 找首个含 `encrypt_query_param` 或 `full_url` 的 item；主 item_list 无媒体时回退查 TEXT item 的 `ref_msg.message_item`（引用媒体）；下载+解密落盘（2.8）。
4. 引用展开（ref_msg）→ `Quoted` part。
5. 组装 `InboundMessage(raw = 完整原始 JSON)` → listener。

**token 过期（-14）处理设计**：
- 事实：上游**没有**刷新/重登 API 的自动调用；`bot_token` 无刷新端点（**UNKNOWN** 是否存在，确认位置：全 dist 无 refresh 相关端点）。策略仅是 1 小时暂停（`session-guard.js SESSION_PAUSE_DURATION_MS`）。
- goto：暂停期间 `status.pausedUntilMs` 上报；到期自动恢复轮询；连续两轮暂停 → status 标记 TOKEN_STALE，管理端提示重新扫码。

**baseurl / redirect 处理设计**：
- QR 阶段 redirect（`scaned_but_redirect`）只影响 QR 轮询 host，见 2.5。
- 账号阶段：登录 confirmed 返回的 `baseurl` 是该账号的长期 API base，`getupdates/sendmessage/getuploadurl/...` 全部使用它；为空回退 `https://ilinkai.weixin.qq.com`（`accounts.js resolveWeixinAccount`）。
- **运行期 redirect**：上游 getupdates 循环不处理任何 redirect 字段（事实）。goto 保留防御性观察点：若响应出现未知 redirect/baseurl 字段 → 记录 raw、告警、不自动切换（UNKNOWN，见 §5-U13）。

**并发模型**：单账号单循环协程；`send` 与 poller 并行但共享 SessionPauseGuard（暂停时 send 直接抛 `ChannelException(TOKEN_STALE)`）。上游在每次 send 前调 `assertSessionActive`（`channel.js sendWeixinOutbound`）。

### 2.7 context_token 与 typing

**context_token（replyTicket）生命周期**（`messaging/inbound.js` 事实）：
- 每条入站消息携带，出站 `msg.context_token` 必须**逐字回传**（最后一条入站消息的值）。
- 持久化：每账号一个 `{ peerId: token }` 映射，落盘、启动时恢复（重启后仍能对老用户发送）。
- 缺失时：仍允许发送（上游仅 warn，"sending without context"）；服务端如何处理无 context 的发送 **UNKNOWN**。
- goto：ContextTokenStore 存 peerId→ticket 映射；send 时优先 `OutboundMessage.replyTicket`，缺省查 store。

**typing**（`api/config-cache.js` + `process-message.js` 事实）：
- `getconfig(ilink_user_id, context_token)` → `typing_ticket`；每用户缓存 TTL = 24h 内随机时刻刷新；失败指数退避 2s→最大 1h；从未成功 → ticket 为空字符串 → typing 禁用。
- `sendtyping(status=1)` 回复开始时发送，`status=2` 结束；运行中每 **5s** keepalive 重发 status=1。

### 2.8 媒体收发与 SILK/图片解密策略

**入站**（`media-download.js` 策略，goto 保留）：
- 每条消息至多解析**一个**媒体 item（优先级 IMAGE > VIDEO > FILE > VOICE(且无 text)）；引用媒体（TEXT item 的 ref_msg 内）作回退。
- 图片：key 源 `image_item.aeskey`(hex) 优先 → 归一 base64 → 下载密文 → AES-ECB 解密 → 存 `data/media/inbound/{ulid}.{ext}`。
- 语音：下载解密得 **SILK** 裸流 → `SilkTranscoder` 转 WAV（silk-wasm `decode(buf, 24000)` → pcm_s16le mono → 44 字节 WAV 头包装，`silk-transcode.js`）；转码不可用/失败 → 保存原始 `.silk`（mime `audio/silk`），并把 `voice_item.text`（渠道 ASR）作为文本主体。
- 文件：`file_item.file_name` 决定 mime（扩展名映射表 `media/mime.js`，goto 内置同表）。
- 视频：解密存 `video/mp4`（容器格式假设来自上游事实）。
- 所有媒体**不向渠道外暴露 CDN URL**，只交付本地路径；原始 CDN 参数保留在 `raw_json` 中（审计 + 可重取）。

**出站**（`send-media.js` 路由 + `cdn/upload.js`）：
- 按 mime 路由：`video/*` → media_type=2 + `video_item`；`image/*` → media_type=1 + `image_item`；其余 → media_type=3 + `file_item`（file_name = basename）。VOICE 出站路径上游**不存在** → goto 同样不提供（能力声明 outboundKinds 不含 VOICE）。
- 流程：读文件→MD5→随机 aeskey→`getuploadurl`→整体 AES-ECB 加密→CDN POST→`x-encrypted-param`→`sendmessage`（caption 文本作为**独立** TEXT 消息先发，媒体 item 恒单元素单请求）。
- key 形态不对称（2.4 末段）：`getuploadurl` 用 hex、发送 item 用 base64(raw16)。

**SilkTranscoder 平台策略**：定义接口 `SilkTranscoder { suspend fun silkToWav(silk: ByteArray): ByteArray? }`。
- JVM/Android 的 silk 解码实现为 **UNKNOWN 决策点**（silk-wasm 是 Node/wasm 生态；JVM 需要移植 silk SDK native 库或等价物，确认位置：`media/silk-transcode.js` 仅此一处 + 需另选 native 方案）。
- **M0 决策**：提供 `NoOpSilkTranscoder`（返回 null → 存原始 silk + 使用 ASR 文本）；M0 验收只要求图片收发，语音转码延后。真实转码器作为 M1+ 的独立 actual 实现。

### 2.9 凭证与状态存储格式（goto 落盘设计）

目录（goto data 目录；Android = app 私有目录，服务器 = data 目录，对齐 DESIGN.md §3）：

```
data/
├── credentials/
│   └── ilink-account.json          # 凭证（0600，token 加密）
├── state/
│   ├── ilink-sync.json             # get_updates_buf 游标
│   └── ilink-context-tokens.json   # peerId → context_token 映射
└── media/inbound/                  # 解密后的入站媒体
```

**ilink-account.json**（对应上游 `accounts/{id}.json` 的 `{token, savedAt, baseUrl, userId}`，goto 增加加密）：

```json
{
  "account_id": "hex@im.bot",
  "base_url": "https://...",
  "owner_peer_id": "xxx@im.wechat",
  "token_cipher": "aes256gcm:v1:<base64(nonce|ciphertext|tag)>",
  "key_source": "passphrase|os-keychain|plain-dev",
  "saved_at": "2026-11-29T15:04:05Z"
}
```

- `token_cipher`：AES-256-GCM。`key_source` 决定 KEK 来源：`os-keychain`（Windows DPAPI / Android Keystore，M3）、`passphrase`（环境变量 `GOTO_CRED_PASSPHRASE` 派生，HKDF）、`plain-dev`（M0 开发态明文，文件头保留该字段以便后续迁移）。上游不加密（仅 chmod 600）——goto 按 DESIGN.md §3.4 "bot token 单独加密存储" 加密。
- `owner_peer_id` = 登录返回的 `ilink_user_id`，即默认放行的消息来源（上游事实：allowFrom 缺省 = [账号 userId]，`process-message.js` L114-123）。goto Q1 单人模式：**非 owner 的入站消息默认丢弃**（计数日志），替代上游 pairing/allowFrom 文件机制。

**ilink-sync.json**：`{ "get_updates_buf": "..." }`（对应上游 `{accountId}.sync.json`）。每次响应非空 buf 时同步写盘（崩溃安全：buf 持久化先于消息处理）。

**ilink-context-tokens.json**：`{ "<peerId>": "<token>" }`（对应上游 `{accountId}.context-tokens.json`）。

**账号索引**：上游有 `accounts.json` 数组（多账号）。goto 单账号，`ilink-account.json` 即索引，不再另设。

### 2.10 错误分类与重试矩阵

| 场景 | 上游事实 | goto 策略 |
|---|---|---|
| getupdates 网络错误 | 失败计数，2s 重试，≥3 次退避 30s | 同 |
| getupdates `ret/errcode != 0` 且非 -14 | 同上 | 同；raw 响应记日志 |
| `errcode/ret == -14` | 全通道暂停 1h | 同 + status 上报（2.6） |
| sendmessage `ret != 0` | 抛错（含 errmsg） | `ChannelException(RETRYABLE)`；上层决定是否重发 |
| CDN 上传 4xx | 立即失败（`x-error-message`） | FATAL of send：不重试 |
| CDN 上传 5xx/网络 | 重试 ≤3 次 | 同 |
| QR 轮询网关错误（如 CF 524） | 视为 wait | 同 |
| getconfig 失败 | 静默，退避重取，typing 降级禁用 | 同 |
| 媒体下载/解密失败 | 该条消息按无媒体降级（占位文本） | 同：Text part 保留媒体占位标签 |
| 本地 fetch 超时分类 | AbortError=timeout；ENOTFOUND/EAI_AGAIN=dns；ECONNREFUSED/ETIMEDOUT…=tcp；SSL/TLS/CERT=tls | 分类仅用于日志/诊断（`api.js classifyFetchError`） |

---

## 3. 协议契约测试方案（fixture 录制）

### 3.1 目标与边界

- iLink 无公开文档/proto，**fixture 是协议回归的唯一护栏**：字段增删、错误码变化、CDN header 变化都能被测试捕获。
- 边界：CDN/服务端行为无法离线复现 → fixture 测试覆盖**解析/序列化/状态机/加解密**；端到端行为由 M0 验收（真机）覆盖。

### 3.2 录制方式（Recorder）

设计一个 `RecordingIlinkHttp`（实现与 `IlinkHttp` 相同接口的装饰器），由环境变量 `GOTO_ILINK_RECORD_DIR` 启用：

- 每次请求/响应追加一行 JSONL：`{ ts, method, url, reqHeaders(脱敏), reqBody, status, respHeaders, respBody }`。
- CDN 二进制传输记录元数据而非字节：`{ sha256, size, direction, keyHeader 摘要 }`；另存原始密文文件（fixture 加解密 round-trip 需要）。
- **脱敏规则**（保持结构与长度，便于断言）：`Authorization`、`token`、`aeskey`、`aes_key`、`qrcode`、`verify_code`、`context_token`、`local_token_list[*]` → `<REDACTED:len=N>`。

### 3.3 fixture 目录与内容清单

```
channel-ilink/src/jvmTest/resources/fixtures/
├── qr-login/
│   ├── get_bot_qrcode.req/resp.json          # 含 local_token_list 空/非空两版
│   ├── qr-status.wait.json                   # 各 status 一份：wait/scaned/
│   ├── qr-status.need_verifycode.json        #   need_verifycode/expired/
│   ├── qr-status.expired.json                #   verify_code_blocked/
│   ├── qr-status.verify_code_blocked.json    #   binded_redirect/
│   ├── qr-status.scaned_but_redirect.json    #   scaned_but_redirect/confirmed
│   └── qr-status.confirmed.json
├── updates/
│   ├── msg.text.json                         # 每种 item type ≥1 条真实报文
│   ├── msg.image.json                        #   （含 image_item.aeskey hex 变体
│   ├── msg.voice.json                        #    与 media.aes_key base64 变体）
│   ├── msg.file.json
│   ├── msg.video.json
│   ├── msg.quote.json                        # ref_msg（含 partial_text）
│   ├── msg.voice_with_asr.json               # voice_item.text 存在
│   ├── resp.error.ret14.json                 # errcode -14
│   └── resp.error.ret_other.json
├── send/
│   ├── sendmessage.text.req/resp.json        # 含 uint64 message_id 响应
│   ├── sendmessage.image.req.json            # 校验 aes_key base64 / mid_size
│   └── sendmessage.file.req.json             # 校验 len 为明文尺寸字符串
├── upload/
│   ├── getuploadurl.req/resp.json            # resp 含 upload_full_url 与 upload_param 两版
│   └── cdn-upload.meta.json                  # 请求/响应 header（x-encrypted-param、x-error-message）
└── media/
    ├── sample.silk + sample.expected.wav     # SILK→WAV golden（24kHz mono s16le）
    ├── sample.aes-ecb.enc + .plain           # 加解密 round-trip golden
    └── uint64/cases.json                     # message_id > 2^53 的解析用例集
```

### 3.4 测试矩阵

| 测试 | 输入 | 断言 |
|---|---|---|
| uint64 安全解析 | `parseWeixinApiJson` 语义等价实现 + `uint64/cases.json` | >2^53 的 `message_id/msg_id/svr_id` 保留为精确字符串；字符串内部同名文本不被误改写 |
| DTO 反序列化回归 | `updates/*.json` | 每条 fixture 解析成功且字段映射正确（含判别 type） |
| DTO 序列化回归 | 构造 OutboundMessage | `send/*.req.json` 逐字段比对（含 base_info、message_type/state、key 形态） |
| QR 状态机表驱动 | `qr-status.*` 序列驱动 | 状态转移、刷新计数上限（2 次）、redirect host 切换、confirmed 必需字段缺失 → FAILED |
| 长轮询循环 | 模拟 IlinkHttp 序列（错误→-14→成功） | 退避节奏（2s/30s）、-14 暂停 1h、buf 持久化时机、longpolling_timeout_ms 采纳 |
| AES-ECB round-trip | `media/sample.aes-ecb.*` | 密文尺寸公式 ceil((n+1)/16)*16；双编码 key 解析（raw16 / hex32） |
| CDN header 契约 | `upload/cdn-upload.meta.json` | 上传 URL 拼装、x-encrypted-param 提取、4xx 不重试/5xx 重试 3 次 |
| SILK golden | `sample.silk` | WAV 头 44 字节 + 24000Hz mono s16le（转码器可用时） |

### 3.5 录制与回归流程

1. 真机跑 M0 echo bot（Recorder 开启）→ 一轮完整登录 + 收发即产出全部 fixture。
2. 每次协议行为变更/插件版本升级（2.4.x → 新版）→ 重录 → diff fixture → 更新断言 → 提交。
3. fixture 与实现同仓库；`get_bot_qrcode`/`get_qrcode_status` 无需真实凭据即可单独录制（QR 阶段无鉴权），优先录制。

---

## 4. M0 验证里程碑实现清单（文件级）

目标（DESIGN.md §6 M0）：QR 登录 → 手机微信发消息 → bot 原样 echo 文本 + 图片收发；凭据重启可恢复。

```
goto/
├── settings.gradle.kts                        # include(":channel-api", ":channel-ilink")
├── gradle/libs.versions.toml                  # kotlin 2.x, ktor-client, kotlinx-serialization-json,
│                                              # kotlinx-coroutines, kermit；测试: kotlin-test, coroutines-test
├── channel-api/
│   ├── build.gradle.kts                       # kotlin("multiplatform"); jvm 目标（M0）；无第三方运行时依赖
│   └── src/commonMain/kotlin/goto/channel/
│       ├── ChannelAdapter.kt                  # 接口（§1.3）
│       ├── InboundListener.kt                 # fun interface
│       ├── LoginFlow.kt                       # LoginUiFlow / LoginState / QrCode
│       ├── ChannelMessage.kt                  # PeerId/ProviderMessageId/LocalMediaFile/ContentPart/
│       │                                      #   InboundMessage/OutboundMessage/SendReceipt
│       ├── ChannelCapabilities.kt             # ChannelCapabilities/ContentKind/ChatScope
│       ├── ChannelAccount.kt
│       ├── ChannelStatus.kt
│       └── ChannelException.kt                # severity 三态
├── channel-ilink/
│   ├── build.gradle.kts                       # jvm 目标；ktor-client-cio + json、serialization、coroutines
│   ├── src/jvmMain/kotlin/goto/channel/ilink/
│   │   ├── IlinkChannelAdapter.kt             # SPI 实现：login/start/stop/send/setTyping 装配
│   │   ├── IlinkConfig.kt                     # baseUrl/cdnBaseUrl/routeTag/botAgent/超时/目录配置
│   │   ├── protocol/
│   │   │   ├── IlinkHttp.kt                   # POST/GET 封装：公共 header 组装、超时、abort 合并、错误分类
│   │   │   ├── IlinkEndpoints.kt              # §2.2 全端点函数签名（getupdates/sendmessage/getuploadurl/...）
│   │   │   ├── IlinkDtos.kt                   # 请求/响应 DTO（kotlinx.serialization；uint64 字段为 String）
│   │   │   ├── IlinkJson.kt                   # uint64 安全解析（message_id/msg_id/svr_id 前置引号扫描）
│   │   │   └── BaseInfo.kt                    # base_info + bot_agent 净化 + client_version 计算
│   │   ├── auth/
│   │   │   ├── QrLoginClient.kt               # get_bot_qrcode / get_qrcode_status 调用
│   │   │   ├── QrLoginStateMachine.kt         # §2.5 状态机（纯逻辑，可测）
│   │   │   └── LoginStates.kt                 # SPI LoginState ↔ 内部状态的映射
│   │   ├── poll/
│   │   │   ├── UpdatesPoller.kt               # §2.6 长轮询循环（协程 + 外部 abort）
│   │   │   ├── SessionPauseGuard.kt           # -14 → 1h 暂停；assertActive
│   │   │   └── InboundPipeline.kt             # 幂等/context_token/媒体解析/引用展开/InboundMessage 组装
│   │   ├── outbound/
│   │   │   └── MessageSender.kt               # text 拆分(4000)、媒体 mime 路由、client_id 生成
│   │   ├── media/
│   │   │   ├── CdnClient.kt                   # 上传（重试/4xx 中断）与下载（full_url/fallback）
│   │   │   ├── AesEcb.kt                      # AES-128-ECB PKCS7（javax.crypto）+ 尺寸公式
│   │   │   ├── AesKeyCodec.kt                 # parseAesKey 双编码 + image_item.aeskey hex 归一
│   │   │   ├── SilkTranscoder.kt              # 接口 + NoOpSilkTranscoder（M0）
│   │   │   ├── MimeMap.kt                     # 扩展名↔mime 表（对齐 media/mime.js）
│   │   │   └── MediaStorage.kt                # data/media/inbound 落盘 + 100MB 上限
│   │   ├── store/
│   │   │   ├── CredentialStore.kt             # ilink-account.json 读写（token_cipher，key_source 三态）
│   │   │   ├── UpdatesBufStore.kt             # ilink-sync.json
│   │   │   └── ContextTokenStore.kt           # ilink-context-tokens.json（内存+盘）
│   │   ├── Recording.kt                       # RecordingIlinkHttp（GOTO_ILINK_RECORD_DIR，§3.2）
│   │   └── tools/
│   │       ├── QrLoginCli.kt                  # main()：终端 QR（渲染链接 + verify code stdin）→ 落盘凭据
│   │       └── EchoBot.kt                     # main()：start(listener) → 文本原样 echo；图片 下载解密→
│   │                                          #   重新上传加密→发回；owner 放行过滤；-14 暂停可见
│   └── src/jvmTest/kotlin/goto/channel/ilink/
│       ├── protocol/IlinkJsonTest.kt          # uint64 cases
│       ├── protocol/DtoRoundTripTest.kt       # fixtures/updates/* + send/* 回归
│       ├── auth/QrLoginStateMachineTest.kt    # 表驱动（fixture 驱动）
│       ├── poll/UpdatesPollerBackoffTest.kt   # 退避/-14/longpolling_timeout_ms/buf 持久化
│       ├── media/AesEcbTest.kt                # 尺寸公式 + round-trip + 双编码 key
│       ├── media/CdnClientContractTest.kt     # 本地 mock HTTP 断言 header 契约
│       └── resources/fixtures/                # §3.3 目录
├── docs/CHANNEL-DESIGN.md                     # 本文档
└── (不建) core/ gateway/ server/ android-app/  # M0 范围外，Q10：先验证微信链路
```

**M0 验收步骤（对齐 DESIGN.md）**：
1. `QrLoginCli` 扫码登录 → `ilink-account.json` 落盘（含 baseurl/owner_peer_id）。
2. `EchoBot` 启动 → 手机发文本 → 原样回复（context_token 回传）。
3. 手机发图片 → EchoBot 解密落盘 → 重加密上传 → 图片发回。
4. 重启 EchoBot → sync buf 恢复、context token 恢复、对同一用户可主动发送。
5. 全程 Recorder 产出 §3.3 fixtures 并入库。

**M0 明确不做**：语音转码（存 silk + ASR 文本）、引用回复发送、typing（可留接口）、多账号、加密凭证真实 KEK（plain-dev）。

---

## 5. UNKNOWN 汇总（按确认优先级）

| # | 问题 | 确认位置 | 影响 |
|---|---|---|---|
| U1 | WeixinMessage 完整字段集（dist 无 proto；已观察 7 字段见 §2.3） | 抓包 + `api.js getUpdates`；若能获取 openclaw 主仓 proto 更佳 | 消息模型完备性 |
| U2 | `get_bot_qrcode` 响应除 qrcode/qrcode_img_content 外的字段 | `login-qr.js fetchQRCode` + 抓包 | QR 有效期预测 |
| U3 | `get_qrcode_status` 响应完整字段（confirmed 是否带 ret/errmsg） | `login-qr.js pollQRStatus` | 状态机健壮性 |
| U4 | `sendmessage` 响应除 ret/errmsg/message_id 外字段 | `api.js sendMessage` + 抓包 | 发送回执 |
| U5 | `getuploadurl` 响应除 upload_full_url/upload_param 外字段；thumb 流程语义（no_need_thumb=true 从未验证） | `api.js getUploadUrl`、`cdn/upload.js` | 缩略图支持 |
| U6 | `media.full_url` 出现时机与形态 | `media-download.js` / `pic-decrypt.js` | 下载 URL 策略 |
| U7 | `message_state` NEW/GENERATING 的用途（流式草稿？） | `api/types.js`（本插件未用） | 未来流式回复 |
| U8 | voice_item 除 media/text 外字段（时长等） | `media-download.js` + 抓包 | 语音体验 |
| U9 | errcode -14 之外的关键错误码表；errcode 与 ret 关系 | `monitor.js` / `session-guard.js` + 抓包 | 错误分类精度 |
| U10 | 无 context_token 的 sendmessage 服务端行为（拒绝 or 降级） | `send.js`（仅 warn）+ 真机实验 | 发送兜底 |
| U11 | JVM/Android 侧 SILK 解码选型（silk-wasm 不可用） | 需另行调研（silk SDK native） | M1+ 语音 |
| U12 | 出站媒体大小上限；入站 image_item.mid_size 在入站报文中的含义 | `media-download.js` / `send.js` + 抓包 | 媒体限制 |
| U13 | getupdates 响应是否可能携带 redirect/baseurl 变更（运行期 IDC 迁移） | `monitor.js`（未处理）+ 长期观察 | baseurl 热切换 |
| U14 | `getupdates`/`sendmessage` 是否强校验 `iLink-App-ClientVersion`/`bot_agent`（版本门禁） | 长期观察 + 版本升级实验 | 版本升级策略 |
