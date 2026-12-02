# 模型供应商接入

goto 的模型层只依赖一个协议：**OpenAI 兼容的 HTTP 接口**。任何实现该协议的
服务都可以接入——本地推理、云托管、自建网关，代码不需要改动。

## 两个可配置项

`data/config.json`（服务端）或 App 内的「模型服务」设置页：

| 配置 | 用途 | 必需 |
|---|---|---|
| `llm` | 记忆提取、仲裁、对话生成 | 是 |
| `embedding` | 向量化，供语义检索 | 否（缺省时降级为纯全文检索） |

两者都是 `{ baseUrl, apiKey, model, dim? }` 结构：

```json
{
  "llm": {
    "baseUrl": "https://api.openai.com/v1",
    "apiKey": "sk-...",
    "model": "gpt-4o-mini"
  },
  "embedding": {
    "baseUrl": "https://api.openai.com/v1",
    "apiKey": "sk-...",
    "model": "text-embedding-3-small",
    "dim": 1536
  }
}
```

**`dim` 必须与实际模型输出维度一致。** goto 会把它写入 `schema_meta`，之后
维度不一致的向量写入会被拒绝——换嵌入模型必须重建索引，静默混入会让检索
结果全部不可信。

## 已验证可用的组合

| 场景 | LLM | Embedding | 说明 |
|---|---|---|---|
| 云端（通用） | 任意 OpenAI 兼容 | `text-embedding-3-small` (1536) | 开箱可用 |
| 本地（Ollama） | `qwen2.5` 等 | `nomic-embed-text` (768) | 完全离线 |
| 自建网关 | 任意 | 任意 | 需实现 `/v1/chat/completions` 与 `/v1/embeddings` |

## 无嵌入模型时的行为

`embedding` 留空是**受支持的一等状态**，不是降级缺陷：

```
score = 0.45·s_sem + 0.25·s_fts + 0.15·s_time + 0.15·s_imp
```

`embedding` 为空时 `s_sem` 恒为 0，其余三项权重归一化后继续排序。全文检索
（FTS5 + trigram，中文子串可命中）本身已能覆盖大部分召回需求。

这条路径有测试覆盖：`embeddingFailure_fallsBackToL1`。

## 隐私边界

**记忆内容的原文会发送给所配置的 `embedding` 服务做向量化。**

这是本系统唯一不可避免的外发数据——语义检索必须把文本变成向量。若这一点
不可接受，有两条路：

1. **不配置 `embedding`** → 记忆原文不出本机，检索退化为全文匹配
2. **本地跑嵌入模型** → 完全离线（例如 Ollama 的 `nomic-embed-text`，约 270MB）

`llm` 同理：记忆提取需要把对话内容发给模型。同样的两条路适用。

## 关于非公开接口

本项目**不包含**任何针对特定商业服务内部接口的适配代码。

早期开发曾用本地脚本直连某个未公开端点做联调，那些脚本属于个人测试工具，
不在本仓库中，也不会随项目分发。它们的做法（读取本机凭据文件、调用未公开
路由）不适合作为项目的依赖形态——接口随时可能变化，也无法向用户承诺可用性。

正式接入只会走两类路径：

1. **标准 OpenAI 兼容 API**（当前实现）
2. **内置模型**（未来考虑，见下）

## 未来：内置模型

如果要在 Android 端完全离线运行，需要解决两件事：

| 问题 | 现状 | 可行路径 |
|---|---|---|
| 嵌入模型 | 依赖外部 HTTP | 导出 ONNX，用 ONNX Runtime Mobile 推理（bge-small-zh 约 100MB） |
| 生成模型 | 依赖外部 HTTP | 端侧小模型（如 Qwen2.5-0.5B/1.5B 量化版），质量有限 |

向量层已为此做好准备：`VectorKernel` 与 `VectorStore` 是两个独立接口，换成本地
推理只需实现新的 `VectorStore`，检索逻辑与上层全部不动。详见
`core/src/commonMain/kotlin/com/goto/memory/vector/VectorKernel.kt`。

生成模型端侧化是更大的工程，暂不列入路线图。
