package com.goto.memory

import com.goto.memory.context.ContextBuilder
import com.goto.memory.llm.EmbeddingClient
import com.goto.memory.model.Confidence
import com.goto.memory.model.ConsolidationReport
import com.goto.memory.model.CorePeerId
import com.goto.memory.model.Memory
import com.goto.memory.model.MemoryDraft
import com.goto.memory.model.MemoryId
import com.goto.memory.model.MemoryKind
import com.goto.memory.model.MemoryStatus
import com.goto.memory.model.RetrievedMemory
import com.goto.memory.model.RetrievalQuery
import com.goto.memory.model.SessionId
import com.goto.memory.model.SourceRef
import com.goto.memory.model.UsageRecord
import com.goto.memory.model.VersionRecord
import com.goto.memory.processor.ConsolidationStage
import com.goto.memory.processor.ExtractionStage
import com.goto.memory.processor.Pipeline
import com.goto.memory.retriever.ConflictLookupPort
import com.goto.memory.retriever.HybridRetriever
import com.goto.memory.store.ports.MemoryStore
import com.goto.memory.store.ports.MessageStore
import com.goto.memory.store.ports.RuntimeMetaPort
import com.goto.memory.store.ports.SearchIndexStore

/**
 * Memory Core 门面（DESIGN.md §5）：对 gateway/server 的唯一入口。
 * 组装六个子包（model/llm/store/processor/retriever/context）。
 *
 * 双写入路径（Q7）汇聚于同一整理管线：
 * - 路径 1：[ingestSessionClosed] → Pipeline（批量提取 + 阈值分流整理）
 * - 路径 2：[saveFromTool] → 同一 ConsolidationStage 校验/查重后落库
 *
 * 检索（Q8）：[retrieve] 走 HybridRetriever 三通道混合评分；
 * [buildContextBlock] 供 gateway 每轮注入（§5.1 三层格式）。
 */
class MemoryEngine(
    val memoryStore: MemoryStore,
    val messageStore: MessageStore,
    val searchIndex: SearchIndexStore,
    val runtimeMeta: RuntimeMetaPort,
    private val extraction: ExtractionStage,
    private val consolidation: ConsolidationStage,
    private val retriever: HybridRetriever,
    private val contextBuilder: ContextBuilder,
    /** null = 无 embedding 配置（L1 降级，§7.2）。 */
    private val embeddingClient: EmbeddingClient? = null,
    /** 冲突对查询（M2 正式化；M1 传 null 即无冲突共现）。 */
    private val conflictLookup: ConflictLookupPort? = null,
) {

    /** Pipeline：T1/T2/T3 触发器编排。 */
    val pipeline: Pipeline = Pipeline(
        messageStore = messageStore,
        extraction = extraction,
        consolidation = consolidation,
        runtimeMeta = runtimeMeta,
    )

    // ---------- 写入路径 1：批量异步管线（Q7/Q11） ----------

    /** gateway 在 active→warm 迁移时调用（Q11 会话关闭即触发）。 */
    suspend fun ingestSessionClosed(sessionId: SessionId) {
        pipeline.ingestSessionClosed(sessionId)
    }

    /** T2 兜底扫描（宿主 60s 周期调用）。 */
    suspend fun runSweep(now: Long = System.currentTimeMillis()) {
        pipeline.runSweep(now)
    }

    /** T3 手动触发（REST /api/sessions/{id}/extract；force=忽略游标全量重提）。 */
    suspend fun triggerManualExtract(sessionId: SessionId, force: Boolean = false) {
        pipeline.triggerManual(sessionId, force)
    }

    // ---------- 写入路径 2：聊天模型 Tools（Q7/Q8） ----------

    /**
     * 模型主动保存（memory_save）。confidence 固定 USER_STATED（模型转述），
     * 仍走同一 ConsolidationStage 查重/校验（DESIGN.md §5 工具表约定）。
     * @return memory_id 与整理动作（created/merged/…）；查重丢弃时 action=duplicate_dropped 且 id=null。
     */
    suspend fun saveFromTool(
        peerId: CorePeerId,
        draft: MemoryDraft,
        sessionId: SessionId?,
        now: Long = System.currentTimeMillis(),
    ): ToolSaveResult {
        val report = consolidation.processOne(draft, peerId, sessionId, now)
        return ToolSaveResult(
            memoryId = report.targetMemoryId,
            action = report.action,
            rationale = report.rationale,
        )
    }

    data class ToolSaveResult(
        val memoryId: MemoryId?,
        val action: String,
        val rationale: String,
    )

    // ---------- 检索（Q8 双通道共用评分） ----------

    /**
     * 混合检索。向量可用且配置了 embedding 时查询嵌入由 retriever 内部处理；
     * L1 降级（无 embedding/vec 不可用）自动生效（§7.2）。
     */
    suspend fun retrieve(
        query: RetrievalQuery,
        usedIn: String,
        sessionId: SessionId? = null,
        nowMs: Long = System.currentTimeMillis(),
    ): List<RetrievedMemory> = retriever.retrieve(query, usedIn, sessionId?.value, nowMs)

    // ---------- Context Builder（Q8 注入格式） ----------

    /**
     * 渲染 §5.1 三层注入块（自动注入通道）。
     * versionChains/sourceCounts 由本方法从 store 补齐（RetrievedMemory 不携带）。
     */
    suspend fun buildContextBlock(
        memories: List<RetrievedMemory>,
        currentSessionText: String?,
        contextWindowTokens: Int = 8192,
    ): String? {
        if (memories.isEmpty()) return null
        val ids = memories.map { it.memory.id }
        val versions = ids.associate { id ->
            id.value to memoryStore.getVersions(id).map { it.createdAt }
        }
        val sourceCounts = ids.associate { id ->
            id.value to memoryStore.getSources(id).size
        }
        val conflictIds = ids.associate { id ->
            id.value to conflictLookupIds(id)
        }
        return contextBuilder.build(
            memories = memories,
            sessionText = currentSessionText,
            contextWindowTokens = contextWindowTokens,
            versionChains = versions,
            conflictIds = conflictIds,
            sourceCounts = sourceCounts,
        )
    }

    private suspend fun conflictLookupIds(id: MemoryId): List<String> =
        conflictLookup?.findConflictIds(id.value) ?: emptyList()

    // ---------- 管理端 / provenance ----------

    /** 记忆列表（Inspector 浏览；status/kind 可选过滤）。 */
    suspend fun listMemories(peerId: CorePeerId, status: MemoryStatus?, kind: MemoryKind?): List<Memory> =
        memoryStore.listMemories(peerId, status, kind)

    suspend fun getMemory(id: MemoryId): Memory? = memoryStore.getMemory(id)

    suspend fun getTags(ids: Collection<MemoryId>): Map<MemoryId, Set<String>> =
        memoryStore.getTags(ids)

    /** 版本链（§7 可追溯）。 */
    suspend fun memoryHistory(id: MemoryId): List<VersionRecord> = memoryStore.getVersions(id)

    /**
     * 来源追溯（「你为什么认为我有这个观点」）。
     * M1 用 [explainMemorySimple]（model 包无 MemoryProvenance 类型，避免越界改他人文件）。
     */
    suspend fun explainMemory(id: MemoryId): Triple<Memory, List<SourceRef>, List<VersionRecord>>? {
        val memory = memoryStore.getMemory(id) ?: return null
        return Triple(memory, memoryStore.getSources(id), memoryStore.getVersions(id))
    }

    /** 用户编辑（Inspector PATCH），actor=user，走版本链。 */
    suspend fun editMemory(
        id: MemoryId,
        newContent: String,
        changeNote: String? = null,
        now: Long = System.currentTimeMillis(),
    ) = memoryStore.editMemoryContent(id, newContent, actor = "user", changeKind = "updated", changeNote = changeNote, now = now)

    /** 软删（Inspector DELETE；change_kind='retracted'）。 */
    suspend fun deleteMemory(id: MemoryId, now: Long = System.currentTimeMillis()) =
        memoryStore.softDelete(id, actor = "user", changeNote = null, now = now)

    /** 调用历史（Inspector usage 页）。 */
    suspend fun usageHistory(id: MemoryId, limit: Int = 50): List<UsageRecord> =
        memoryStore.getUsageHistory(id, limit)

    /**
     * 用户画像（memory_about_user tool + Inspector 画像页）：
     * active 记忆按 confidence 分组（M1 聚合版；M2 引入画像卡片与观点历史渲染）。
     */
    suspend fun userProfile(peerId: CorePeerId): Pair<List<String>, List<String>> {
        val all = memoryStore.listMemories(peerId, status = MemoryStatus.ACTIVE, kind = null)
        return Pair(
            all.filter { it.confidence == Confidence.USER_STATED }.map { it.content },
            all.filter { it.confidence != Confidence.USER_STATED }.map { it.content },
        )
    }

    // ---------- embedding 异步补嵌（§7） ----------

    /**
     * 对未嵌入记忆补嵌（MaintenanceJob 周期调用）。
     * 单条失败只日志；嵌入失败永不影响记忆写入与检索（L1 降级底线）。
     * @return 本轮实际成功补嵌的条数（无 embedding 配置时为 0）
     */
    suspend fun backfillEmbeddings(limit: Int = 100): Int {
        val client = embeddingClient ?: return 0
        val pending = memoryStore.findUnembedded(limit)
        var done = 0
        for (memory in pending) {
            runCatching {
                val vec = client.embed(listOf(memory.content)).first()
                searchIndex.upsertVector(memory.id, memory.peerId, vec)
                memoryStore.markEmbedded(memory.id, System.currentTimeMillis())
                done += 1
                Unit
            }.onFailure { e ->
                co.touchlab.kermit.Logger.withTag("memory").w { "backfillEmbeddings ${memory.id.value}: ${e.message}" }
            }
        }
        return done
    }
}
