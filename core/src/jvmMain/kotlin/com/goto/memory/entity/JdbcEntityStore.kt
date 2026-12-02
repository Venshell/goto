package com.goto.memory.entity

import com.goto.memory.db.AppDatabase
import com.goto.memory.model.CorePeerId
import com.goto.memory.model.EntityId
import com.goto.memory.model.MemoryId
import com.goto.memory.model.newUlid
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray

/**
 * EntityStore JVM 实现（M2-CONTRACT 实现者 B）。
 *
 * 幂等语义：
 * - [getOrCreate]：事务内先按 name 精确（lower 归一）→ 再按 aliases 精确匹配既有实体，
 *   命中即复用 id 并回写别名并集；未命中 insertEntity（INSERT OR IGNORE 兜底）；
 * - [linkMemory]：INSERT OR IGNORE（PK memory_id+entity_id）；
 * - [upsertEdge]：ON CONFLICT DO UPDATE（evidence_memory + updated_at）。
 *
 * aliases 列为 JSON 数组文本（§3.2），解析宽容：非法 JSON/非数组按空处理，不抛异常。
 */
class JdbcEntityStore(private val db: AppDatabase) : EntityStore {

    private val json = Json { ignoreUnknownKeys = true }

    // ---------- 写入 ----------

    override suspend fun getOrCreate(
        peerId: CorePeerId,
        name: String,
        type: String,
        aliases: List<String>,
        now: Long,
    ): EntityUpsertResult = withContext(Dispatchers.IO) {
        val trimmedName = name.trim()
        require(trimmedName.isNotEmpty()) { "entity name must not be blank" }
        // §3.2 CHECK 白名单前置校验：insertEntity 是 INSERT OR IGNORE，
        // CHECK 违例会被静默忽略而非报错，必须在 port 层显式拒绝
        val normalizedType = type.trim().lowercase()
        require(normalizedType in EntityExtractor.ALLOWED_TYPES) { "illegal entity type: $type" }

        val cleanAliases = aliases.map { it.trim() }.filter { it.isNotEmpty() }
        val existing = findByNames(peerId, trimmedName, cleanAliases)
        if (existing != null) {
            // 复用：别名取并集回写（含本次传入的新别名；去重保序）
            val merged = (parseAliases(existing.aliases) + cleanAliases).distinct()
            if (merged != parseAliases(existing.aliases)) {
                db.entitiesQueries.entityUpdateAliases(
                    aliases = writeAliases(merged),
                    id = existing.id,
                )
            }
            EntityUpsertResult(entityId = EntityId(existing.id), created = false)
        } else {
            val id = EntityId.generate()
            db.entitiesQueries.insertEntity(
                id = id.value,
                peer_id = peerId.value,
                name = trimmedName,
                type = normalizedType,
                aliases = writeAliases(cleanAliases),
                summary = null,
                created_at = now,
            )
            EntityUpsertResult(entityId = id, created = true)
        }
    }

    override suspend fun linkMemory(memoryId: MemoryId, entityId: EntityId, role: String) =
        withContext(Dispatchers.IO) {
            db.memory_entitiesQueries.entityInsertMemoryEntity(
                memory_id = memoryId.value,
                entity_id = entityId.value,
                role = role,
            )
            Unit
        }

    override suspend fun upsertEdge(
        from: EntityId,
        to: EntityId,
        relation: String,
        evidenceMemory: MemoryId?,
        now: Long,
    ) = withContext(Dispatchers.IO) {
        db.entity_edgesQueries.entityUpsertEdge(
            from_entity = from.value,
            to_entity = to.value,
            relation = relation,
            evidence_memory = evidenceMemory?.value,
            updated_at = now,
        )
        Unit
    }

    // ---------- 读取 ----------

    override suspend fun getEntity(entityId: EntityId): EntityNode? = withContext(Dispatchers.IO) {
        db.entitiesQueries.selectEntity(entityId.value).executeAsOneOrNull()?.toNode()
    }

    override suspend fun neighbors(entityId: EntityId): NeighborGraph? = withContext(Dispatchers.IO) {
        val center = getEntity(entityId) ?: return@withContext null
        // from/to 双向取边并合并（同一物理边只在一侧出现，无需再去重）
        val edgesFrom = db.entity_edgesQueries.entitySelectEdgesFrom(entityId.value).executeAsList()
        val edgesTo = db.entity_edgesQueries.entitySelectEdgesTo(entityId.value).executeAsList()
        val edges = (edgesFrom + edgesTo)
            .map { it.toEdge() }
            .sortedByDescending { it.updatedAt }

        // 邻居节点批量读取（保持边序）
        val neighborIds = edges.map { if (it.fromEntity == entityId) it.toEntity else it.fromEntity }.distinct()
        val nodesById = neighborIds.mapNotNull { id ->
            db.entitiesQueries.selectEntity(id.value).executeAsOneOrNull()?.toNode()
        }.associateBy { it.id }

        NeighborGraph(
            center = center,
            nodes = nodesById.values.toList(),
            edges = edges,
        )
    }

    override suspend fun findByName(peerId: CorePeerId, query: String): List<EntityNode> =
        withContext(Dispatchers.IO) {
            val q = query.trim()
            val rows = if (q.isEmpty()) {
                db.entitiesQueries.entitySelectByPeer(peerId.value).executeAsList()
            } else {
                db.entitiesQueries.entitySelectByPeerQuery(peerId.value, q, q).executeAsList()
            }
            rows.map { it.toNode() }
        }

    override suspend fun entitiesOfMemory(memoryId: MemoryId): List<EntityNode> =
        withContext(Dispatchers.IO) {
            db.memory_entitiesQueries.entitySelectByMemory(memoryId.value).executeAsList()
                .map { row ->
                    // JOIN 行（entity_id, role, entities.*）→ EntityNode
                    EntityNode(
                        id = EntityId(row.entity_id),
                        peerId = row.peer_id,
                        name = row.name,
                        type = row.type,
                        aliases = parseAliases(row.aliases),
                        summary = row.summary,
                        createdAt = row.created_at,
                    )
                }
        }

    override suspend fun memoriesOfEntity(entityId: EntityId): List<MemoryEntityLink> =
        withContext(Dispatchers.IO) {
            db.memory_entitiesQueries.entitySelectByEntity(entityId.value).executeAsList()
                .map { MemoryEntityLink(MemoryId(it.memory_id), entityId, it.role) }
        }

    override suspend fun edgesOfPeer(peerId: CorePeerId): List<EntityEdge> =
        withContext(Dispatchers.IO) {
            db.entity_edgesQueries.entitySelectEdgesByPeer(peerId.value, peerId.value)
                .executeAsList()
                .map { it.toEdge() }
        }

    // ---------- 内部 ----------

    /**
     * 名称/别名命中查找：待匹配集 = [name] + [aliases]，逐一与既有实体的
     * name + aliases 精确比对（lower 归一，大小写不敏感）。
     * SQLDelight 别名表 LIKE 匹配不可靠（JSON 文本会误命中子串），故精确匹配在 Kotlin 侧完成。
     */
    private fun findByNames(peerId: CorePeerId, name: String, aliases: List<String>): com.goto.memory.db.Entities? {
        // 1) name 精确（SQL lower 归一，大小写不敏感）
        db.entitiesQueries.entitySelectByNameExact(peerId.value, name).executeAsOneOrNull()
            ?.let { return it }
        // 2) name/alias 与既有实体 name+aliases 精确比对：该 peer 全量后逐行解析（实体量级小，O(n) 可接受）
        val lookups = (listOf(name) + aliases).map { it.lowercase() }
        val rows = db.entitiesQueries.entitySelectByPeer(peerId.value).executeAsList()
        return rows.firstOrNull { row ->
            val rowNames = buildList {
                add(row.name.lowercase())
                addAll(parseAliases(row.aliases).map { a -> a.lowercase() })
            }
            lookups.any { it in rowNames }
        }
    }

    /** aliases JSON 数组 → List<String>；非法 JSON/非数组/含非字符串元素按空处理（宽容降级）。 */
    private fun parseAliases(raw: String?): List<String> =
        runCatching {
            when (val el = raw?.let { json.parseToJsonElement(it) }) {
                null, is JsonNull -> emptyList()
                is JsonArray -> el.mapNotNull { (it as? JsonPrimitive)?.takeIf { p -> p !is JsonNull }?.content }
                else -> emptyList()
            }
        }.getOrDefault(emptyList())

    /** List<String> → JSON 数组文本。 */
    private fun writeAliases(aliases: List<String>): String {
        if (aliases.isEmpty()) return "[]"
        return JsonArray(aliases.map { JsonPrimitive(it) }).toString()
    }

    private fun com.goto.memory.db.Entities.toNode() = EntityNode(
        id = EntityId(id),
        peerId = peer_id,
        name = name,
        type = type,
        aliases = parseAliases(aliases),
        summary = summary,
        createdAt = created_at,
    )

    private fun com.goto.memory.db.Entity_edges.toEdge() = EntityEdge(
        fromEntity = EntityId(from_entity),
        toEntity = EntityId(to_entity),
        relation = relation,
        evidenceMemory = evidence_memory?.let(::MemoryId),
        updatedAt = updated_at,
    )
}
