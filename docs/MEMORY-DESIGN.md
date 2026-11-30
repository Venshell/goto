# MEMORY-DESIGN — 记忆核心层详细设计

> 上游文档：[DESIGN.md](./DESIGN.md)（Q1–Q11 决策冻结）。本文细化 DESIGN.md §2 的 core 模块、§3 的数据库与 §5 的接口，覆盖记忆核心层（Memory Core）全部内部设计。
> 标注约定：【Qn】= DESIGN.md §0 决策 n；【§n】= DESIGN.md 章节 n；【S1–S7】= 本文 §2.1 对 DESIGN.md §3 的修正项。
> 状态：设计稿 v1（2026-11-29）。只写设计，不含实现代码。

---

## 1. core 模块包结构 【Q4/Q5】

core 是纯 Kotlin KMP 库（不依赖 Ktor/Android，DESIGN.md 不变量）。单 Gradle 模块，内部按 6 个包 + 1 个根门面组织，包名即未来可升格的子模块名。

### 1.1 结构

```
com.goto.memory
├── MemoryEngine.kt             根门面：组装六个子包，对 gateway/server 的唯一入口（DESIGN.md §5 接口）
│
├── model/                      纯数据层：零依赖（不依赖其余任何包）
│   ├── ids                     MemoryId / PeerId / SessionId / MessageId / EntityId（inline value class，ULID 生成）
│   ├── memory                  Memory / MemoryDraft / MemoryKind / Confidence / MemoryStatus / VersionRecord
│   ├── retrieval               RetrievalQuery / RetrievedMemory / ScoreBreakdown（DESIGN.md §4）
│   ├── provenance              MemoryProvenance / UserProfile / UsageRecord（Inspector 与 REST 的数据源）
│   └── pipeline                MessageBatch / ConsolidationReport / ExtractTrigger（管线协议对象）
│
├── llm/                        模型抽象：只依赖 stdlib + kotlinx.serialization 【Q3】
│   ├── LlmClient               chat() / stream()（DESIGN.md §5）
│   ├── EmbeddingClient         embed(texts) → 向量，OpenAI 兼容 /v1/embeddings（§7）
│   ├── ChatModels              ChatRequest / ChatResponse / ChatDelta / ToolCall / ToolDefinition（工具往返）
│   └── PromptTemplate          模板占位符渲染约定（供 processor 组装提示词）
│
├── store/                      持久化：依赖 model 【Q6】
│   ├── ports                   MemoryStore / MessageStore / SearchIndexStore / RuntimeMetaPort（对外接口）
│   ├── sqldelight              Database 构建驱动工厂、扩展加载、PRAGMA、迁移执行（internal）
│   └── mapping                 行 ↔ model 映射（internal）
│
├── retriever/                  混合检索：依赖 model + store + llm 【Q8】
│   ├── HybridRetriever         RetrievalQuery → List<RetrievedMemory>
│   ├── channels                候选召回通道：VectorChannel / FtsChannel / PoolChannel（可插拔，支撑 §7 降级）
│   └── scoring                 评分器、权重配置、时间衰减（§4）
│
├── processor/                  提取管线：依赖 model + store + llm 【Q7/Q11】
│   ├── ExtractionStage         MessageBatch → List<MemoryDraft>（DESIGN.md §5 阶段接口）
│   ├── ConsolidationStage      drafts → ConsolidationReport（合并/冲突/版本链，§3.4）
│   ├── Pipeline                触发器、幂等游标、重试与并发控制（§3.5）
│   └── prompts                 提取与仲裁提示词模板（§3.3 / §3.4）
│
└── context/                    注入格式：依赖 model + retriever 【Q8/Q9】
    ├── ContextBuilder          检索结果 → 分层注入文本块（§5）
    ├── TokenBudget             预算分配与裁剪策略
    └── TokenEstimator          估算器接口 + 启发式默认实现（接口定义在消费者侧）
```

### 1.2 依赖方向（禁止循环）

允许的依赖（`→` 表示依赖）：

```
model        → （无依赖，最底层）
llm          → （无依赖，与 model 互不引用的双底座）
store        → model
retriever    → model, store, llm
processor    → model, store, llm
context      → model, retriever
MemoryEngine → 上述全部（仅根门面允许全量依赖）
```

规则：
1. **model 与 llm 是两个零依赖底座**，互相不引用：llm 有自己的 ChatRequest/ChatResponse 类型，需要 Memory 内容时由调用方组装成字符串再传入。保证 llm 可被 gateway 单独复用（Q3：Memory Core 不感知具体模型，模型抽象也不感知 Memory）。
2. **context 不直接依赖 store/llm**：它只消费 retriever 的输出；token 计数接口定义在 context 包内（消费者定义接口），llm 不感知预算概念。
3. **SQLDelight 生成类型（AppDatabase、查询结果行）是 store 的 internal 细节**，不跨包泄漏；上层只见 ports 接口与 model 类型。
4. **gateway/server 只 import MemoryEngine 门面与 model 类型**，禁止直连子包（人格模板属于 gateway，core 不含人格，Q9）。
5. 循环依赖守护：MVP 阶段靠包约定 + code review；若规模膨胀，按包升格为 Gradle 子模块，依赖图即编译图，由构建器强制。保留升格路径，不做预先拆分。
6. 会话状态机（Q11 分段阈值）属于 **gateway**，core 只消费「会话关闭」事件（`ingestSessionClosed`，DESIGN.md §5），不感知分段参数；同理重试/限速只在 processor.Pipeline，retriever 不做后台任务。

---

## 2. 存储设计细化（SQLDelight + FTS5 + sqlite-vec）【Q6】

单一 SQLite 文件 `goto.db`；SQLDelight 2.x，`generateAsync`（协程 API）。`*.sq` 文件按域拆分：peers.sq / sessions.sq / messages.sq / memories.sq / memory_tags.sq / memory_sources.sq / memory_versions.sq / entities.sq / memory_usage_log.sq / indexes.sqm / virtual_tables.sq。

### 2.1 对 DESIGN.md §3 的修正与补充

| # | 项 | 修正内容 | 理由 |
|---|---|---|---|
| S1 | memory_fts 定义 | DESIGN.md 写 `content=''` 并注释为 external content——实际 `content=''` 是 **contentless** 模式（不能 rebuild、删除受限）。修正为真正的 **external content**：`content='memories', content_rowid='rowid'`，且 **只索引 content 一列** | external content 支持 `'rebuild'` 重建与 `snippet()`；tags 存于 memory_tags 多对多表，external content 模式取不到，denormalize 进主表违反单一事实源 → **tag 检索走 memory_tags 精确/前缀匹配，不进 FTS** |
| S2 | 分词器 | `tokenize='trigram'`（SQLite ≥ 3.34），替代默认 unicode61 | unicode61 对连续中文不切词（整句成单 token），中文检索不可用；trigram 支持中文子串匹配并加速 LIKE。代价：索引 ≈3× 文本体积，单人规模可接受 |
| S3 | sessions 新增列 | `extracted_upto_ts INTEGER`（已提取消息上界）、`extracted_at INTEGER`（提取完成时间） | 提取管线幂等游标（§3.5） |
| S4 | memories 新增列 | `embedded_at INTEGER NULL` | 向量同步状态；NULL = 未嵌入（§7） |
| S5 | 新表 schema_meta | `schema_meta(key TEXT PRIMARY KEY, value TEXT)` | 运行元数据：embedding_dim、fts_rebuild_at、vec_rebuild_at、token 校准系数、扩展可用标记 |
| S6 | 约束 | `memory_versions` 加 `UNIQUE(memory_id, version_no)` | 版本链完整性 |
| S7 | 约束 | memories/entities 加 CHECK：`importance BETWEEN 0 AND 1`、kind/confidence/status 枚举白名单 | 挡住 LLM 结构化输出越界脏值（JSON mode 仍非 100% 可靠） |

其余表结构沿用 DESIGN.md §3.1–3.3 原样。

### 2.2 索引清单

```sql
-- messages【§3.1】
CREATE INDEX idx_messages_session ON messages(session_id, ts);      -- 会话回放（DESIGN.md 已有）
CREATE INDEX idx_messages_peer_ts ON messages(peer_id, ts DESC);    -- 跨会话时间线（/api/user/timeline）

-- sessions【Q11】
CREATE INDEX idx_sessions_state_lmsg ON sessions(state, last_msg_at); -- 定时扫描到期会话（状态机兜底/触发器 T2）

-- memories【§3.2】
CREATE INDEX idx_memories_peer_status      ON memories(peer_id, status);       -- 检索前置过滤（最高频）
CREATE INDEX idx_memories_peer_kind_status ON memories(peer_id, kind, status); -- kind 过滤检索 / 画像查询
CREATE INDEX idx_memories_peer_updated     ON memories(peer_id, updated_at);   -- consolidation 时间窗扫描（§3.4）
CREATE INDEX idx_memories_superseded_by    ON memories(superseded_by)
       WHERE superseded_by IS NOT NULL;                               -- 版本链回溯
-- 注意：SQLite 每表仅允许一个 partial index，故只有 superseded_by 用 partial，
-- 其余用普通复合索引（前缀 peer_id 已覆盖 partial 效果的大半场景）。

-- 关联表
CREATE INDEX idx_memory_sources_message ON memory_sources(message_id); -- 反查「这条消息贡献了哪些记忆」（审计/级联）
CREATE INDEX idx_memory_tags_tag        ON memory_tags(tag);           -- tag 切面过滤
CREATE INDEX idx_memory_entities_entity ON memory_entities(entity_id); -- 实体反向检索【M2】
CREATE INDEX idx_entities_peer          ON entities(peer_id);          -- 实体列表
CREATE UNIQUE INDEX uq_memory_versions  ON memory_versions(memory_id, version_no); -- S6

-- 审计【§3.3】
CREATE INDEX idx_usage_memory_ts ON memory_usage_log(memory_id, ts DESC); -- memory_provenance / Inspector 调用历史
CREATE INDEX idx_usage_session   ON memory_usage_log(session_id);         -- 召回审计
```

### 2.3 FTS5 集成【Q6，S1/S2】

```sql
CREATE VIRTUAL TABLE memory_fts USING fts5(
  content,
  content='memories', content_rowid='rowid',
  tokenize='trigram'
);
```

- **同步策略：store 层显式同步，与记忆写入同事务，不用触发器。** 仅三个同步点：① 新建记忆（`INSERT` rowid+content）；② 硬删除（`INSERT INTO memory_fts(memory_fts, rowid, content) VALUES('delete', :rowid, :old_content)`，external content 模式删除必须带旧值）；③ 内容编辑（先 delete 旧值再 insert）。理由：调用点集中、行为可单测、避免触发器与生成代码混用的隐式耦合。
- **status 变化不同步 FTS**：软删/supersede 只改 memories.status，FTS 条目保留——检索 SQL 一律 `JOIN memories … WHERE status='active'` 过滤，无副作用。
- **一致性修复**：`INSERT INTO memory_fts(memory_fts) VALUES('rebuild')`；启动自检低频执行 + 管理端手动按钮；执行时间记入 schema_meta.fts_rebuild_at。
- **查询形态**：`SELECT m.*, bm25(memory_fts) AS rank FROM memory_fts f JOIN memories m ON m.rowid = f.rowid WHERE memory_fts MATCH :q AND m.status='active' AND m.peer_id=:peer ORDER BY rank LIMIT :n`；`snippet(memory_fts, 0, …)` 供 Inspector 与 provenance 展示。
- **短查询回退**：trigram 模式下 <3 字符的查询不命中 → 自动回退 `LIKE '%…%'`（trigram 索引恰好加速 LIKE 子串扫描）。

### 2.4 sqlite-vec 集成【Q6，Q1】

```sql
CREATE VIRTUAL TABLE memory_vec USING vec0(
  memory_id TEXT PRIMARY KEY,     -- 需 sqlite-vec ≥ 0.1.6（TEXT 主键）
  peer_id   TEXT PARTITION KEY,   -- KNN 分区隔离：多 peer 同库互不串扰（Q1 保留 user_id 语义）
  embedding FLOAT[768]
);
```

- **版本回退**：运行环境 sqlite-vec < 0.1.6 时不支持 TEXT 主键/分区键 → 退化定义为 `INTEGER PRIMARY KEY rowid` + 辅助映射行，检索后按 peer 过滤（over-fetch ×3 再裁剪）。两种形态都封装在 SearchIndexStore 内，ports 接口不变。
- **KNN 查询形态**：`SELECT memory_id, distance FROM memory_vec WHERE peer_id = :peer AND embedding MATCH :query_vec AND k = :k`（候选 k=64，§4）。
- **扩展加载 port**：store 定义 `SqliteExtensionLoader` 接口；JVM 实现走 sqlite-jdbc `enableLoadExtension + load_extension(path)`；Android 实现**自编译单 .so**（NDK 编译 sqlite3 静态合入 FTS5 + trigram + sqlite-vec），经自定义 SqliteDriver 注册。
- **关键决策：Android 不依赖系统 SQLite。** 系统 SQLite 版本碎片化且通常未启用 FTS5/trigram，无法满足 Q6「SQLite 全家桶」——双形态各自携带受控 SQLite 构建产物，行为完全一致（Q4：同一套代码）。JVM 侧用 sqlite-jdbc 内置构建 + 扩展加载。
- **加载时机与失败语义**：驱动工厂创建连接后、任何建表/迁移之前加载；失败不抛异常阻断启动，记 `schema_meta.vec_available=false` 走 FTS-only 降级（§7）。**记忆写入永不因向量失败而失败**（Q7 双路径的可用性底线）。
- **维度变更流程**：config.embedding_dim ≠ schema_meta.embedding_dim → 拒绝向量读写并告警；修复走「重建流程」：drop + create memory_vec（新维度）→ 全量 active 记忆重嵌入（后台 job，幂等靠 embedded_at）→ 更新 schema_meta。单人规模全量重建为分钟级，可接受。

### 2.5 迁移策略【Q6】

- 机制：SQLDelight `PRAGMA user_version` + `*.sqm` 迁移文件 + `verifyMigrations=true`（编译期校验迁移与最终 schema 一致，杜绝手写迁移漂移）。
- **版本 1 = DESIGN.md §3 全量 + 本文 S1–S7 修正形态**（项目未发布、无存量数据，直接以修正形态起步）。所谓「预留机制」指迁移管线本身 + schema_meta 元数据表，而非预建空版本。
- 铁律：
  1. 已发布迁移文件不可修改，只追加 `N.sqm`；
  2. 虚拟表（FTS/vec）无法 ALTER → 迁移内 drop+create，随后通过 schema_meta 标记排入 rebuild/re-embed 后台任务（迁移内不跑耗时任务）；
  3. 破坏性变更走「新增列 + 数据搬迁」两步迁移，不就地改语义；
  4. 迁移前后关键表行数写入 schema_meta（单人库成本可忽略），供 Inspector 健康页展示。
- 启动顺序固定：打开连接 → 加载扩展 → PRAGMA → `Schema.migrate` → FTS rebuild 检查 → vec 一致性检查。
- 测试：内存驱动上跑 1→latest 全路径迁移 + verifyMigrations；CI 无扩展环境强制跑 FTS-only 模式（§7 L1/L2），验证降级路径非纸面设计。

### 2.6 运行时 PRAGMA 与事务边界【Q6】

- PRAGMA：`journal_mode=WAL`（双形态均支持）、`synchronous=NORMAL`、`foreign_keys=ON`（每次连接，SQLite 不持久化此项）、适度 `cache_size`。
- 事务边界（SQLDelight `transaction {}`）：
  - **记忆写入 = 单事务**：memories + memory_tags + memory_sources + memory_versions + FTS 同步，保证「内容—来源—版本—全文」四者原子一致；
  - 消息落库：单条小事务（高频写入）；
  - 向量写入**不在**记忆事务内（异步补嵌，§7）；
  - sessions 状态迁移与提取游标更新：单事务（§3.5）。

---

## 3. 记忆提取管线详细设计 【Q7/Q11】

### 3.1 总览（写入路径 1）

```
SessionClosed(sessionId) / 定时兜底 / 手动          ← 三类触发器（§3.5）
        │
        ▼
Pipeline：幂等游标检查 → 组装 MessageBatch（超长则分块，块间重叠 1–2 条消息）
        │
        ▼
ExtractionStage：LLM×N（每块一次调用）→ List<MemoryDraft>
        │           └ 确定性校验：JSON schema 校验 / 空内容剔除 / 完全重复去重 / CHECK 白名单
        ▼
ConsolidationStage：候选召回 → 阈值分流 → LLM 仲裁 → 版本链写库（§3.4）
        │
        ▼
MemoryStore 单事务落库 → embedding 异步队列（§7）
```

每阶段独立可测（DESIGN.md §5 阶段接口即测试边界）；LLM 调用只集中在提取与仲裁两处；JSON 解析失败重试 1 次，仍失败则本块跳过并告警——**不静默丢弃整个批次**。

### 3.2 数据结构

- **MessageBatch**：sessionId / peerId、消息窗口（fromTs–uptoTs，uptoTs 即提取游标）、消息列表（方向/类型/转写文本/时间戳）、前置上下文（上一会话 summary 一段 + peer 显示名）、已有相关记忆快照（可选，供提示词防重复）。
- **MemoryDraft**：content（一句话第三人称陈述）、kind、confidence、importance、tags[]、sourceMessageIds[]、draftReason（提取理由，≤20 字，审计用）；M2 追加 entities[]。
- **MemoryDraft ≠ 最终记忆**：必须经 ConsolidationStage 才落库。写入路径 2（聊天模型 memory_save）同样以 MemoryDraft 进入 ConsolidationStage——两条路径汇聚于同一校验/整理管线（Q7 双写入路径的一致性要求，DESIGN.md §5 工具表注明）。

### 3.3 ExtractionStage 提示词骨架（中文）【Q7，§7 原则】

```
# 角色
你是个人记忆系统的记忆提取器。你只做一件事：判断下面的对话记录里有哪些值得长期记住
的内容，并以 JSON 输出。你不聊天、不复述对话、不评价。

# 输入
- 说话人：{{peer_name}}（用户）；「我」= {{bot_name}}（助手）
- 上一段对话摘要（仅供理解上下文，禁止从中提取）：{{prev_summary}}
- 对话记录：{{transcript}}

# 提取原则
1. 宁缺勿猜：没有把握的内容一律不输出。
2. 只提取关于用户本人及其生活世界的稳定信息；寒暄、临时性事务、助手的发言默认不提取
   （除非体现用户明确偏好）。
3. 每条记忆必须附至少 1 条来源消息编号（transcript 中的 [n]）。
4. 记忆 ≠ 摘要：先保留情景细节（episodic），再考虑提炼（semantic），两者可并存。

# kind 判定
- episodic：发生过的事/经历（时间、地点、事件经过）
- semantic：从经历中提炼的事实与观点（喜好、结论、关系）
- procedural：用户做事的方式与习惯流程
- user_model：关于用户性格/心智模式的画像层结论（需谨慎，多源佐证才可输出）

# confidence 三态判定（逐条对照，不可跨级）
| confidence       | 判据                                                             | 典型例                                        | 反例（禁止归为此类）                          |
|------------------|------------------------------------------------------------------|-----------------------------------------------|-----------------------------------------------|
| user_stated      | 用户第一人称明确表达的事实/偏好/观点，无需推理；主语是用户，语义   | 「我对花生过敏」「我不喝咖啡」「我最近在学吉他」| 从「帮我点杯美式」推断「他喜欢咖啡」→ 应为 inferred |
| （用户明确表达） | 是声明而非猜测                                                    |                                               |                                               |
| inferred         | 用户未明说，由行为/选择/语气可合理推出；须达「正常人不会反对」强度，| 连续三天追问某股票行情 → 「在关注该股票」      | 一次提及即断言长期兴趣；凭一次负面语气断言偏好 |
| （合理推断）     | 且能指出依据消息                                                  |                                               |                                               |
| synthesized      | 跨 ≥2 条来源消息（可跨时间段）归纳出的模式/习惯/长期倾向，必须引用 | 多次深夜讨论工作 → 「习惯深夜工作」            | 两条消息就断言性格特质                        |
| （综合归纳）     | ≥2 个来源                                                         |                                               |                                               |

优先级：能归 user_stated 的不得降级为 inferred / synthesized；三者都不满足 → 丢弃该条。
语气词、玩笑、假设句（「如果我去…」）不得作为 user_stated。

# importance 评分（0~1，与 confidence 无关）
- 0.9~1.0：身份/健康/安全等关键事实（过敏、重大决定）
- 0.7~0.9：稳定偏好、长期项目、重要人际关系
- 0.4~0.7：一般事实、阶段性状态（在学吉他、在备考）
- 0.1~0.4：弱信号、一次性事件
- 用户使用强调词（「非常重要」「一定记住」）上调 0.1~0.2；明确要求记住 → 0.95

# tags
1~5 个可复用短标签（名词/名词短语），如：健康、饮食、工作、项目X；避免每条自造新词。

# 输出
仅输出 JSON 数组，元素 schema：
[{"content":"…（第三人称单句，≤60字）","kind":"…","confidence":"…","importance":0.0,
  "tags":["…"],"sources":[n,…],"reason":"为何提取（≤20字）"}]
没有值得提取的内容 → 输出 []。不要输出 JSON 以外的任何文字。
```

模板变量由 processor.PromptTemplate 填充；强制 JSON mode；超长 transcript 按 ~2k token 窗口分块，块间重叠 1–2 条消息防边界截断。

### 3.4 ConsolidationStage：合并与冲突检测 【Q7，§7 不覆盖旧观点/允许矛盾】

**候选召回（对每条 draft）**：
- 向量通道（有 embedding 时）：memory_vec KNN k=20（peer 分区过滤）；
- FTS 通道：draft.content 关键词 MATCH top 20；
- tag 通道：draft.tags 与 memory_tags 精确重叠的 active 记忆。
三通道并集去重，候选附 similarity（向量 cosine 相似度 / FTS 归一化分 / tag 重叠率）。

**阈值分流（可配置；默认值）**：

| 区间 | 处理 | 说明 |
|---|---|---|
| sim ≥ T_dup（0.92） | **重复**：丢弃 draft | 若 draft confidence 更高（如 inferred→user_stated）则升级既有记忆 confidence 并追加 version（change_kind=updated）；draft 的来源消息并入 memory_sources |
| T_upd（0.75）≤ sim < T_dup | 送 **LLM 仲裁**（含时间窗规则） | 同一认知的演化带，需语义判断 |
| sim < T_upd | **直接新建** | 独立记忆 |

**时间窗规则**：
- 候选 `updated_at` 距今 ≤ window_days（默认 180）→ 视为同一认知的演化，允许 merge/supersede；
- 窗口外 → **不改旧记忆**（旧观点保持 active，交由 M2/M3 的维护与自动遗忘处理），新建记忆并在 change_note / entity 关系层标注「可能演化自旧观点」。

**LLM 仲裁提示词骨架（中文）**：

```
# 角色
你是记忆整理仲裁器。输入：一条新记忆草稿 + 若干相似旧记忆（含相似度、更新时间）。
判定如何处理草稿，输出 JSON。

# 判定规则（按序检查，命中即止）
1. merge_into：新旧是同一事实的不同表述或局部补充 → 合并。
   仅 semantic / user_model 可合并；episodic 永不合并（情景记忆保持原子）。
   合并文本必须保留双方全部具体细节，不得引入任何新信息。
2. supersede：用户明确否定或更新了旧观点（如「我现在不了」「改主意了」）
   → 旧记忆 status→superseded、superseded_by→新记忆；
   旧内容原样保留在版本链中，只追加、不覆盖。
3. mark_conflict：内容矛盾但用户未明确否定 → 两条共存、均保持 active；
   在新记忆 change_note 与实体关系上标注 contradicts。
4. create_new：以上皆否 → 独立新记忆。

# 输出
{"action":"merge_into|supersede|mark_conflict|create_new",
 "target_memory_id":"…（merge/supersede/conflict 时）",
 "merged_content":"…（merge 时）",
 "change_note":"…（≤40字，说明判定依据）"}
禁止：无依据的推测性改写；合并后丢失任一方细节；把「时间更近」当作 supersede 的理由。
```

**落库与报告**：仲裁结果 + 阈值分流结果合并为一次单事务写入（memories 行、memory_versions 追加，change_kind ∈ created|merged|conflict_resolved|updated，actor=processor；memory_sources/sources 合并；tags）。产出 **ConsolidationReport**：每条 draft 的 action、目标 id、依据 → 供 Inspector 展示、REST 审计与 §4 冲突共现标注。冲突对通过 memory_entities(role=contradicts) 或 change_note 建立双向关联（M2 正式化为 entity_edges）。

### 3.5 批处理触发器 【Q7/Q11】

**「会话关闭」的形式化定义（Q11 细化）**：会话状态机 **active→warm 的迁移点**，即最后一条消息静默超过 warm_gap（默认 5min）。
理由：Q11 的 archived（>1h）是「冷启动归档」，若等到归档才提取，记忆延迟最长 1 小时，不可接受；离开 active 时该会话消息集已可快照处理。保温回归（5min–1h 内回归同会话）产生的新消息由**下一个增量批次**处理，幂等游标保证不重复，consolidation 保证语义合并。

| 触发器 | 机制 | 说明 |
|---|---|---|
| T1 会话关闭（主路径） | gateway 的 SessionStateMachine 在 active→warm 迁移时发出 SessionClosed 事件 → `Pipeline.ingestSessionClosed(sessionId)` | Q11「批量提取以会话关闭为触发点」；事件驱动、低延迟 |
| T2 定时兜底 | 每 60s 扫描 `sessions WHERE state='active' AND last_msg_at < now − warm_gap` 强制触发；另设每日低峰 MaintenanceJob：全库整理（M2 自动合并）、unembedded 回填（§7）、归档迁移 | 补偿事件丢失/进程重启；幂等游标使重复触发无害 |
| T3 手动 | REST `POST /api/sessions/{id}/extract`（可选 force 重提）+ 管理端按钮 | 调试与补跑 |

- **幂等**：`sessions.extracted_upto_ts`（已处理消息上界）/ `extracted_at`（完成时间）。Pipeline 入口检查：无新消息即 no-op。失败不推进游标，由 T2 自动重试；连续 3 次失败标记 needs_attention（schema_meta + 管理端展示），不再无限重试。
- **并发**：同 peer 串行（保证 consolidation 读到一致的候选集），跨 peer 并行度默认 2（可配）。
- **提取中回归**：批次处理期间会话重新活跃 → 当前批次照常完成（处理的是快照），新消息归下一批；无需中断回滚。

---

## 4. 混合检索评分公式 【Q8】

**查询构造**：query embedding 取「当前用户消息」（可配 `include_recent_turns=1` 拼接上一轮用户消息）；FTS 通道直接用消息关键词。

**候选池（三通道并集，前置过滤 peer_id / status='active' / 可选 kind）**：
- 向量 KNN k=64；
- FTS top 64；
- 保底召回：importance ≥ 0.8 按 s_time 排序 top 10（防向量/全文双失效时核心记忆丢失）。

**评分公式（线性加权，权重 config 可配）**：

```
score = w_sem·s_sem + w_fts·s_fts + w_time·s_time + w_imp·s_imp
默认权重：w_sem=0.45   w_fts=0.25   w_time=0.15   w_imp=0.15

s_sem  = clamp(1 − distance_cosine, 0, 1)     # sqlite-vec cosine distance ∈ [0,2]
s_fts  = |bm25| / (|bm25| + 1)                 # FTS5 bm25 越负匹配越好，取绝对值单调映射到 (0,1]
s_time = 0.5 ^ (Δdays / half_life_days)        # Δdays = now − updated_at；half_life 默认 30 天，可配
s_imp  = importance                            # 落库时已归一 0~1
```

设计说明：
- **选线性加权而非 RRF**：Inspector 需要逐项 scoreBreakdown（DESIGN.md §4 RetrievedMemory.scoreBreakdown），线性加权可解释、可调参；RRF 只消费排名，丢量纲且无法回答「为什么这条排前」。
- s_fts 映射：FTS5 的 bm25 数值无上界且小语料下波动大，`x/(x+1)` 将其稳定压缩到 (0,1]，无命中记 0。
- 时间衰减基准取 **updated_at**（内容新鲜度）而非 created_at：观点更新后新鲜度应重置；记忆的「创建时长」效应由 importance 演化承担（M3 自动遗忘）。
- **冲突共现**：mark_conflict 的记忆对在结果中成对返回（相邻、按 updated_at 排序），不在评分层隐藏任何一方——呈现矛盾交给 Context Builder 带时间标注（§7 允许矛盾）。
- per-kind bonus：默认全 0，可按查询意图小幅加成（config.per_kind_bonus）；原则是「过滤优先、加分克制」。

**后处理**：同 id 去重取高分 → top-n（注入通道默认 8；tool 通道按 limit 参数）→ 写 memory_usage_log（used_in=injection|tool_query，score 与 breakdown）→ 更新 last_used_at/use_count（延迟写，不阻塞返回）。

权重、half_life、T_dup/T_upd、window_days、K 等全部进 config.json（§3.4 配置存储约定，不入 SQLite），经 `PUT /api/config` 修改，热生效。

---

## 5. Context Builder 分层注入 【Q8，Q9，§7】

职责单一：把 RetrievedMemory 列表渲染为注入 system prompt 的文本块。**不含人格与语气**（Q9，人格在 gateway 模板层）；**不含 compact 摘要**（Q11：compact 独立于记忆注入）。

### 5.1 输出模板（中文）

```
【长期记忆（自动检索）】以下内容来自记忆库，按可靠程度分三层。引用记忆时如实说明
这是记忆；不得把推断当作用户原话，不得把矛盾中的单方当成定论。
— 确定事实（用户明确表达过）—
- (2026-05-12) 用户对花生严重过敏
- (2026-03-02) 用户正在准备 6 月的马拉松
— 历史观点（用户观点及其演变，演变过程保留）—
- (2025-03 → 2026-01) 曾认为 Kotlin 学习成本高；2026-01 起更新为「适合长期项目」
- (2026-06) 用户认为远程办公更高效
— 模型推断（系统推断，非用户原话，仅供参考）—
- (推断于 2026-06，依据 2 条来源) 用户偏好深夜工作
【/长期记忆】
```

### 5.2 格式规则

- 三层与 confidence 映射【§7 推断≠事实】：**确定事实** ← user_stated 的事实类；**历史观点** ← user_stated 的观点类（含版本链：旧→新用「时间→时间」箭头标注，数据来自 memory_versions）；**模型推断** ← inferred + synthesized（必须带依据条数）。
- 冲突记忆对：在所属层内相邻呈现，各自带时间戳，不做仲裁——把矛盾如实交给模型权衡。
- 每条 ≤ 120 token，超长由 ContextBuilder 压成要点（只删不增）。
- 与当前会话去重：内容已出现在最近会话消息中的记忆跳过（gateway 传入当前会话文本做包含度检查），避免重复注入浪费预算。
- 空层不渲染标题；全部为空则整块不注入。

### 5.3 Token 预算分配（可配）

| 项 | 默认值 | 说明 |
|---|---|---|
| 总预算 | 1200 token，且 ≤ 上下文窗口 20% | 取两者较小值 |
| 确定事实层 | 45% | 最可信，优先填满 |
| 历史观点层 | 35% | 含演变标注，单条更长 |
| 模型推断层 | 20% | **刻意最小化**：防止模型把推断当事实发言（§7） |
| 层间余量 | 10% | 标题与说明行 |

超预算裁剪顺序：模型推断（低 score 先）→ 历史观点（低 score 先）→ 确定事实（低 score 先）；层内按 §4 score 降序保留。
TokenEstimator：启发式（CJK 字符 ≈1 token，其他 ≈4 chars/token）+ LLM usage 回填校准系数（缓存在 schema_meta，逐步逼近真实分词）。

注入位置：system prompt **末尾独立区块**（人格模板之后）；由 gateway 在 onInbound 阶段调用 `MemoryEngine.retrieve` 后交给 ContextBuilder（Q8 通道 1：自动注入）。Q8 通道 2（Tools 深挖）返回 JSON 列表（§6），复用同一 scoreBreakdown，两个通道共享检索评分（§4）。

---

## 6. Memory Tools 完整 JSON Schema 【Q7/Q8，Q3】

OpenAI 兼容 tools 数组格式（Q3 底座）。schema 常量定义在 core/llm（ToolDefinition），由 gateway 装配进 ChatRequest——core 提供定义，不组装人格相关 prompt（Q9）。description 即行为约束，中文书写。

### 6.1 memory_save

```json
{
  "type": "function",
  "function": {
    "name": "memory_save",
    "description": "保存一条关于用户的长期记忆。仅当用户用第一人称明确表达了稳定的事实、偏好或观点时调用；需要推理才能得出的结论、一次性事务性内容、不确定的内容一律禁止调用。不得把你的推测写进 content。保存后会经过系统校验与查重，可能被合并或丢弃。",
    "parameters": {
      "type": "object",
      "additionalProperties": false,
      "required": ["content", "kind", "tags"],
      "properties": {
        "content": {
          "type": "string",
          "minLength": 2,
          "maxLength": 120,
          "description": "记忆内容：以用户为主体的第三人称单句陈述，如「用户对花生过敏」。必须忠实于用户原话，不得添加推断。"
        },
        "kind": {
          "type": "string",
          "enum": ["episodic", "semantic", "procedural", "user_model"],
          "description": "episodic=经历的事件；semantic=提炼的事实/观点；procedural=做事方式与习惯；user_model=性格画像（慎用）。"
        },
        "tags": {
          "type": "array",
          "items": { "type": "string" },
          "minItems": 1,
          "maxItems": 5,
          "description": "1~5 个可复用短标签，如 [\"健康\", \"饮食\"]。"
        }
      }
    }
  }
}
```

confidence 不作为参数：模型转述一律按 `user_stated` 落库，但**仍走 processor 校验管线**（DESIGN.md §5 工具表约定；即工具写入 = MemoryDraft 进入同一 ConsolidationStage）。

### 6.2 memory_search

```json
{
  "type": "function",
  "function": {
    "name": "memory_search",
    "description": "在长期记忆库中做语义+全文混合检索。用于回答「用户之前说过/经历过什么」类问题，或核对某个想法是否已有相关记忆。返回按相关度排序的记忆列表，含内容、类型、可靠程度与时间。普通闲聊不要调用。",
    "parameters": {
      "type": "object",
      "additionalProperties": false,
      "required": ["query"],
      "properties": {
        "query": {
          "type": "string",
          "minLength": 1,
          "maxLength": 200,
          "description": "检索问题或关键词，自然语言即可。"
        },
        "kind": {
          "type": "string",
          "enum": ["episodic", "semantic", "procedural", "user_model"],
          "description": "可选，限定记忆类型。"
        },
        "limit": {
          "type": "integer",
          "minimum": 1,
          "maximum": 20,
          "default": 5,
          "description": "返回条数上限。"
        }
      }
    }
  }
}
```

### 6.3 memory_about_user

```json
{
  "type": "function",
  "function": {
    "name": "memory_about_user",
    "description": "查询用户画像摘要：身份背景、长期偏好、日常习惯、观点历史、重要人际关系。在需要个性化回复、开场破冰、回顾用户近况时使用。无参数调用返回整体画像；给定 aspect 则返回该侧面的细节、相关记忆与来源。",
    "parameters": {
      "type": "object",
      "additionalProperties": false,
      "properties": {
        "aspect": {
          "type": "string",
          "maxLength": 50,
          "description": "可选侧面，如：身份背景 / 兴趣偏好 / 日常习惯 / 观点历史 / 人际关系 / 健康。留空返回整体画像。"
        }
      }
    }
  }
}
```

### 6.4 memory_provenance

```json
{
  "type": "function",
  "function": {
    "name": "memory_provenance",
    "description": "追溯一条记忆的来源：它来自哪些原始消息、经历过哪些版本变化、是事实还是推断。当用户质疑「你为什么认为/记得…」，或你在引用某条记忆前需要核实依据时调用。",
    "parameters": {
      "type": "object",
      "additionalProperties": false,
      "required": ["memory_id"],
      "properties": {
        "memory_id": {
          "type": "string",
          "minLength": 1,
          "description": "memory_search / memory_about_user 结果中返回的记忆 ID。"
        }
      }
    }
  }
}
```

### 6.5 返回值约定

统一信封 `{ok: bool, data: …}`：
- memory_search / memory_about_user：条目含 `id / content / confidence / kind / updated_at / score / provenance_hint`（来源消息数）；
- memory_save：`memory_id` + `action`（created/merged/superseded），让模型知道自己保存的结果被如何整理；
- memory_provenance：`sources[]`（消息 id、时间、摘录，来自 memory_sources JOIN messages）+ `versions[]` 版本链 + `conflict_with[]`（§7 允许矛盾的可见性承诺）。

---

## 7. Embedding 策略与降级 【Q3/Q6】

### 7.1 向量来源

- **EmbeddingClient**（core/llm）：OpenAI 兼容 `POST /v1/embeddings`；endpoint / model / api_key / batch_size / 并发数 / 超时全部 config.json 可配——Q3「OpenAI 兼容底座 + 薄适配层」延伸到 embedding，Memory Core 不感知具体供应商。
- **维度 768 为 schema 默认**（memory_vec FLOAT[768]）；`config.embedding_dim` 必须与 endpoint 实际输出一致。启动校验：首连用固定 dummy 文本调用一次，维度不符 → 降级启动（FTS-only）+ 管理端告警，给出两条修复路径（改 dim 触发 §2.4 重建流程 / 换模型）。
- **嵌入对象**：memory.content 原文。不拼 tags（避免标签噪声稀释语义；tags 走 FTS/tag 通道）。查询嵌入 = 当前用户消息（§4）。
- **异步写入**：记忆落库后进 embedding 队列，`embedded_at` 落成功时间；单条失败重试 ×3（指数退避）后交 MaintenanceJob 回填。**嵌入失败永不阻断记忆写入与检索**（该记忆仅缺语义分量）。

### 7.2 降级梯度

| 梯级 | 条件 | 行为 |
|---|---|---|
| L0 完整 | vec 扩展可用 + endpoint 可用 | §4 全公式 |
| L1 无向量 | endpoint 不可配 / 调用持续失败 / 维度不符 | `w_sem=0`（剩余权重自动归一化）；保存照常（embedded_at=NULL）；consolidation 候选召回退化为 FTS 通道 + tag 通道，且阈值整体上调一档（如 T_dup'=0.95）——无向量佐证时**宁可少合并**，与宁缺勿猜一致【§7】 |
| L2 无 vec 扩展 | sqlite-vec 加载失败（FTS5 随 SQLite 内建，始终可用） | 同 L1；向量数据不丢，扩展恢复后自动回填 |

恢复路径：endpoint 配好后 MaintenanceJob 批量回填 `embedded_at IS NULL` 的记忆（限速、幂等），回填完成前检索自动处于 L1。
**FTS5 是底线能力**：随 SQLite 内建、无外部依赖，保证任何环境记忆系统可用——与 Q6「SQLite 全家桶单文件」的自包含目标一致。降级只影响 semantic 分量与合并召回精度，**不降记忆写入**。

---

## 8. 与 DESIGN.md 的差异/补充清单

| 项 | 变更 | 依据 |
|---|---|---|
| memory_fts | contentless → external content + trigram + 仅索引 content 列（DESIGN.md §3.2 的 `content=''` 注释有误） | S1/S2 |
| sessions +2 列 | extracted_upto_ts / extracted_at | §3.5 幂等游标 |
| memories +1 列 | embedded_at | §7 向量同步状态 |
| 新表 schema_meta | 运行元数据（非业务数据，业务配置仍在 config.json） | §2.4/2.5/§5.3/§7 |
| 索引与约束 | 11 索引 + 1 唯一约束 + CHECK | §2.2，S6/S7 |
| REST 追加 | `POST /api/sessions/{id}/extract`；检索权重/阈值并入既有 `PUT /api/config` | §3.5/§4 |
| 术语定义 | 「会话关闭」= active→warm 迁移（Q11 细化），非 archived | §3.5 |
| Android SQLite | 不用系统 SQLite，双形态自带受控构建（FTS5+trigram+sqlite-vec） | §2.4，Q4/Q6 |

## 9. MVP 对齐 【Q10】

M1 交付顺序沿用 DESIGN.md §6，本文各节即验收单元：
1. store（§2：表 + 索引 + 迁移 + PRAGMA + FTS/vec 落地）→
2. gateway 分段与消息落库（Q11，gateway 侧）→
3. processor 提取（§3.1–3.3；**M1 的 ConsolidationStage 简化版**：仅阈值分流——去重与新建，不含 LLM 仲裁）→
4. retriever（§4）→ 5. context（§5）→ 6. llm + tools 装配（§6）。
M2 补全 ConsolidationStage 仲裁、实体网络、自动整理；M3 补自动遗忘、预算与权重 UI。每个交付物可独立验收（阶段接口即测试边界）。
