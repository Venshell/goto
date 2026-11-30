package com.goto.memory.entity

import com.goto.memory.model.EntityId
import com.goto.memory.model.MemoryId

/**
 * 关系网络查询结果模型（M2-CONTRACT 实现者 B / DESIGN.md §3.2 §5）。
 * 纯数据类（非 @Serializable：API 层手工 buildJsonObject 组装，与 ApiServer 现风格一致）。
 */

/** 实体节点（entities 表行）。 */
data class EntityNode(
    val id: EntityId,
    val peerId: String,
    val name: String,
    /** person|project|concept|place|org（§3.2 CHECK 白名单）。 */
    val type: String,
    /** 别名列表（aliases JSON 数组解析后展开）。 */
    val aliases: List<String>,
    val summary: String?,
    val createdAt: Long,
)

/** 实体关系边（entity_edges 表行）。 */
data class EntityEdge(
    val fromEntity: EntityId,
    val toEntity: EntityId,
    /** 自由文本关系名，如 "works_at" "likes"。 */
    val relation: String,
    /** 佐证记忆（可空；被引记忆删除后 ON DELETE SET NULL）。 */
    val evidenceMemory: MemoryId?,
    val updatedAt: Long,
)

/** 记忆-实体关联（memory_entities 表行）。 */
data class MemoryEntityLink(
    val memoryId: MemoryId,
    val entityId: EntityId,
    /** about|mentions|contradicts。 */
    val role: String?,
)

/**
 * 邻接图（GET /api/entities/{id}/neighbors 返回体）：
 * 中心实体 + 直接邻居节点 + 连接边（from/to 方向合并去重）。
 */
data class NeighborGraph(
    val center: EntityNode,
    val nodes: List<EntityNode>,
    val edges: List<EntityEdge>,
)
