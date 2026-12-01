package com.goto.memory

import android.content.Context
import co.touchlab.kermit.Logger
import com.goto.memory.context.ContextBuilder
import com.goto.memory.llm.AndroidOpenAiClient
import com.goto.memory.llm.EmbeddingClient
import com.goto.memory.llm.EmbeddingConfig
import com.goto.memory.llm.LlmClient
import com.goto.memory.llm.LlmConfig
import com.goto.memory.maintenance.MaintenanceConfig
import com.goto.memory.maintenance.MaintenanceJob
import com.goto.memory.processor.ArbitrationStage
import com.goto.memory.processor.ConsolidationStage
import com.goto.memory.processor.ExtractionStage
import com.goto.memory.processor.PromptRunner
import com.goto.memory.retriever.HybridRetriever
import com.goto.memory.store.AndroidDriverFactory
import com.goto.memory.store.ConflictLookupPortImpl
import com.goto.memory.store.ports.MemoryStore
import com.goto.memory.store.ports.MessageStore
import com.goto.memory.store.ports.RuntimeMetaPort
import com.goto.memory.store.ports.SearchIndexStore

private val log = Logger.withTag("memory")

/**
 * 手机端内嵌记忆引擎组装根（对应 server 侧 jvmMain 的 `Assembly`）。
 *
 * ## 为什么需要它
 *
 * 之前手机端只能当管理端：store 层依赖 sqlite-vec 原生扩展，Android 加载不了，
 * 向量通道与 FTS 手写 SQL 都走不通，`MemoryEngine` 在手机上装不起来。
 * 现在两条通道都跨平台了：
 * - **向量**：[com.goto.memory.vector.BlobTableVectorStore]（普通表 + 纯 Kotlin 余弦）；
 * - **全文**：[AndroidDriverFactory] 按设备能力选 FTS5 或普通表镜像 + LIKE。
 *
 * 本类把 `MemoryEngine` 在手机上装配起来，使「记忆写入/检索/维护」可在设备本地完成。
 *
 * ## 装配内容（与 server Assembly 对齐）
 *
 * store 层（[AndroidDriverFactory] 产出）→ 处理管线（提取/整理/仲裁）→ 检索器
 * （混合评分）→ 维护作业 → [MemoryEngine] 门面。
 *
 * ## 与 JVM 版的已知差异
 *
 * - **LLM 客户端**：Android 没有 `java.net.http`，走 Ktor（[AndroidOpenAiClient]）；
 * - **FTS**：视设备 SQLite 是否编译 fts5 决定走 MATCH 还是 LIKE（见 Handles.ftsAvailable）；
 * - **Gateway 编排**：本类只装记忆核心。聊天编排（ChatOrchestrator）在 gateway 模块，
 *   android-app 侧按需接入（见 AppContainer）。
 */
class EmbeddedEngine private constructor(
    private val hostContext: Context,
    val handles: AndroidDriverFactory.Handles,
    val engine: MemoryEngine,
    val maintenance: MaintenanceJob,
) {

    /** 便于宿主直接取用（避免反复 handles.xxx）。 */
    val memoryStore: MemoryStore get() = handles.memoryStore
    val messageStore: MessageStore get() = handles.messageStore
    val searchIndex: SearchIndexStore get() = handles.searchIndex
    val runtimeMeta: RuntimeMetaPort get() = handles.runtimeMeta

    /** 启动期维护：FTS 漂移自检（低频，可安全重复调用）。 */
    suspend fun startupMaintenance(now: Long = System.currentTimeMillis()) {
        AndroidDriverFactory(hostContext).checkAndRepairFts(handles, now)
    }

    /** 释放数据库连接（进程退出/切换库时调用）。 */
    fun close() = handles.close()

    companion object {
        fun create(
            context: Context,
            llm: LlmConfig,
            embedding: EmbeddingConfig? = null,
            dbName: String = "goto.db",
            archiveDays: Long = 180L,
            maxImportance: Float = 0.25f,
        ): EmbeddedEngine {
            val factory = AndroidDriverFactory(context)
            val handles = factory.createHandles(
                dbName = dbName,
                embeddingDim = embedding?.dim ?: AndroidDriverFactory.DEFAULT_EMBEDDING_DIM,
            )

            log.i {
                "embedded engine assembled (db=$dbName, fts5=${handles.ftsAvailable}, " +
                    "trigram=${handles.trigramAvailable}, dim=${embedding?.dim})"
            }

            val client = AndroidOpenAiClient(llm, embedding)
            val llmClient: LlmClient = client
            // 只有配置了 embedding 段才启用向量通道（否则 L1 降级，§7.2）
            val embeddingClient: EmbeddingClient? = if (embedding != null) client else null

            val promptRunner = { PromptRunner(llmClient, model = llm.model) }

            val engine = MemoryEngine(
                memoryStore = handles.memoryStore,
                messageStore = handles.messageStore,
                searchIndex = handles.searchIndex,
                runtimeMeta = handles.runtimeMeta,
                extraction = ExtractionStage(promptRunner()),
                consolidation = ConsolidationStage(
                    memoryStore = handles.memoryStore,
                    searchIndex = handles.searchIndex,
                    arbitration = ArbitrationStage(
                        memoryStore = handles.memoryStore,
                        promptRunner = promptRunner(),
                    ),
                ),
                retriever = HybridRetriever(
                    handles.memoryStore,
                    handles.searchIndex,
                    embedding = embeddingClient,
                    conflictLookup = ConflictLookupPortImpl(handles.memoryStore),
                ),
                contextBuilder = ContextBuilder(),
                embeddingClient = embeddingClient,
                conflictLookup = ConflictLookupPortImpl(handles.memoryStore),
            )

            val maintenance = MaintenanceJob(
                engine = engine,
                searchIndex = handles.searchIndex,
                config = MaintenanceConfig(archiveDays = archiveDays, maxImportance = maxImportance),
                ftsIntervalRounds = 10,
            )

            return EmbeddedEngine(context.applicationContext, handles, engine, maintenance)
        }
    }
}
