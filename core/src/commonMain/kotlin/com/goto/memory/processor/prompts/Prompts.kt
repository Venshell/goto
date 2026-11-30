package com.goto.memory.processor.prompts

/**
 * 提取提示词模板（MEMORY-DESIGN §3.3 原文照搬）。
 *
 * 变量填充约定（processor.PromptTemplate）：
 * - {{peer_name}}   peer 显示名（缺失时回退「用户」）
 * - {{bot_name}}    bot 显示名（MessageBatch.botName）
 * - {{prev_summary}} 上一会话摘要（缺失时回退「（无）」）
 * - {{transcript}}  对话记录，行格式 `[n] 方向 内容 时间`
 */
object Prompts {

    /** §3.3 提取提示词模板，原文逐字。 */
    const val EXTRACTION_TEMPLATE: String = """# 角色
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
没有值得提取的内容 → 输出 []。不要输出 JSON 以外的任何文字。"""

    /**
     * 填充模板变量。占位符按长度降序替换（先长后短，避免前缀互吞——
     * 当前四个变量无前缀关系，仅为防御未来追加变量）。
     */
    fun renderExtraction(
        peerName: String?,
        botName: String,
        prevSummary: String?,
        transcript: String,
    ): String = EXTRACTION_TEMPLATE
        .replace("{{peer_name}}", peerName?.takeIf { it.isNotBlank() } ?: "用户")
        .replace("{{bot_name}}", botName.ifBlank { "助手" })
        .replace("{{prev_summary}}", prevSummary?.takeIf { it.isNotBlank() } ?: "（无）")
        .replace("{{transcript}}", transcript)
}
