# goto — AI 长期记忆系统设计文档

> 让 AI 不只是记住用户说过什么，而是理解用户经历过什么、曾经如何思考、现在如何思考，以及变化如何发生。

## 0. 已确认决策（Q1–Q11）

| # | 决策 | 结论 |
|---|---|---|
| Q1 | 用户定位 | 单人自用 + 开源。保留 user_id 字段，不做多租户机制 |
| Q2 | 微信接入 | 腾讯 iLink 官方协议自研 Kotlin 客户端（参考 @tencent-weixin/openclaw-weixin 2.4.x），渠道层可插拔抽象；仅私聊 |
| Q3 | 模型接入 | OpenAI 兼容 API 为底座 + 薄适配层，Memory Core 不感知具体模型 |
| Q4 | 部署形态 | 双形态：独立服务器（JVM）+ Android 内嵌本地服务器，同一套代码 |
| Q5 | 技术栈 | Kotlin KMP 全栈：Memory Core 纯 Kotlin 库；Ktor 后端；Compose 管理端 |
| Q6 | 存储 | SQLite 全家桶：业务表 + FTS5 全文 + sqlite-vec 向量 |
| Q7 | 记忆提取 | 批量异步管线为主 + 记忆 Tools 供聊天模型主动调用（双写入路径） |
| Q8 | 检索注入 | 自动注入（混合检索）+ Tools 深挖，双通道 |
| Q9 | 人格边界 | 人格放 Gateway 模板层，Memory Core 纯净不存人格 |
| Q10 | MVP 顺序 | 先验证微信链路（最大风险），再插记忆核心 |
| Q11 | 会话分段 | 单入口时间分段：gap≤5min 活跃 / 5min–1h 保温回归 / >1h 冷启动归档；阈值可配置。Compact 滚动压缩独立于分段。批量提取以会话关闭为触发点 |

## 1. 系统架构

```
┌─────────────────────────────────────────────────────────────────┐
│                        Android App (Compose)                     │
│  ┌──────────────┐  ┌──────────────────────────┐  ┌───────────┐  │
│  │ Memory        │  │ Chat/Status Monitor      │  │ Settings  │  │
│  │ Inspector     │  │ (会话流/召回审计/画像)     │  │ (模型/渠道)│  │
│  └──────┬───────┘  └──────────┬───────────────┘  └─────┬─────┘  │
│         └──────────────┬──────┴────────────────────────┘        │
│                  HTTP (JSON API, 本机 loopback 或远程)            │
│  ┌────────────────────────────────────────────────────────┐     │
│  │ Embedded Ktor Server (内嵌形态) + iLink Client 前台服务  │     │
│  └───────────────────────────┬────────────────────────────┘     │
└──────────────────────────────┼──────────────────────────────────┘
                               │ 同一套 API 契约
┌──────────────────────────────┼──────────────────────────────────┐
│  Server 形态 (JVM / 家里主机 / VPS)                                     │
│  ┌───────────────────────────┴────────────────────────────┐     │
│  │                    Ktor HTTP Server                     │     │
│  │   /api/memory  /api/chat  /api/session  /api/admin      │     │
│  └───┬──────────────┬──────────────┬───────────────┬──────┘     │
│      │              │              │               │            │
│  ┌───▼───┐   ┌──────▼─────┐  ┌────▼─────┐  ┌──────▼─────────┐  │
│  │Chat   │   │Memory      │  │Memory    │  │Memory          │  │
│  │Gateway│   │Processor   │  │Retriever │  │Inspector Svc   │  │
│  └───┬───┘   └──────┬─────┘  └────┬─────┘  └──────┬─────────┘  │
│      │              │              │               │            │
│  ┌───▼───────────┐  │         ┌────▼──────────────▼─────────┐  │
│  │Channel Layer  │  │         │        Memory Core           │  │
│  │ ┌───────────┐ │  │         │  ┌────────┐ ┌────────────┐  │  │
│  │ │iLink      │ │  │         │  │Memory  │ │Memory      │  │  │
│  │ │Adapter    │ │  │         │  │Store   │ │Search      │  │  │
│  │ │(Kotlin)   │ │  │         │  │(SQLite)│ │(FTS5+vec)  │  │  │
│  │ └───────────┘ │  │         │  └────────┘ └────────────┘  │  │
│  │ ┌───────────┐ │  │         │  ┌────────────────────────┐  │  │
│  │ │(future)   │ │  │         │  │Version/Conflict/Entity │  │  │
│  │ │Hook/其他  │ │  │         │  └────────────────────────┘  │  │
│  │ └───────────┘ │  │         └──────────────────────────────┘  │
│  └───────────────┘  └─────────────────────────────────────────┘  │
│         │                    │                                   │
│   微信 ilinkai.weixin.qq.com   LLM (OpenAI 兼容 endpoint)          │
└──────────────────────────────────────────────────────────────────┘
```

关键不变量：
- **Memory Core 是纯 Kotlin 库**，不依赖 Ktor/Android，任何宿主可嵌入
- **Channel Adapter 接口**使微信 iLink 可替换（Hook/未来新协议），上层零改动
- **Android 管理端与形态无关**：只说 HTTP API，连本机或远程皆可
- 人格模板在 Gateway，记忆在 Core，二者不混

## 2. 技术栈及理由

| 层 | 选型 | 理由 |
|---|---|---|
| 语言 | Kotlin 2.x + KMP | Q4/Q5：一套核心库同时跑 JVM 服务器与 Android；Compose 管理端同语言零桥接 |
| 后端框架 | Ktor (Server + Client) | 轻量、KMP 原生支持、可内嵌 Android |
| 管理端 UI | Jetpack Compose + Material 3 | 用户指定；桌面形态可用 Compose Multiplatform 复用 |
| 存储 | SQLite (SQLDelight) + FTS5 + sqlite-vec | Q6：双形态同一引擎；SQLDelight 类型安全 SQL、支持 Android/JVM |
| 序列化 | kotlinx.serialization | KMP 标准 |
| 协程 | kotlinx-coroutines | 长轮询/批处理管线天然适配 |
| 日志 | kermit / slf4j 桥接 | 双形态统一日志门面 |
| 测试 | kotlin.test + kotlinx-coroutines-test + SQLDelight 测试驱动 | 内存 SQLite 跑核心测试 |
| DI | 手写构造注入（模块化 constructor wiring） | 单人项目，避免框架重量 |
| 构建 | Gradle + version catalog | KMP 标配 |

模块划分（Gradle multiproject）：

```
goto/
├── core/                  # 纯 Kotlin，无平台依赖
│   ├── model/             # 数据结构（记忆、消息、实体）
│   ├── store/             # SQLite 访问（SQLDelight）
│   ├── processor/         # 记忆提取/整理管线
│   ├── retriever/         # 混合检索
│   ├── context/           # Context Builder
│   └── llm/               # OpenAI 兼容客户端抽象
├── channel-api/           # Channel Adapter SPI（接口 + 消息模型）
├── channel-ilink/         # 微信 iLink 实现（QR 登录/长轮询/发送/媒体）
├── gateway/               # Chat Gateway（会话分段/人格模板/LLM 编排/tools 装配）
├── server/                # Ktor HTTP 服务（JVM + Android 可运行）
├── android-app/           # Compose 管理端 + 内嵌 server + 前台服务
└── docs/
```

## 3. 数据库设计

单一 SQLite 文件 `goto.db`（Android 放 app 私有目录，服务器放 data 目录）。

### 3.1 原始记录层（只追加，永不修改）

```sql
-- 联系人
CREATE TABLE peers (
  id            TEXT PRIMARY KEY,        -- ilink user id
  display_name  TEXT,
  created_at    INTEGER NOT NULL,
  is_self       INTEGER NOT NULL DEFAULT 0
);

-- 逻辑会话（Q11 时间分段产物）
CREATE TABLE sessions (
  id          TEXT PRIMARY KEY,          -- ULID
  peer_id     TEXT NOT NULL REFERENCES peers(id),
  started_at  INTEGER NOT NULL,
  last_msg_at INTEGER NOT NULL,
  state       TEXT NOT NULL DEFAULT 'active',   -- active|warm|archived
  summary     TEXT                              -- compact/归档时生成
);

-- 原始消息
CREATE TABLE messages (
  id          TEXT PRIMARY KEY,          -- ULID
  session_id  TEXT NOT NULL REFERENCES sessions(id),
  peer_id     TEXT NOT NULL REFERENCES peers(id),
  direction   TEXT NOT NULL,             -- inbound|outbound
  msg_type    TEXT NOT NULL,             -- text|image|voice|file|system
  content     TEXT,                      -- 文本内容或转写
  media_ref   TEXT,                      -- 本地文件路径/CDN 引用
  ts          INTEGER NOT NULL,          -- 服务端时间
  raw_json    TEXT                       -- 原始报文（审计用）
);
CREATE INDEX idx_messages_session ON messages(session_id, ts);
```

### 3.2 记忆层

```sql
-- 记忆主表
CREATE TABLE memories (
  id          TEXT PRIMARY KEY,          -- ULID
  peer_id     TEXT NOT NULL REFERENCES peers(id),
  kind        TEXT NOT NULL,             -- episodic|semantic|procedural|user_model
  content     TEXT NOT NULL,             -- 自然语言记忆内容
  confidence  TEXT NOT NULL,             -- user_stated|inferred|synthesized
  status      TEXT NOT NULL DEFAULT 'active',  -- active|superseded|archived|deleted
  importance  REAL NOT NULL DEFAULT 0.5, -- 0~1
  created_at  INTEGER NOT NULL,
  updated_at  INTEGER NOT NULL,
  last_used_at INTEGER,
  use_count   INTEGER NOT NULL DEFAULT 0,
  superseded_by TEXT REFERENCES memories(id),
  source_session TEXT REFERENCES sessions(id)
);

-- 记忆标签（多对多，分类不必互斥）
CREATE TABLE memory_tags (
  memory_id TEXT NOT NULL REFERENCES memories(id),
  tag       TEXT NOT NULL,
  PRIMARY KEY (memory_id, tag)
);

-- 来源：一条记忆来自哪些消息（可追溯「你为什么认为…」）
CREATE TABLE memory_sources (
  memory_id  TEXT NOT NULL REFERENCES memories(id),
  message_id TEXT NOT NULL REFERENCES messages(id),
  PRIMARY KEY (memory_id, message_id)
);

-- 历史版本（不覆盖旧观点，追加版本链）
CREATE TABLE memory_versions (
  id          TEXT PRIMARY KEY,
  memory_id   TEXT NOT NULL REFERENCES memories(id),
  version_no  INTEGER NOT NULL,
  content     TEXT NOT NULL,
  confidence  TEXT NOT NULL,
  change_kind TEXT NOT NULL,             -- created|updated|merged|conflict_resolved|retracted
  change_note TEXT,                      -- LLM 或用户操作说明
  created_at  INTEGER NOT NULL,
  actor       TEXT NOT NULL              -- processor|chat_tool|user
);

-- 实体与关系（M2 关系网络）
CREATE TABLE entities (
  id         TEXT PRIMARY KEY,
  peer_id    TEXT NOT NULL,
  name       TEXT NOT NULL,
  type       TEXT NOT NULL,              -- person|project|concept|place|org
  aliases    TEXT,                       -- JSON array
  summary    TEXT,
  created_at INTEGER NOT NULL
);

CREATE TABLE memory_entities (
  memory_id TEXT NOT NULL REFERENCES memories(id),
  entity_id TEXT NOT NULL REFERENCES entities(id),
  role      TEXT,                        -- about|mentions|contradicts
  PRIMARY KEY (memory_id, entity_id)
);

CREATE TABLE entity_edges (
  from_entity TEXT NOT NULL REFERENCES entities(id),
  to_entity   TEXT NOT NULL REFERENCES entities(id),
  relation    TEXT NOT NULL,             -- 自由文本如 "works_at" "likes"
  evidence_memory TEXT REFERENCES memories(id),
  updated_at  INTEGER NOT NULL,
  PRIMARY KEY (from_entity, to_entity, relation)
);

-- 向量索引（sqlite-vec 虚拟表）
CREATE VIRTUAL TABLE memory_vec USING vec0(
  memory_id TEXT PRIMARY KEY,
  embedding FLOAT[768]
);

-- FTS5 全文索引
CREATE VIRTUAL TABLE memory_fts USING fts5(
  content, tags,
  content=''  -- external content 模式，手动同步
);
```

### 3.3 检索/审计辅助

```sql
-- 记忆调用日志（Inspector 显示「被调用历史」）
CREATE TABLE memory_usage_log (
  id         TEXT PRIMARY KEY,
  memory_id  TEXT NOT NULL REFERENCES memories(id),
  used_in    TEXT NOT NULL,              -- injection|tool_query|inspection
  session_id TEXT,
  score      REAL,
  ts         INTEGER NOT NULL
);
```

### 3.4 配置存储

`config.json`（不进 SQLite）：模型 endpoint/key/型号、阈值（Q11 三参数、compact 触发线）、渠道凭证（bot token 单独加密存储）、人格模板引用。

## 4. 核心数据结构（Kotlin）

```kotlin
// core/model
data class Memory(
  val id: MemoryId,
  val peerId: PeerId,
  val kind: MemoryKind,                 // EPISODIC/SEMANTIC/PROCEDURAL/USER_MODEL
  val content: String,
  val confidence: Confidence,           // USER_STATED / INFERRED / SYNTHESIZED
  val status: MemoryStatus,             // ACTIVE/SUPERSEDED/ARCHIVED/DELETED
  val importance: Float,
  val tags: Set<String>,
  val sources: List<MessageId>,
  val createdAt: Long, val updatedAt: Long,
  val lastUsedAt: Long?, val useCount: Int,
  val supersededBy: MemoryId?,
)

data class RetrievedMemory(
  val memory: Memory,
  val score: Float,
  val scoreBreakdown: ScoreBreakdown,   // semantic/fts/time/importance 分项
)

// channel-api
interface ChannelAdapter {
  suspend fun start(listener: InboundListener)
  suspend fun stop()
  suspend fun send(peerId: PeerId, msg: OutboundMessage)
  suspend fun login(flow: LoginUiFlow): ChannelAccount      // QR 流程抽象
  val capabilities: ChannelCapabilities                     // 支持消息类型等
}
```

## 5. 模块接口

```kotlin
// core —— Memory Core 门面
interface MemoryEngine {
  // 写入路径 1：批量异步管线（Q7）
  suspend fun ingestSessionClosed(sessionId: SessionId)
  // 写入路径 2：聊天模型主动调用（Q7 tools）
  suspend fun saveFromTool(peerId: PeerId, draft: MemoryDraft): MemoryId
  // 检索（Q8 自动注入）
  suspend fun retrieve(query: RetrievalQuery): List<RetrievedMemory>
  // 管理端
  suspend fun listMemories(filter: MemoryFilter): Paged<Memory>
  suspend fun editMemory(id: MemoryId, newContent: String, actor: String): MemoryId
  suspend fun deleteMemory(id: MemoryId, soft: Boolean)
  suspend fun explainMemory(id: MemoryId): MemoryProvenance   // 来源链+版本链
  suspend fun userProfile(peerId: PeerId): UserProfile
}

// gateway —— 编排
interface ChatOrchestrator {
  suspend fun onInbound(msg: InboundMessage)                  // 入队→分段→检索→LLM→回复
  suspend fun runTurn(sessionId: SessionId, userMsg: String): Reply
}

// processor —— 管线阶段接口（每阶段独立可测）
interface ExtractionStage {
  suspend fun process(batch: MessageBatch): List<MemoryDraft>
}
interface ConsolidationStage {
  suspend fun process(drafts: List<MemoryDraft>): ConsolidationReport  // 合并/冲突/更新
}

// llm —— 模型抽象
interface LlmClient {
  suspend fun chat(req: ChatRequest): ChatResponse           // 非流式（管线用）
  fun stream(req: ChatRequest): Flow<ChatDelta>              // 流式（回复用）
}
```

### Memory Tools（暴露给聊天模型，Q7/Q8 双通道）

| tool | 签名 | 说明 |
|---|---|---|
| `memory_save` | (content, kind, tags) | 模型主动保存；confidence 一律 `USER_STATED`（模型转述）→ 仍走 processor 校验 |
| `memory_search` | (query, kind?, limit?) | 语义+全文混合检索 |
| `memory_about_user` | (aspect?) | 查用户画像/观点历史 |
| `memory_provenance` | (memory_id) | 回答「你为什么认为…」 |

### REST API（server 模块，Android 管理端消费）

```
GET  /api/memories?query=&kind=&status=&page=     # 浏览/搜索
GET  /api/memories/{id}                            # 详情+来源
PATCH /api/memories/{id}                          # 编辑
DELETE /api/memories/{id}                         # 软删
GET  /api/memories/{id}/history                   # 版本链
GET  /api/memories/{id}/usage                     # 调用历史
GET  /api/user/profile                            # 画像
GET  /api/user/timeline?from=&to=                 # 时间线
GET  /api/entities?query=                         # 关系网络
GET  /api/sessions?peer=&state=                   # 会话列表
GET  /api/sessions/{id}/messages                  # 会话消息
GET  /api/status                                  # 服务状态(渠道连接/模型)
POST /api/chat/reply                              # 手动触发一轮（调试）
PUT  /api/config                                  # 设置
```

## 6. MVP 开发计划

**M0 — 微信链路验证（先于一切）**
1. channel-api SPI + channel-ilink 骨架（Kotlin）
2. QR 登录：get_bot_qrcode → 终端/Compose 显示 → get_qrcode_status 长轮询 → 拿 bot_token/baseurl 落盘
3. getupdates 长轮询收消息 → 原样 echo 回 sendmessage
4. 验收标准：手机微信发消息，bot 原样回复，含一张图片收发

**M1 — 记忆核心 MVP**
1. store 层：SQLDelight 表结构落地 + 迁移框架
2. gateway：会话分段（Q11 阈值）+ 消息落库
3. processor：批量提取（对话→MemoryDraft，区分 confidence）
4. retriever：FTS5+sqlite-vec 混合检索 + 时间衰减
5. context builder：分层注入（事实/观点/推断）+ compact
6. llm：OpenAI 兼容客户端 + tools 装配
7. 验收标准：微信聊天若干天，bot 回复能引用记忆；「你还记得我说过X吗」可正确回答

**M2 — 记忆进化**
版本链、观点变化追踪、冲突检测、实体关系网络、自动合并整理

**M3 — 管理端 + 双形态**
Compose Memory Inspector 全功能、Android 内嵌模式、自动遗忘归档、多模型切换 UI

## 7. 原则落地对照

| 原则 | 落地机制 |
|---|---|
| 记忆≠摘要 | episodic 保留情景细节，semantic 才是提炼；两类并存 |
| 推断≠事实 | confidence 字段三态；注入 prompt 时分层标注 |
| 不覆盖旧观点 | 只追加版本链 + superseded_by 指针 |
| 不强行推测 | processor 提示词明确「宁缺勿猜」；importance 与 confidence 解耦 |
| 不删原始经历 | messages 表只追加；记忆软删 |
| 允许矛盾 | 冲突记忆共存，检索时按时间+置信度排序呈现 |
| 记忆与人格分离 | Q9：人格在 Gateway 模板 |
| 可追溯可迁移 | memory_sources + memory_versions + Markdown 导出 |
