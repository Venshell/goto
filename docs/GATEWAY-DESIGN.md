# gateway 模块设计要点（M1）

gateway 是 Chat Gateway：连接 channel 层与 memory core 的编排层。Q9：人格模板在这里，core 不含人格。

## 包结构
```
gateway/src/commonMain/kotlin/goto/gateway/
  SessionStateMachine.kt    # Q11 时间分段：active(≤warm_gap)→warm(≤archive_gap)→archived
                            #   迁移时发 SessionClosed（active→warm 触发 T1 提取）
  Persona.kt                # 人格模板（system prompt 骨架，可替换）
  ChatOrchestrator.kt       # 单轮编排：入站→落库→检索注入→LLM(tools 循环)→回复→落库
  MemoryToolHandlers.kt     # tools JSON schema 装配 + 分发到 MemoryEngine
  GatewayConfig.kt          # warm_gap/archive_gap/compact 阈值/注入参数/模型名
  Compactor.kt              # Q11 滚动压缩：活跃会话超阈值把旧轮次压摘要
```

## 单轮流程（ChatOrchestrator.runTurn）
1. InboundMessage → MessageStore.appendMessage（原始记录只追加）
2. SessionStateMachine.touch(sessionId, ts)：状态迁移处理（warm→active 回归、active→warm 关闭）
3. retrieve：MemoryEngine.retrieve(query=当前用户消息, usedIn=injection)
4. buildContextBlock：三层注入块（含会话去重）
5. 组装 messages：[system=人格+记忆块] + compact 摘要(若有) + 最近 N 轮原文 + 当前消息
6. LLM chat（带 4 个 memory tools）→ 若 tool_calls 循环执行（memory_save→MemoryEngine.saveFromTool 等）
7. 回复文本 → channel.send → appendMessage(outbound)
8. compact 检查：会话消息超阈值 → 压最旧轮次为摘要存 sessions.summary

## Q11 状态机
```
touch(now):
  gap = now - session.lastMsgAt
  gap ≤ warm_gap(5min)      → active（继续）
  warm_gap < gap ≤ 1h       → warm 回归（注入近期摘要锚定）；若此前 active→warm 已触发提取，本会话继续追加
  gap > 1h                  → archived 旧会话 + 新建会话（冷启动）
定时 sweep（60s）:
  active 且静默超 warm_gap → 标记 warm + engine.ingestSessionClosed（T1 提取）
  warm 且静默超 archive_gap(1h) → archived（生成会话 summary 供回归锚定）
```

## gateway 不做的事
- 不存人格进记忆库（Q9）
- 不直接写 SQL（全走 MessageStore/MemoryEngine）
- 不处理渠道协议（全走 ChannelAdapter）
