package com.goto.memory.store.ports

import com.goto.memory.model.Confidence
import com.goto.memory.model.CorePeerId
import com.goto.memory.model.Memory
import com.goto.memory.model.MemoryDraft
import com.goto.memory.model.MemoryId
import com.goto.memory.model.MemoryKind
import com.goto.memory.model.MemoryStatus
import com.goto.memory.model.MessageId
import com.goto.memory.model.SessionId
import com.goto.memory.model.SourceRef
import com.goto.memory.model.UsageRecord
import com.goto.memory.model.VersionRecord

/**
 * memory_entities 行的 neutral 视图（M2-A：冲突自指对与 M2-B 真实实体关联共用）。
 * [entityId] 在冲突标注行承载对方记忆 id；在真实实体关联行承载实体 id。
 */
data class MemoryEntityRef(
    val memoryId: MemoryId,
    val entityId: String,
    val role: String?,
)

/**
 * 记忆 CRUD 与查询（M1-CONTRACT 实现者 S）。
 *
 * 一致性约定（MEMORY-DESIGN §2.3 / §2.6）：
 * - [createMemory] 单事务原子落库 memories + memory_tags + memory_sources + memory_versions，
 *   并在**同一事务内**同步 FTS（external content 三同步点之一：插入）；
 * - [editMemoryContent]/[hardDelete] 在事务内维护 FTS（删除/编辑同步点）；
 * - status 变化（[softDelete]/[supersede]）**不同步 FTS**——词条保留，检索 SQL 按 status='active' 过滤；
 * - 向量写入不在记忆事务内（§7 异步补嵌，经 [SearchIndexStore.upsertVector] + [markEmbedded]）。
 */
interface MemoryStore {

    // ---------- 写入 ----------

    /**
     * 新建记忆（单事务四表原子 + FTS 同步），返回新 [MemoryId]。
     * importance 必须在 [0,1]，kind/confidence/status 由 CHECK 白名单约束；
     * 违反约束抛出异常并整体回滚（四表无残留）。
     * 版本链初始写入 change_kind='created'、version_no=1、change_note=draftReason。
     */
    suspend fun createMemory(
        draft: MemoryDraft,
        peerId: CorePeerId,
        sourceSession: SessionId?,
        actor: String,
        now: Long,
    ): MemoryId

    /**
     * 编辑记忆内容：content/updated_at 更新 + FTS 先删旧词条再写新 + 版本追加。
     * changeKind 由调用方指定（updated|merged|retracted…）；记忆不存在时抛 [IllegalArgumentException]。
     */
    suspend fun editMemoryContent(
        id: MemoryId,
        newContent: String,
        actor: String,
        changeKind: String,
        changeNote: String?,
        now: Long,
    )

    /**
     * 升级既有记忆 confidence（§3.4 查重命中且草稿可信度更高时），追加版本（change_kind='updated'）。
     * 内容不变，不动 FTS。
     */
    suspend fun updateConfidence(
        id: MemoryId,
        confidence: Confidence,
        actor: String,
        changeNote: String?,
        now: Long,
    )

    /** 追加来源消息（幂等 INSERT OR IGNORE；§3.4 重复记忆的来源并入用）。 */
    suspend fun appendSources(id: MemoryId, messageIds: List<MessageId>)

    /**
     * 旧记忆被新记忆取代（§3.4 supersede）：status→superseded、superseded_by→新 id，
     * 追加版本（change_kind='updated'）。旧内容原样保留在版本链，只追加不覆盖。
     */
    suspend fun supersede(
        id: MemoryId,
        supersededBy: MemoryId,
        actor: String,
        changeNote: String?,
        now: Long,
    )

    /** 软删：status→deleted + 版本（change_kind='retracted'）。FTS 词条保留，检索侧过滤。 */
    suspend fun softDelete(id: MemoryId, actor: String, changeNote: String?, now: Long)

    /**
     * 物理删除：子表（tags/sources/versions/usage_log）与 FTS 词条随主表单事务清除；
     * 向量条目尽力清理（表不存在/扩展失败静默，不阻断）。
     */
    suspend fun hardDelete(id: MemoryId)

    // ---------- 向量同步状态（§7） ----------

    /** 异步补嵌回填：落 embedded_at。 */
    suspend fun markEmbedded(id: MemoryId, embeddedAt: Long)

    /** 未嵌入的 active 记忆（MaintenanceJob 回填队列，按 created_at 升序）。 */
    suspend fun findUnembedded(limit: Int): List<Memory>

    // ---------- 读取 ----------

    suspend fun getMemory(id: MemoryId): Memory?

    /** 批量读取（检索后处理取完整对象），结果顺序未定义。 */
    suspend fun getMemories(ids: Collection<MemoryId>): List<Memory>

    /** 批量取标签（RetrievedMemory.tags / 去重用），仅返回命中的 memory_id。 */
    suspend fun getTags(memoryIds: Collection<MemoryId>): Map<MemoryId, Set<String>>

    /** 来源消息追溯（§6.5 provenance：消息 id + 会话 + 时间 + 摘录），按消息时间升序。 */
    suspend fun getSources(memoryId: MemoryId): List<SourceRef>

    /** 版本链（version_no 升序）。 */
    suspend fun getVersions(memoryId: MemoryId): List<VersionRecord>

    /** 管理端列表（updated_at 降序）；status/kind 为 null 时不过滤。 */
    suspend fun listMemories(
        peerId: CorePeerId,
        status: MemoryStatus? = null,
        kind: MemoryKind? = null,
    ): List<Memory>

    // ---------- consolidation 候选召回（§3.4 tag 通道 / §4 保底通道） ----------

    /** tag 通道：与给定标签精确重叠的 active 记忆，updated_at 降序。 */
    suspend fun findByTags(peerId: CorePeerId, tags: Collection<String>, limit: Int): List<Memory>

    /** 保底召回（§4）：importance ≥ minImportance 的 active 记忆，updated_at 降序。 */
    suspend fun findHighImportance(peerId: CorePeerId, minImportance: Float, limit: Int): List<Memory>

    // ---------- 使用记录（§4 后处理 / §6.5 provenance / Inspector） ----------

    /** 写 memory_usage_log（§4 检索后处理）。 */
    suspend fun logUsage(records: List<UsageRecord>)

    /** 延迟写：last_used_at + use_count+1，不阻塞检索返回路径。 */
    suspend fun touchUsage(memoryIds: Collection<MemoryId>, now: Long)

    /** 调用历史（ts 降序）。 */
    suspend fun getUsageHistory(memoryId: MemoryId, limit: Int): List<UsageRecord>

    // ---------- 冲突仲裁标注（M2-A：MEMORY-DESIGN §3.4 mark_conflict） ----------
    //
    // 默认实现抛 UnsupportedOperationException：既有 fake 实现（M1 测试）零改动即兼容，
    // 仅真正消费冲突标注的 JVM 实现与 M2 测试 fake 需要覆盖。

    /**
     * mark_conflict 双向标注（§3.4：内容矛盾但用户未明确否定 → 两条共存、均保持 active）。
     *
     * 落库形态（M2 简化，M2-CONTRACT 约定）：memory_entities 表自指对——
     * entity_id 列直接承载**对方记忆 id**（不经 entities 表），写入
     * (memoryIdA, memoryIdB, 'contradicts') 与 (memoryIdB, memoryIdA, 'contradicts') 两行。
     * 幂等（重复标注无副作用）；两条记忆内容与 status 均不变。
     */
    suspend fun markConflictPair(memoryIdA: MemoryId, memoryIdB: MemoryId, now: Long): Unit =
        throw UnsupportedOperationException("conflict marking not supported by this MemoryStore")

    /**
     * 与 [memoryId] 双向关联的冲突记忆 id（role='contradicts'，
     * from=memoryId OR to=memoryId 语义；结果不含 [memoryId] 自身，去重升序）。
     * [ConflictLookupPort] 的数据源。
     */
    suspend fun findConflictingIds(memoryId: MemoryId): List<MemoryId> =
        throw UnsupportedOperationException("conflict lookup not supported by this MemoryStore")

    /** 某记忆的全部 memory_entities 行（entity_id / role；Inspector 与 M2-B 消费用）。 */
    suspend fun getMemoryEntities(memoryId: MemoryId): List<MemoryEntityRef> =
        throw UnsupportedOperationException("memory entity refs not supported by this MemoryStore")

    /** 某 peer 下全部冲突对（两侧均存在且同 peer；审计/Inspector 用），去重无序。 */
    suspend fun findConflictPairs(peerId: CorePeerId): List<Pair<MemoryId, MemoryId>> =
        throw UnsupportedOperationException("conflict pair listing not supported by this MemoryStore")

    // ---------- 记忆维护（M3-C：MEMORY-DESIGN §3.5 T2 MaintenanceJob / DESIGN §6 第三阶段） ----------
    //
    // 默认实现抛 UnsupportedOperationException（与 M2 冲突方法同策略）：既有 fake 实现零改动兼容，
    // 仅 JVM 实现与维护测试 fake 需要覆盖。

    /**
     * 自动归档候选：status='active' 且 importance < [maxImportance] 且
     * 最后活跃时间早于 [cutoffMs]。最后活跃时间 = last_used_at（null 回退 updated_at），
     * 由调用方换算（nowMs - idleThresholdMs → cutoffMs）。
     * updated_at 升序（最久未用优先），[limit] 截断（archiveBatchLimit）。
     */
    suspend fun findArchiveCandidates(cutoffMs: Long, maxImportance: Float, limit: Int): List<Memory> =
        throw UnsupportedOperationException("archive candidates not supported by this MemoryStore")

    /**
     * 自动归档：status→archived + updated_at 刷新 + 版本链追加（change_kind='maintenance'、
     * actor='maintenance'）。FTS 词条保留（status 变化不同步 FTS，检索 SQL 过滤）；
     * last_used_at/use_count 保留使用痕迹。记忆不存在时抛 [IllegalArgumentException]。
     */
    suspend fun archiveMemory(id: MemoryId, changeNote: String?, now: Long): Unit =
        throw UnsupportedOperationException("archiving not supported by this MemoryStore")
}
