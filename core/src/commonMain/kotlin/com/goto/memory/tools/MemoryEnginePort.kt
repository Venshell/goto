package com.goto.memory.tools

import com.goto.memory.model.CorePeerId
import com.goto.memory.model.MemoryDraft
import com.goto.memory.model.MemoryId
import com.goto.memory.model.RetrievalQuery
import com.goto.memory.model.RetrievedMemory
import com.goto.memory.model.SourceRef
import com.goto.memory.model.VersionRecord

/**
 * MemoryEngine 预期接口（DESIGN.md §5 MemoryEngine 门面）。
 *
 * 现状：MemoryEngine 门面尚未落地，ToolExecutor 依赖本同签名接口；
 * 门面实现出现后由 gateway 组装注入即可（手写构造注入，DESIGN.md §2）。
 *
 * 与 DESIGN.md §5 的签名差异（最终回复已列）：
 * - saveFromTool 返回 SaveOutcome（memory_id + action）而非裸 MemoryId——
 *   §6.5 要求 memory_save 信封含 action（created/merged/superseded）；
 *   门面若按原签名落地，适配层把 MemoryId 包成 SaveOutcome(id, "created")。
 * - aboutUser 以检索条目承载画像（UserProfile 类型尚未在 model 落地）；
 *   aspect=null 返回整体画像条目，非空返回该侧面相关记忆。
 * - sourceCounts：批量为 ids 取来源消息条数（memory_sources 计数），
 *   供 §6.5 provenance_hint 与 context.ContextBuilder 的推断层「依据 N 条来源」。
 * - explainMemory 返回 MemoryProvenanceData（model/provenance 包尚未落地，
 *   先在 tools 包内承载，字段对齐 MEMORY-DESIGN §1.1 MemoryProvenance）。
 */
interface MemoryEnginePort {

    /** memory_save 整理结果（§6.5：让模型知道自己保存的结果被如何整理）。 */
    data class SaveOutcome(val memoryId: MemoryId, val action: String)

    /** 记忆来源追溯（§6.5：sources + versions + conflict_with）。 */
    data class MemoryProvenanceData(
        val memoryId: MemoryId,
        val sources: List<SourceRef>,
        val versions: List<VersionRecord>,
        val conflictWith: List<MemoryId>,
    )

    /** 检索（Q8 双通道共享：tool_query 通道）。 */
    suspend fun retrieve(query: RetrievalQuery): List<RetrievedMemory>

    /** 写入路径 2：聊天模型主动保存（Q7；draft 进同一 ConsolidationStage）。 */
    suspend fun saveFromTool(peerId: CorePeerId, draft: MemoryDraft): SaveOutcome

    /** 画像查询（memory_about_user；aspect 为空 = 整体画像）。 */
    suspend fun aboutUser(peerId: CorePeerId, aspect: String?): List<RetrievedMemory>

    /** 批量取来源消息条数（memory_sources 计数；缺省 id 不出现在结果中）。 */
    suspend fun sourceCounts(ids: List<MemoryId>): Map<String, Int>

    /** 来源链 + 版本链 + 冲突对（memory_provenance；DESIGN.md §5 explainMemory）。 */
    suspend fun explainMemory(id: MemoryId): MemoryProvenanceData
}
