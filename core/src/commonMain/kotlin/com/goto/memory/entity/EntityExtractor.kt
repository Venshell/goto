package com.goto.memory.entity

import co.touchlab.kermit.Logger
import com.goto.memory.llm.ChatMessageDto
import com.goto.memory.llm.ChatRequest
import com.goto.memory.llm.LlmClient
import com.goto.memory.model.CorePeerId
import com.goto.memory.model.EntityId
import com.goto.memory.model.MemoryDraft
import com.goto.memory.model.MemoryId
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject

/**
 * 实体抽取（M2-CONTRACT 实现者 B；DESIGN.md §3.2 关系网络）：
 * 从 [MemoryDraft.content] 用 LLM 识别实体（name/type/aliases）与实体间关系，
 * 与 entities 表既有实体做名称/别名**精确匹配（大小写不敏感）**——命中即复用 id 不新建，
 * 由 [EntityStore.getOrCreate] 承担；随后 linkMemory(role=about) + upsertEdge 落库。
 *
 * 可开关：构造参数 llm 传 null 则整个抽取跳过（返回空表，不抛异常）——
 * 集成点在 ConsolidationStage 落库后（M2 先独立可测，开关由宿主配置决定）。
 *
 * LLM 输出契约（宽容解析：接受 ```json 围栏；实体类型白名单外/缺 name 的条目丢弃，宁缺勿猜）：
 * ```json
 * {"entities":[{"name":"张三","type":"person","aliases":["老张"]}],
 *  "relations":[{"from":"张三","to":"goto","relation":"works_on"}]}
 * ```
 */
class EntityExtractor(
    private val store: EntityStore,
    /** null = 关闭实体抽取（§可开关）。 */
    private val llm: LlmClient?,
    private val model: String,
    private val temperature: Double? = 0.0,
    private val maxTokens: Int? = 2_048,
) {

    private val logger = Logger.withTag("entity")
    private val json = Json { ignoreUnknownKeys = true }

    /**
     * 抽取 + 匹配 + 落库。返回本次记忆关联上的实体 id（按 LLM 输出顺序；失败/关闭返回空表）。
     * 单条实体或关系解析失败只跳过该条，不中断整体（块级降级，与 PromptRunner 同策略）。
     */
    suspend fun extractAndLink(
        draft: MemoryDraft,
        peerId: CorePeerId,
        memoryId: MemoryId,
        now: Long,
    ): List<EntityId> {
        if (llm == null) return emptyList() // 可开关：未配置 LLM 时整个抽取跳过
        val content = draft.content.trim()
        if (content.isEmpty()) return emptyList()

        val parsed = runCatching { callLlm(content) }.getOrElse { e ->
            logger.w { "entity extract LLM failed for $memoryId: ${e.message}" }
            return emptyList()
        }

        // 1) 实体 getOrCreate（精确匹配复用 / 未命中新建），建 name→id 映射（含别名→id）
        val idsByName = LinkedHashMap<String, EntityId>() // key 全小写
        val linkedIds = LinkedHashSet<EntityId>()
        for (e in parsed.entities) {
            val type = e.type.trim().lowercase()
            if (type !in ALLOWED_TYPES || e.name.isBlank()) continue // 宁缺勿猜：白名单外丢弃
            val result = runCatching {
                store.getOrCreate(peerId, e.name, type, e.aliases, now)
            }.getOrElse { ex ->
                logger.w { "entity getOrCreate failed (${e.name}): ${ex.message}" }
                null
            }
            if (result == null) continue
            idsByName[e.name.trim().lowercase()] = result.entityId
            e.aliases.forEach { a -> idsByName[a.trim().lowercase()] = result.entityId }
            runCatching { store.linkMemory(memoryId, result.entityId, ROLE_ABOUT) }
                .onFailure { ex -> logger.w { "linkMemory failed: ${ex.message}" } }
            linkedIds.add(result.entityId)
        }

        // 2) 关系边：from/to 必须是本次识别到的实体（避免悬空边）
        for (r in parsed.relations) {
            val from = idsByName[r.from.trim().lowercase()] ?: continue
            val to = idsByName[r.to.trim().lowercase()] ?: continue
            val relation = r.relation.trim()
            if (relation.isEmpty() || from == to) continue
            runCatching { store.upsertEdge(from, to, relation, memoryId, now) }
                .onFailure { ex -> logger.w { "upsertEdge failed ($relation): ${ex.message}" } }
        }
        return linkedIds.toList()
    }

    // ---------- LLM ----------

    private suspend fun callLlm(content: String): ParsedExtraction {
        val prompt = buildPrompt(content)
        val resp = llm!!.chat(
            ChatRequest(
                model = model,
                messages = listOf(ChatMessageDto(role = "user", content = prompt)),
                temperature = temperature,
                maxTokens = maxTokens,
                responseFormatJson = true,
            ),
        )
        val text = resp.content ?: return ParsedExtraction(emptyList(), emptyList())
        return parse(text)
    }

    internal fun buildPrompt(content: String): String = """
从下面的记忆内容中识别人物、项目、概念、地点、组织等实体，以及实体之间的关系。

要求：
1. type 只能取：person | project | concept | place | org
2. aliases 是该实体的别名/简称列表，没有就给空数组
3. 只提取明确出现的实体，不要猜测或补充未提及的内容
4. relations 的 from/to 必须是 entities 中出现的 name 原文
5. 用 JSON 输出：{"entities":[{"name":"...","type":"...","aliases":["..."]}],"relations":[{"from":"...","to":"...","relation":"..."}]}

记忆内容：
$content
""".trim()

    /** 宽容解析：剥围栏 → 解析对象 → 逐条提取（坏条目跳过）。 */
    internal fun parse(text: String): ParsedExtraction {
        val trimmed = text.trim()
            .removePrefix("```json").removePrefix("```")
            .removeSuffix("```").trim()
        val obj = runCatching { json.parseToJsonElement(trimmed).jsonObject }
            .getOrElse { return ParsedExtraction(emptyList(), emptyList()) }

        val entities = obj["entities"]?.let { parseEntities(it) } ?: emptyList()
        val relations = obj["relations"]?.let { parseRelations(it) } ?: emptyList()
        return ParsedExtraction(entities, relations)
    }

    private fun parseEntities(el: kotlinx.serialization.json.JsonElement): List<RawEntity> {
        val arr = el as? JsonArray ?: return emptyList()
        return arr.mapNotNull { item ->
            val o = item as? JsonObject ?: return@mapNotNull null
            val name = (o["name"] as? JsonPrimitive)?.takeIf { it !is JsonNull }?.content?.trim()
                ?: return@mapNotNull null
            val type = (o["type"] as? JsonPrimitive)?.takeIf { it !is JsonNull }?.content ?: ""
            val aliases = (o["aliases"] as? JsonArray)
                ?.mapNotNull { (it as? JsonPrimitive)?.takeIf { p -> p !is JsonNull }?.content?.trim() }
                ?.filter { it.isNotEmpty() }
                ?: emptyList()
            RawEntity(name = name, type = type, aliases = aliases)
        }
    }

    private fun parseRelations(el: kotlinx.serialization.json.JsonElement): List<RawRelation> {
        val arr = el as? JsonArray ?: return emptyList()
        return arr.mapNotNull { item ->
            val o = item as? JsonObject ?: return@mapNotNull null
            fun field(key: String): String =
                (o[key] as? JsonPrimitive)?.takeIf { it !is JsonNull }?.content ?: ""
            val from = field("from").trim()
            val to = field("to").trim()
            val relation = field("relation").trim()
            if (from.isEmpty() || to.isEmpty() || relation.isEmpty()) null
            else RawRelation(from, to, relation)
        }
    }

    /** LLM 原始条目（未校验）。 */
    internal data class RawEntity(val name: String, val type: String, val aliases: List<String>)
    internal data class RawRelation(val from: String, val to: String, val relation: String)
    internal data class ParsedExtraction(val entities: List<RawEntity>, val relations: List<RawRelation>)

    companion object {
        const val ROLE_ABOUT = "about"
        /** §3.2 CHECK 白名单。 */
        val ALLOWED_TYPES = setOf("person", "project", "concept", "place", "org")
    }
}
