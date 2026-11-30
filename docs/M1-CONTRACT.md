# M1 实现分工契约（core 模块）

三个并行实现者共同契约。基础文件已存在且编译通过，**禁止修改**：
- `core/src/commonMain/kotlin/com/goto/memory/model/*.kt`（Ids/Memory/Retrieval/Pipeline）
- `core/src/commonMain/kotlin/com/goto/memory/llm/LlmClient.kt`
- `core/src/jvmMain/kotlin/com/goto/memory/llm/OpenAiCompatClient.kt`
- `core/build.gradle.kts`（已配置 SQLDelight 2.0.2 + sqlite-jdbc + ktor；AppDatabase 包名 `com.goto.memory.db`，verifyMigrations=true）

设计依据（必读，按自己负责的部分精读）：
- `docs/MEMORY-DESIGN.md`：§2 存储、§3 管线、§4 检索、§5 注入、§6 tools、§7 embedding 降级
- `docs/DESIGN.md` §3（表结构基线）、§5（接口）、§7（原则映射）

## 目录归属

### 实现者 S：store 层（SQLDelight + FTS5 + sqlite-vec）
```
core/src/commonMain/sqldelight/com/goto/memory/db/   # *.sq 文件
  peers.sq sessions.sq messages.sq memories.sq memory_tags.sq
  memory_sources.sq memory_versions.sq entities.sq memory_entities.sq
  entity_edges.sq memory_usage_log.sq schema_meta.sq indexes.sqm virtual_tables.sq
core/src/commonMain/kotlin/com/goto/memory/store/
  ports/MemoryStore.kt       # 记忆 CRUD+查询（单事务落库：memories+tags+sources+versions+FTS 同步）
  ports/MessageStore.kt      # 消息/会话写入（gateway 落库用）
  ports/SearchIndexStore.kt  # FTS 查询（bm25/snippet/短查询 LIKE 回退）+ 向量 KNN（vec 可用时）
  ports/RuntimeMetaPort.kt   # schema_meta 读写（embedding_dim/fts_rebuild_at/vec_available…）
core/src/jvmMain/kotlin/com/goto/memory/store/
  DriverFactory.kt           # JVM sqlite-jdbc 驱动：enableLoadExtension→加载 sqlite-vec
                             #   →PRAGMA(WAL/synchronous/foreign_keys)→Schema.migrate
                             #   vec 加载失败不抛异常，记 schema_meta.vec_available=false
  JdbcSearchIndexStore.kt 等 # ports 的 JVM 实现（SQLDelight 生成代码 + 手写 SQL 混合）
```
关键点（MEMORY-DESIGN §2 全部条目）：
- memory_fts：external content（content='memories', content_rowid='rowid'）+ tokenize='trigram'，只索引 content 列
- memory_vec：vec0(memory_id TEXT PRIMARY KEY, peer_id TEXT PARTITION KEY, embedding FLOAT[768])
  加载失败时降级（不建 vec 表，SearchIndexStore 报告 unavailable）
- 同步策略：store 层显式同步（插入/删除/编辑三个点），不用触发器
- <3 字符查询回退 LIKE；bm25 取绝对值映射 |x|/(|x|+1)
- 事务：记忆写入单事务四表原子；向量写入不在事务内

### 实现者 P：processor 管线（提取+整理+触发器）
```
core/src/commonMain/kotlin/com/goto/memory/processor/
  ExtractionStage.kt         # MessageBatch → List<MemoryDraft>（LLM 调用+JSON 校验+去重+CHECK）
  ConsolidationStage.kt      # M1 简化版：仅阈值分流（T_dup=0.92 重复丢弃/confidence 升级；
                             #   sim<T_upd=0.75 新建）——不含 LLM 仲裁（M2 补）
                             #   候选召回：FTS 通道 + tag 通道（向量通道 S 层 ready 后接）
  Pipeline.kt                # 触发器编排：ingestSessionClosed/定时兜底/手动；
                             #   幂等游标 sessions.extracted_upto_ts；同 peer 串行
  prompts/Prompts.kt         # §3.3 提取提示词模板（原文照搬，变量填充）
  PromptRunner.kt            # LLM 调用封装：JSON mode、失败重试 1 次、块级跳过告警
```
提示词与判定规则照 MEMORY-DESIGN §3.3 原文实现（中文模板、confidence 三态判定表、importance 分档）。

### 实现者 R：retriever + context + tools 定义
```
core/src/commonMain/kotlin/com/goto/memory/retriever/
  HybridRetriever.kt         # §4：三通道候选（向量 k=64/FTS top64/保底 importance≥0.8 top10）
                             #   →线性加权评分→去重→top-n→usage log
  Scorer.kt                  # s_sem/s_fts/s_time(0.5^(Δdays/half_life))/s_imp + 权重配置
core/src/commonMain/kotlin/com/goto/memory/context/
  ContextBuilder.kt          # §5：三层注入格式（确定事实/历史观点/模型推断）；
                             #   冲突对相邻呈现；会话去重；token 预算 45/35/20+10% 裁剪
  TokenEstimator.kt          # 启发式：CJK≈1token/字，其他≈4chars/token
core/src/commonMain/kotlin/com/goto/memory/tools/
  MemoryTools.kt             # §6 四个 ToolDefinition 常量（JSON schema 照搬）
  ToolExecutor.kt            # 收到 tool_call → 调 MemoryEngine 对应方法 → 统一信封 {ok,data}
```

## 公共约定
1. R 和 P 依赖 S 的 ports 接口——S 先写 ports（纯接口，30 分钟内完成），P/R 基于接口签名先写逻辑，用接口的 fake 实现做单测，不等 S 的 SQL 实现
2. 测试：S 用内存 JDBC（`jdbc:sqlite::memory:`）跑真实 SQL 测试；P/R 用 fake ports 测逻辑；各自写各自的单测
3. 日志 kermit tag `memory`；不引入新的第三方依赖（要加先在最终回复说明理由）
4. 编译验证：`F:\tools\gradle\gradle-8.10.2\bin\gradle.bat :core:compileKotlinJvm :core:jvmTest --console=plain`
   （JAVA_HOME=C:\Program Files\Eclipse Adoptium\jdk-21.0.12.101-hotspot）
5. 模块里其他人的文件可能正在变动——编译错误若来自非自己目录，报告不修改
6. sqlite-vec 扩展 jar：S 不要尝试下载/引入 sqlite-vec 的 JNI 依赖（网络受限），
   DriverFactory 把扩展加载写成「尝试加载，失败降级」的形态，扩展路径从 config 读取（默认空=不加载）。
   FTS5 用 sqlite-jdbc 内置支持（已含 FTS5），trigram 分词 SQLite≥3.34 满足
