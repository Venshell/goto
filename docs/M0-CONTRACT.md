# M0 实现分工契约（channel-ilink 模块）

本文档是三个并行实现者的共同契约。接口签名以代码为准，文档冲突时代码赢。

## 模块基础

- Gradle 模块 `:channel-ilink`（KMP，jvm 目标），已配置依赖：coroutines/serialization/ktor-client/core-api
- 包根：`goto.channel.ilink`
- SPI 依赖：`goto.channel.*`（channel-api，已编译通过，**禁止修改**）
- 设计依据：`docs/CHANNEL-DESIGN.md` §2（协议事实）、§2.5（状态机）、§2.6（长轮询）、§2.4（媒体）
- 协议 DTO 字段名必须与设计文档 §2.2/§2.3 一致（从官方插件源码提取，勿自行发明）

## 目录归属（严格按此分工，越界文件不要动）

### 实现者 A：协议层（protocol/ + auth/）
```
src/commonMain/kotlin/goto/channel/ilink/protocol/
  IlinkHttp.kt        # POST/GET 封装：公共 header（iLink-App-Id/iLink-App-ClientVersion/
                      #   AuthorizationType/X-WECHAT-UIN/SKRouteTag）、超时、错误分类
  IlinkEndpoints.kt   # 全端点函数：getBotQrcode/getQrcodeStatus/getUpdates/sendMessage/
                      #   getUploadUrl/getConfig/sendTyping/notifyStart/notifyStop
  IlinkDtos.kt        # 请求/响应 DTO（@Serializable；uint64 字段一律 String）
  IlinkJson.kt        # uint64 安全解析（message_id/msg_id/svr_id 等数字→字符串前置处理）
  BaseInfo.kt         # base_info 构造 + bot_agent 净化 + client_version 计算(0x00MMNNPP)
src/commonMain/kotlin/goto/channel/ilink/auth/
  QrLoginClient.kt    # get_bot_qrcode / get_qrcode_status 调用（FIXED_BASE_URL 起点）
  QrLoginStateMachine.kt  # §2.5 状态机：纯逻辑，输入 status 字符串 → 状态转移 + 动作
  LoginStates.kt      # 内部状态 ↔ SPI LoginState 映射
```

### 实现者 B：媒体与存储层（media/ + store/）
```
src/commonMain/kotlin/goto/channel/ilink/media/
  AesEcb.kt           # AES-128-ECB PKCS7 加解密 + 密文尺寸公式 ceil((n+1)/16)*16
                      #   （JVM 用 javax.crypto；KMP expect/actual 留口）
  AesKeyCodec.kt      # parseAesKey 双编码（base64(raw16) | base64(hex32)）+
                      #   image_item.aeskey hex 归一（CHANNEL-DESIGN §2.4 关键事实）
  CdnClient.kt        # 上传：getuploadurl→AES加密→POST密文→读 x-encrypted-param header
                      #   （4xx 立即失败/5xx 重试3次）；下载：full_url 或
                      #   {cdnBase}/download?encrypted_query_param=... → 解密
  SilkTranscoder.kt   # 接口 + NoOpSilkTranscoder（M0 不做语音转码）
  MimeMap.kt          # 扩展名↔mime 表
  MediaStorage.kt     # data/media/inbound 落盘 + 100MB 上限
src/commonMain/kotlin/goto/channel/ilink/store/
  CredentialStore.kt  # ilink-account.json：{ account_id, base_url, owner_peer_id,
                      #   token_cipher(plain-dev 直接存), key_source:"plain-dev" }
  UpdatesBufStore.kt  # ilink-sync.json：get_updates_buf 游标持久化
  ContextTokenStore.kt# peerId→context_token 映射（内存+盘）
```

### 实现者 C：装配层（adapter/poll/outbound/tools + 根）
```
src/commonMain/kotlin/goto/channel/ilink/
  IlinkChannelAdapter.kt   # 实现 ChannelAdapter：login/start/stop/send/setTyping
  IlinkConfig.kt           # baseUrl/cdnBaseUrl/routeTag/botAgent/超时/数据目录
src/commonMain/kotlin/goto/channel/ilink/poll/
  UpdatesPoller.kt         # §2.6 长轮询循环（协程；-14→SessionPauseGuard 1h 暂停；
                           #   失败退避 2s×3→30s；longpolling_timeout_ms 采纳；buf 持久化）
  SessionPauseGuard.kt     # -14 暂停状态（assertActive/pause/剩余时长）
  InboundPipeline.kt       # 幂等(message_id 去重)/context_token 存取/媒体解析/
                           #   引用展开/InboundMessage 组装
src/commonMain/kotlin/goto/channel/ilink/outbound/
  MessageSender.kt         # text 4000 字分片、媒体 mime 路由、client_id 生成(goto:前缀)
src/commonMain/kotlin/goto/channel/ilink/tools/
  QrLoginCli.kt            # main()：终端 QR（打印链接+verify code stdin）→ 落盘凭据
  EchoBot.kt               # main()：start→文本原样 echo；图片下载解密→重加密上传发回
```

## 公共约定

1. **目录/数据路径**：一切落盘走 `IlinkConfig.dataDir`（默认 `./data/ilink/`）
2. **日志**：kermit，tag 统一 `ilink`
3. **JSON**：kotlinx.serialization；`Json { ignoreUnknownKeys = true; isLenient = true }`；uint64→String
4. **HTTP**：ktor-client CIO；请求超时区分 35s（长轮询）/15s（常规）/10s（轻量）
5. **错误**：网络错误分类（dns/tcp/tls/timeout）仅日志用；对外抛 `ChannelException(severity)`
6. **测试**：`src/commonTest/kotlin/`，各自写各自组件的单测（A：状态机表驱动+JSON；
   B：AES round-trip+key codec；C：poller 退避逻辑用虚拟时间）
7. **fixture**：`src/commonTest/resources/fixtures/`，录制真实报文 JSON 放这里
8. 编译验证命令：
   `F:\tools\gradle\gradle-8.10.2\bin\gradle.bat :channel-ilink:compileKotlinJvm --console=plain -q`
   （JAVA_HOME 已是 JDK21）

## 跨人依赖接口（先行声明，防止对不上）

- C 的 `InboundPipeline` 依赖 B 的 `CdnClient.download(item)` 返回 `LocalMediaFile`
- C 的 `IlinkChannelAdapter.send` 依赖 B 的 `CdnClient.upload(file, mediaType, toUserId)` 返回 CDNMedia
- C 的 poller/adapter 依赖 A 的 `IlinkEndpoints.getUpdates(...)` 与 `QrLoginClient`
- 所有跨人调用的函数签名以本契约为准；A/B 实现时必须暴露这些签名：
```kotlin
// A 提供
class QrLoginClient(http: IlinkHttp, config: IlinkConfig) {
    suspend fun fetchQrCode(localTokens: List<String>): QrCodeResponse
    suspend fun pollQrStatus(qrcode: String, verifyCode: String?, baseUrl: String): QrStatusResponse
}
// B 提供
class CdnClient(http: IlinkHttp, config: IlinkConfig, storage: MediaStorage) {
    suspend fun downloadMedia(media: CdnMedia, imageHexKey: String?): LocalMediaFile
    suspend fun uploadFile(file: LocalMediaFile, mediaType: Int, toUserId: String): UploadResult
}
```
