# goto

**给 AI 的长期记忆系统。** 让 AI 不只是记住你说过什么，而是理解你经历过什么、曾经如何思考、现在如何思考，以及这些变化是怎样发生的。

微信私聊作为日常入口，记忆核心独立于任何模型（换模型零改动），Jetpack Compose 管理端让你随时检查系统对你的理解是否正确。

## 核心理念

- **记忆 ≠ 摘要**：情景记忆（episodic）与提炼记忆（semantic）并存，保留经历细节
- **推断 ≠ 事实**：每条记忆带置信度三态（user_stated / inferred / synthesized），注入 prompt 时分层呈现
- **不覆盖旧观点**：只追加版本链 + superseded 指针，观点演变全程可追溯
- **允许矛盾**：冲突记忆共存成对呈现，不强行仲裁
- **可追溯**：每条记忆可回答「你为什么认为我有这个观点？」——来源消息 + 版本链 + 调用历史
- **记忆与人格分离**：同一套记忆可被任何模型/人格使用
- **可迁移**：Markdown 导出，数据库负责检索，文件负责可读

## 架构

```
微信(iLink 协议) ──► Chat Gateway ──► Memory Core ──► LLM (OpenAI 兼容)
                        │                │
                        │ 人格模板        │ SQLite + FTS5 + sqlite-vec
                        ▼                ▼
                   Android 管理端 (Compose) ◄── HTTP API ──► 桌面/服务器
```

六个 Gradle 模块，Kotlin Multiplatform（JVM 服务器 + Android 双形态，同一套代码）：

| 模块 | 职责 |
|---|---|
| `channel-api` | 渠道适配 SPI（可插拔：iLink / 未来 Hook 等） |
| `channel-ilink` | 微信 iLink 官方协议客户端（QR 登录 / 长轮询 / 媒体加解密） |
| `core` | 记忆核心：存储、提取管线、混合检索、分层注入、实体关系 |
| `gateway` | 编排：会话分段、人格模板、tools 循环、compact |
| `server` | 统一入口（login / bot / api 三模式）+ Ktor HTTP API |
| `android-app` | Compose 管理端 + 内嵌本地服务器 + 前台服务 |

## 快速开始

```powershell
# 1. QR 扫码登录微信 bot
gradle :server:runServer "-Pargs=login ./data"

# 2. 启动记忆版 bot（需配置 LLM）
$env:GOTO_LLM_BASE_URL = "https://api.deepseek.com/v1"   # 任意 OpenAI 兼容端点
$env:GOTO_LLM_API_KEY  = "<your-key>"
$env:GOTO_LLM_MODEL    = "deepseek-chat"
gradle :server:runServer "-Pargs=bot ./data"

# 3. 管理端 API（14 端点：记忆/画像/会话/实体/导出）
gradle :server:runServer "-Pargs=api ./data"
# 浏览器打开 http://localhost:8718/api/status

# 4. Android 管理端
gradle :android-app:assembleDebug   # APK 在 android-app/build/outputs/apk/debug/
```

## 日常体验是什么样的

1. 你在微信里对 bot 说「我对花生过敏」
2. 会话关闭（静默 5 分钟）后，提取管线自动把这句话变成一条 `user_stated` 记忆
3. 之后某天你问「我能吃什么坚果？」——bot 检索到这条记忆，如实回答
4. 管理端里你能看到这条记忆的来源消息、置信度、以及它被引用的每一次记录
5. 你改主意了（「我现在能吃花生了」）——旧观点不会被删除，版本链记录演变，检索时新旧并存带时间标注

## 记忆分类

| 类型 | 含义 |
|---|---|
| episodic | 发生过的事/经历（时间、地点、经过） |
| semantic | 从经历中提炼的事实与观点 |
| procedural | 做事方式与习惯流程 |
| user_model | 性格/心智模式的画像层结论（多源佐证才输出） |

## 检索设计

三通道候选（向量 KNN + FTS5 全文 + importance 保底）→ 线性加权评分（语义 0.45 / 全文 0.25 / 时间衰减 0.15 / 重要度 0.15，权重可配）→ 分层注入（确定事实 / 历史观点 / 模型推断，token 预算 45/35/20）。embedding 不可用时自动降级 FTS-only，记忆写入永不因向量失败而失败。

## 依赖

- Kotlin 2.1 + Ktor 3 + SQLDelight 2 + Compose
- SQLite（FTS5 内置）+ sqlite-vec（可选，降级安全）
- 任何 OpenAI 兼容 LLM 端点（DeepSeek / Kimi / GLM / OpenRouter / 本地 ollama…）

## 协议与致谢

微信接入采用腾讯 iLink bot 协议（参考腾讯微信团队维护的 @tencent-weixin/openclaw-weixin 插件的公开行为，独立实现，不依赖 OpenClaw）。协议为官方 bot 接口，仅支持私聊。

项目灵感来自对个人 AI 长期记忆的长期思考。SillyTavern 的记忆组织方式作为参考之一（**仅思路参考，未复制任何代码**，详见 [LICENSING.md](./LICENSING.md) §4）。

## License

**双授权：AGPL-3.0 + 商业授权**

- **个人自用 / 开源** → [AGPL-3.0](./LICENSE)，免费
- **闭源商业 / SaaS 不公开源码** → 需商业授权，见 [LICENSING.md](./LICENSING.md)

为什么是 AGPL：这是一套处理个人最私密记忆数据的系统。AGPL 保证任何人拿它做在线服务时，
用户都有权查看它究竟如何处理自己的数据——这与本项目「记忆必须可追溯、可信、可审计」的
核心原则一致。

第三方依赖（Kotlin / Ktor / SQLDelight / Compose / MIUIX / ZXing 等）均为 Apache-2.0
等宽松许可证，与 AGPL-3.0 兼容，清单见 [LICENSING.md](./LICENSING.md) §3。
