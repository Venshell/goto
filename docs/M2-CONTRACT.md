# M2 实现契约（版本管理完善 + 冲突仲裁 + 关系网络）

M1 已交付全部基础设施。M2 范围（DESIGN.md §6 第二阶段；MEMORY-DESIGN §3.4 完整版）：

1. **ConsolidationStage LLM 仲裁补全**：M1 只有阈值分流（≥T_dup 去重 / <T_upd 新建 / 中间带按新建），
   M2 补中间带的 LLM 仲裁四判定：merge_into / supersede / mark_conflict / create_new
2. **ConflictLookupPort 正式实现**：retriever.RetrieverPorts.kt 的接口（findConflictIds），
   落点是 memory_entities(role='contradicts') 双向查询
3. **实体抽取与关系网络**：从记忆草稿提取实体（person/project/concept/place/org）→
   entities/memory_entities/entity_edges 落库 → 检索/画像/API 消费
4. **时间窗规则**：§3.4——候选 updated_at 距今 > window_days(180) 不改旧记忆，新建+标注演化

已就绪基础设施（禁止重复建设）：
- 表：entities/memory_entities/entity_edges（commonMain/sqldelight/com/goto/memory/db/*.sq，含基本 insertEntity）
- MemoryStore 已有：supersede/updateConfidence/appendSources/editMemoryContent/getVersions
- retriever.ConflictLookupPort 接口已定义（RetrieverPorts.kt）
- ConsolidationStage 已有阈值分流骨架 + simByTags + handleDuplicate
- PromptRunner（core/processor/PromptRunner.kt）可复用做 LLM 调用
- server/.../api/ApiServer.kt 已有 M1 端点，可追加

## 分工

### 实现者 M2-A：仲裁与冲突（core/processor + core/store）
```
core/src/commonMain/kotlin/com/goto/memory/processor/
  ArbitrationStage.kt        # 中间带 LLM 仲裁：§3.4 提示词骨架照搬（四判定 JSON 输出）
                             #   merge_into：仅 semantic/user_model；episodic 永不合并；
                             #   合并文本保留双方细节不得引入新信息
                             #   supersede：调 MemoryStore.supersede，旧内容留版本链
                             #   mark_conflict：双 active 共存 + memory_entities(role=contradicts)
                             #   双向标注 + change_note
                             #   create_new：独立新建
                             #   时间窗：候选 updated_at 距今 > window_days 不改旧记忆（新建+标注）
  ConsolidationStage.kt      # 修改：中间带（T_upd ≤ sim < T_dup）改走 ArbitrationStage；
                             #   其余保持。注意保持 M1 测试兼容（中间带默认行为变化要同步改测试）
core/src/commonMain/kotlin/com/goto/memory/store/ports/MemoryStore.kt
                             # 追加：findConflictPairs(peerId)/getMemoryEntities(id) 等需要的查询
core/src/jvmMain/kotlin/com/goto/memory/store/Jdbc*.kt  # 对应实现 + *.sq 追加查询语句
core/src/commonMain/kotlin/com/goto/memory/retriever/ 适配
                             # ConflictLookupPort 的正式实现类（可放 store 或 retriever 适配器），
                             # 查 memory_entities(role='contradicts') 双向
测试：仲裁四判定 fake-LLM 表驱动；时间窗外窗内；冲突双向查询；M1 回归不破
```

### 实现者 M2-B：实体网络（core 新 entity 包 + server API）
```
core/src/commonMain/kotlin/com/goto/memory/entity/
  EntityExtractor.kt         # 从 MemoryDraft.content + 既有实体表提取/匹配实体：
                             #   LLM 调用（PromptRunner 复用）：识别实体名/类型/别名，
                             #   与 entities 表既有实体做名称/别名精确+包含匹配（复用不新建）
  EntityStore.kt             # entities/memory_entities/entity_edges 的读写 port
                             #   （getOrCreate、linkMemory、upsertEdge、neighbors、byName）
core/src/jvmMain/kotlin/com/goto/memory/entity/JdbcEntityStore.kt  # 实现（*.sq 追加查询）
core/src/commonMain/kotlin/com/goto/memory/entity/Relations.kt     # 关系网络查询结果模型
集成点：ConsolidationStage 落库后调 EntityExtractor（可开关 config）；M2 先独立可测
server/src/commonMain/kotlin/goto/server/api/ApiServer.kt
                             # 追加端点：GET /api/entities?peer=&query=（实体列表/搜索）、
                             #   GET /api/entities/{id}/neighbors（关系邻接）、
                             #   GET /api/memories/{id}/entities
测试：实体匹配复用（同名/别名不新建）、edge upsert 幂等、API 端点 smoke
```

## 公共约定（同 M1-CONTRACT）
- 编译验证：F:\tools\gradle\gradle-8.10.2\bin\gradle.bat :core:compileKotlinJvm :core:jvmTest :server:compileKotlinJvm
  （JAVA_HOME=C:\Program Files\Eclipse Adoptium\jdk-21.0.12.101-hotspot）
- M2-A 改 ConsolidationStage 会动 P/R 依赖的签名——**只增不改**：processOne 签名保持，
  新增带仲裁的重载或构造参数（arbitration: ArbitrationStage? = null，null=保持 M1 行为）
- 对方目录文件只读；冲突报告不改
- 测试放各自目录 commonTest/jvmTest；fake LLM 模式照 core 测试现状
