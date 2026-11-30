package com.goto.memory.entity

import com.goto.memory.model.CorePeerId
import com.goto.memory.model.EntityId
import com.goto.memory.model.MemoryId

/**
 * 实体网络读写 port（M2-CONTRACT 实现者 B；DESIGN.md §3.2 三表语义）。
 *
 * 幂等约定：
 * - [getOrCreate] 同 peer 内 name（大小写不敏感）或任一 alias 命中既有实体 → 复用 id 不新建；
 * - [linkMemory] 重复关联同 (memory, entity) 无害（INSERT OR IGNORE）；
 * - [upsertEdge] 同 (from, to, relation) 主键冲突时更新 evidence_memory + updated_at。
 *
 * 实现者：core/src/jvmMain/.../entity/JdbcEntityStore.kt。
 */
interface EntityStore {

    /**
     * 取或建实体：先按 name 精确（大小写不敏感）、再按既有 aliases 精确匹配；
     * 未命中则新建（type ∈ person|project|concept|place|org，CHECK 白名单）。
     * @param aliases 新实体落库时并入的别名；命中既有实体时与既有别名取并集回写。
     * @return 命中/新建实体的 id，及是否为本次新建。
     */
    suspend fun getOrCreate(
        peerId: CorePeerId,
        name: String,
        type: String,
        aliases: List<String> = emptyList(),
        now: Long,
    ): EntityUpsertResult

    /** 记忆↔实体关联（memory_entities；role ∈ about|mentions|contradicts，幂等）。 */
    suspend fun linkMemory(memoryId: MemoryId, entityId: EntityId, role: String)

    /**
     * 关系边 upsert（entity_edges，主键 (from,to,relation)）。
     * @param evidenceMemory 佐证记忆 id（可空）。
     */
    suspend fun upsertEdge(
        from: EntityId,
        to: EntityId,
        relation: String,
        evidenceMemory: MemoryId?,
        now: Long,
    )

    /** 单实体读取。 */
    suspend fun getEntity(entityId: EntityId): EntityNode?

    /**
     * 邻接图：中心实体 + 直接邻居 + 全部相邻边（from/to 双向合并，按 updatedAt 降序）。
     * 实体不存在返回 null。
     */
    suspend fun neighbors(entityId: EntityId): NeighborGraph?

    /**
     * 实体列表/搜索（peer 内）：query 为空时全量（createdAt 升序），
     * 非空时按 name/aliases 包含匹配（LIKE，大小写不敏感）。
     */
    suspend fun findByName(peerId: CorePeerId, query: String): List<EntityNode>

    /** 一条记忆关联的全部实体（含 role）。 */
    suspend fun entitiesOfMemory(memoryId: MemoryId): List<EntityNode>

    /** 一个实体关联的全部记忆（含 role），按 memory_id 排序保证稳定输出。 */
    suspend fun memoriesOfEntity(entityId: EntityId): List<MemoryEntityLink>

    /** peer 内全部实体间的边（全图导出，updatedAt 降序）。 */
    suspend fun edgesOfPeer(peerId: CorePeerId): List<EntityEdge>
}

/** [EntityStore.getOrCreate] 返回值。 */
data class EntityUpsertResult(
    val entityId: EntityId,
    /** true = 本次新建；false = 复用既有实体。 */
    val created: Boolean,
)
