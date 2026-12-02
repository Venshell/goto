# 纯本地化方案（Local-First Plan）· 定稿

> 状态：**方案已定，未开始实现**。
> 已验证的技术事实标注 ✅，待实现时再确认的标注 ⏳。

---

## 0. 一句话方案

**向量模型本地跑（ONNX），LLM 走用户自己配的云端 API；模型不打包进 APK，
首次使用时在开屏引导页按设备能力推荐并下载。**

| 组件 | 形态 | 外发数据 |
|---|---|---|
| 记忆存储 / FTS / 向量索引 | 已在设备内（已完成） | 无 |
| **向量模型（embedding）** | **设备本地 ONNX**（本方案新增） | **无——记忆原文不再出设备** |
| LLM（提取/仲裁/对话） | 云端 API，用户自配 | 提取时的对话内容（与用任何 AI 助手等同） |
| 模型文件 | 按需下载，不入 APK | 无 |

---

## 1. 已验证的技术事实（2026-12 调研）

### ✅ 模型选型

| 模型 | 维度 | 量化体积 | 内存占用 | 许可证 | 来源 |
|---|---|---|---|---|---|
| **bge-small-zh-v1.5**（推荐） | 512 | int8 ≈ 24 MB | < 0.5 GB | MIT | `Xenova/bge-small-zh-v1.5` |
| bge-base-zh-v1.5 | 768 | ≈ 102 MB | ~1 GB | MIT | 同上（需确认 Xenova 镜像） |
| bge-m3 | 1024 | ≈ 2.2 GB | 2 GB+ | MIT | 官方仓库，无官方 ONNX |

- `BAAI/bge-small-zh-v1.5` 官方仓库**只有 PyTorch 格式**（model.safetensors + pytorch_model.bin），无 ONNX。
- 社区镜像 **`Xenova/bge-small-zh-v1.5` 提供全套 ONNX**：`onnx/model.onnx`、`model_fp16.onnx`、`model_int8.onnx`、`model_q4.onnx`（API 已确认文件存在；⏳ 下载直链需实测，hf-mirror 对 HEAD 请求返回 404，用 GET + Range 验证）。
- 池化方式已从 `1_Pooling/config.json` 确认：**`cls_token = true`**（取 CLS 向量后 L2 归一化，绝不能用 mean pooling）。

### ✅ 设备能力（PJX110 实测）

```
arm64-v8a / Android 16 (SDK 36)
内存 15.5 GB 总计 / 4.1 GB 可用
存储 42 GB 可用
```

4.1GB 可用内存 → bge-small/base 均可流畅运行；bge-m3 在该设备可用但无必要。

### ✅ 质量基线（必须接近才能换）

线上 bge-m3 在模拟记忆库（5 记忆 × 5 查询）上 Top-1 = **80%**。
失败案例：「有什么不能吃的」→ 误中「想吃麻酱」而非「花生过敏」——
**纯语义检索无法做逻辑推理**，这是固有局限，换模型解决不了，
靠三通道打分（语义 0.45 / 全文 0.25 / 时间 / 重要度）与 FTS 兜底。

**本地模型的验收线：同一测试集 Top-1 ≥ 4/5，且相似度分档特征一致
（同义 > 同词不同义 > 无关）。**

### ✅ 现有架构接入点（上层零改动）

```
EmbeddingEncoder（新接口）        ← 唯一新增抽象
   ↑ 实现：OnnxEmbeddingEncoder（androidMain）
VectorStore（已有接口）           ← 已有 BlobTableVectorStore 直接复用
VectorIndex（已有门面）           ← 不动
检索打分（已有）                  ← 不动
```

LLM 侧 `LlmClient` 已有接口，`AndroidOpenAiClient` 已在 Android 端实现，
**只需新增流式接口** `chatStream(): Flow<ChatChunk>`（改善首字延迟）。

---

## 2. 开屏引导页（Onboarding）—— 产品核心

### 2.1 触发与状态机

```
App 启动 → Prefs.isOnboarded?
  ├─ false → 引导页（4 步）
  └─ true  → 主界面
```

```kotlin
enum class OnboardStep { WELCOME, MODEL_PICK, DOWNLOADING, LLM_SETUP, DONE }
```

### 2.2 四步流程

**第 1 步 · 数据边界说明（不可跳过）**

明确写出三句话：
- 记忆的存储、索引、检索全部在本机
- 向量模型跑在手机上，**记忆原文不出设备**
- 「理解新对话」时会调用你配置的 AI 接口（对话内容会外发）

**第 2 步 · 设备检测 + 模型推荐**

读取 `ActivityManager.memoryClass` / `MemoryInfo` + `StatFs` 可用空间 +
`Build.SUPPORTED_ABIS`，按内存分档推荐：

| 可用内存 | 推荐 | 说明 |
|---|---|---|
| < 2 GB | bge-small-zh | 唯一安全选择 |
| 2-4 GB | **bge-small-zh（默认推荐）** | 质量/开销平衡 |
| 4-8 GB | bge-small-zh 推荐，base 可选 | |
| > 8 GB | base 可选；m3 标「⚠ 内存代价大」 | 不隐藏选项，只标注风险 |

**第 3 步 · 下载**（进度 + 字节数 + 断点续传 + 失败可重试 + 手动导入入口）

**第 4 步 · LLM 配置（可跳过）**

「稍后配置」必须存在：无 LLM 时记忆的存储与手动检索仍可用，只是不能自动提取。
提供「测试连接」按钮（已有实现，已修好 NetworkOnMainThreadException）。

### 2.3 推荐文案原则

- 不隐藏高配选项，只标注风险（"⚠ 需 2GB+ 常驻内存"）
- 推荐项标 ⭐ 并说明理由（"当前设备可流畅运行"）
- LLM 步骤强调"用你自己的 API Key，goto 不提供也不代理任何 AI 服务"

---

## 3. 模型管理

### 3.1 目录清单（assets 内置 `model-catalog.json`，只含元数据，无模型本体）

```json
[
  { "id": "bge-small-zh-v1.5", "dim": 512, "sizeBytes": 25690112,
    "license": "MIT", "repo": "Xenova/bge-small-zh-v1.5",
    "file": "onnx/model_int8.onnx",
    "urls": ["https://hf-mirror.com/...", "https://huggingface.co/..."],
    "sha256": "…", "minFreeRamMb": 512, "recommended": true }
]
```

### 3.2 存储

```
context.filesDir/models/<model-id>/
  ├─ model.onnx
  ├─ tokenizer.json
  └─ .verified        （SHA-256 校验通过的标记）
```

### 3.3 下载器（ModelDownloader）

- WorkManager 后台任务，杀进程可恢复
- HTTP Range 断点续传（`.tmp` 累积）
- 多源回退：hf-mirror → huggingface → 用户自定义源 → 手动导入
- SHA-256 校验，失败即删重下
- 换模型触发**全量索引重建**（见坑 1）

---

## 4. 实现要点（把已知的坑固化成规范）

| # | 坑 | 对策（已定） |
|---|---|---|
| 1 | 换模型必须重建索引 | `VectorIndex` 已有混维守卫（返回空 + 告警）；UI 层加确认弹窗 + 进度 + 期间降级纯 FTS |
| 2 | 首次索引耗时（5000 条 ≈ 2.5 min） | WorkManager 后台 + 通知栏进度 + 可中断续跑 |
| 3 | HF 被墙 | 默认 hf-mirror；支持自定义源；**手动导入**（文件管理器选 .onnx）为最后兜底 |
| 4 | 池化方式错误会毁掉相似度分布 | **CLS token + L2 归一化**（已从上游 config 确认）；实现后用相似度矩阵测试验证 |
| 5 | ONNX 只吃 token id | 分词方案二选一：`ai.djl.huggingface:tokenizers`（快）或自实现 WordPiece ~200 行（零依赖）。中文 BGE 字符级分词，不复杂。⏳ 实现时定 |

**实现后的强制验证**（写进测试）：

```kotlin
// 与 §1 基线同款的语义分档测试
同义对（"对花生过敏" vs "吃花生会起疹子"）  相似度 > 0.6
无关对（"花生过敏" vs "股市大涨"）          相似度 < 同义对 - 0.2
同词不同义（"花生过敏" vs "爱吃花生酱"）    居中
```

---

## 5. 分阶段任务

### M-local-1（第一个可交付：记忆原文不出设备）

1. `EmbeddingEncoder` 接口 + `OnnxEmbeddingEncoder` 实现
2. `BertTokenizer`（DJL 或自实现）
3. `ModelDownloader`（续传/校验/多源/手动导入）
4. 开屏引导页 4 步（设备检测 + 推荐 + 下载 + LLM 配置）
5. `EmbeddedEngine` 接线：本地 encoder 替代 HTTP embedding client
6. 验收：断网状态下写入记忆 + 语义检索命中；相似度分档测试通过
7. 回归：532 tests 全绿；未下载模型时全部功能不崩（降级纯 FTS）

### M-local-2（模型管理）

- 设置页「向量模型」：已下载列表 / 剩余空间 / 切换 / 删除
- 切换时重建索引（确认弹窗 + 进度 + 降级）
- LLM 流式接口 `chatStream`

### M-local-3（打磨）

- 低内存设备降级策略（模型加载失败的兜底）
- 下载诊断（失败原因具体化：网络/空间/校验）
- 首次构建索引用户提示

---

## 6. 依赖与体积

```toml
# M-local-1 新增
onnxruntime-android = "com.microsoft.onnxruntime:onnxruntime-android:1.20.0"  # ~15MB APK 增量
# 分词器二选一
ai.djl.huggingface:tokenizers    # 或自实现 WordPiece
```

APK 预估：25.3 MB → **约 40 MB**。模型文件不打包。

---

## 7. 明确不做的事

- ❌ 不内置任何模型进 APK
- ❌ 不内置/代理任何 LLM 服务（用户自带 Key，见 PROVIDERS.md）
- ❌ 不做端侧 LLM 推理（Qwen1.5B 方案搁置：记忆提取需要严格 JSON，
  1.5B 质量不达标的风险高；LLM 走云端 API 已满足需求）
- ❌ 不在引导页隐藏高风险选项（只标注风险，让用户知情选择）
