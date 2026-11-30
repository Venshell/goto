package com.goto.memory.retriever

import co.touchlab.kermit.Logger
import com.goto.memory.llm.EmbeddingClient
import com.goto.memory.model.MemoryId
import com.goto.memory.model.RetrievalQuery
import com.goto.memory.model.RetrievedMemory
import com.goto.memory.model.ScoreBreakdown
import com.goto.memory.model.UsageRecord
import com.goto.memory.store.ports.MemoryStore
import com.goto.memory.store.ports.SearchIndexStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/**
 * 混合检索器（MEMORY-DESIGN §4；DESIGN.md §5 retrieve）。
 *
 * 直接依赖 S 已落地的 store/ports（MemoryStore / SearchIndexStore）：
 * - FTS 通道：SearchIndexStore.searchFts（实现内含 <3 字符 LIKE 回退与 bm25 归一
 *   `|x|/(|x|+1)` ∈ (0,1]，返回 rank 即 s_fts 分量）；
 * - 向量通道：SearchIndexStore.knn（cosine distance ∈ [0,2]）+ EmbeddingClient；
 *   vectorAvailable=false 或嵌入失败 → 本次查询 §7.2 L1 降级（w_sem=0 其余归一化）；
 * - 保底通道：MemoryStore.findHighImportance（§4：importance≥0.8 按 updated_at 降序，
 *   half_life 固定时与 s_time 排序等价，评分时仍按 s_time 复核）。
 *
 * 流程：三通道并集 → 去重同 id 取高分（多通道证据按分量合并）→ Scorer 线性加权
 * → 排序 top-n → 冲突对相邻扩展（mark_conflict 标注）→ 写 usage log
 * → 延迟更新 last_used_at/use_count（不阻塞返回）。
 *
 * 冲突共现（§4）：冲突对成对返回、相邻、组内按 updated_at 排序，不在评分层隐藏
 * 任何一方——矛盾呈现交给 ContextBuilder 带时间标注（§7 允许矛盾）。
 * 单通道失败记日志继续（FTS 是底线能力），写入失败永不影响检索结果。
 */
class HybridRetriever(
    private val store: MemoryStore,
    private val searchIndex: SearchIndexStore,
    private val embedding: EmbeddingClient?,
    private val conflictLookup: ConflictLookupPort?,
    private val scorer: Scorer = Scorer(),
    private val config: RetrieverConfig = RetrieverConfig(),
    /** 传入则 touchUsage 异步执行（生产形态：不阻塞返回）；null 则同步执行（测试形态）。 */
    private val scope: CoroutineScope? = null,
) {

    /** 检索可调参数（§4：K、保底阈值、候选量进 config.json）。 */
    data class RetrieverConfig(
        val vectorK: Int = 64,
        val ftsTop: Int = 64,
        val poolMinImportance: Float = 0.8f,
        val poolTop: Int = 10,
    )

    private val log = Logger.withTag("memory")

    /** 评分中间态：记忆 + tags + 分项 + 总分。 */
    private data class Scored(
        val memory: com.goto.memory.model.Memory,
        val tags: Set<String>,
        val breakdown: ScoreBreakdown,
        val score: Float,
    )

    /**
     * @param query 检索请求（§5.2 excludeSessionText 由 ContextBuilder 处理，此处不裁）。
     * @param usedIn memory_usage_log.used_in（injection|tool_query|inspection）。
     * @param sessionId 可选，召回归审计（idx_usage_session）。
     * @param nowMs 评分时间基准（生产默认当前时间；测试注入固定值）。
     */
    suspend fun retrieve(
        query: RetrievalQuery,
        usedIn: String,
        sessionId: String? = null,
        nowMs: Long = System.currentTimeMillis(),
    ): List<RetrievedMemory> {
        if (query.queryText.isBlank()) return emptyList()

        // ---- 三通道候选（并集）----
        val (vecHits, vectorAvailable) = vectorChannel(query.peerId, query.queryText, config.vectorK)
        val ftsHits = safe(emptyList()) {
            searchIndex.searchFts(query.peerId, query.queryText, query.kind, config.ftsTop)
        }
        val poolHits = safe(emptyList()) {
            store.findHighImportance(query.peerId, config.poolMinImportance, config.poolTop)
                .let { if (query.kind != null) it.filter { m -> m.kind == query.kind } else it }
        }

        // ---- 并集去重（同 id 取高分 = 多通道证据按分量合并，评分层统一比较）----
        val ids = LinkedHashSet<MemoryId>()
        ids.addAll(vecHits.map { it.memoryId })
        ids.addAll(ftsHits.map { it.memoryId })
        ids.addAll(poolHits.map { it.id })

        val memories = safe(emptyList()) { store.getMemories(ids) }
        val tagMap = safe(emptyMap()) { store.getTags(memories.map { it.id }) }
        val activeById = memories.filter { it.status == com.goto.memory.model.MemoryStatus.ACTIVE }
            .associateBy { it.id }
        val vecDistanceById = vecHits.associate { it.memoryId to it.distance }
        // S 端口已归一 bm25（rank ∈ (0,1] 即 s_fts）；无命中的 id 记 0
        val ftsRankById = ftsHits.associate { it.memoryId to it.rank }

        // ---- 评分（§4 公式；通道证据缺失分量记 0）----
        val scored = activeById.values.map { m ->
            val b = ScoreBreakdown(
                semantic = scorer.semanticScore(vecDistanceById[m.id]),
                fts = ftsRankById[m.id] ?: 0f,
                time = scorer.timeScore(m.updatedAt, nowMs),
                importance = scorer.importanceScore(m.importance),
            )
            Scored(m, tagMap[m.id] ?: emptySet(), b, scorer.score(b, vectorAvailable))
        }.sortedByDescending { it.score }

        val top = scored.take(query.topN.coerceAtLeast(1))

        // ---- 冲突对相邻扩展 ----
        val finalScored = expandConflictPairs(top, query.peerId, nowMs, vectorAvailable, vecDistanceById, ftsRankById)

        val result = finalScored.map {
            RetrievedMemory(memory = it.memory, score = it.score, breakdown = it.breakdown, tags = it.tags)
        }

        // ---- usage log（§4 后处理：写 memory_usage_log）----
        val records = result.map {
            UsageRecord(memoryId = it.memory.id, usedIn = usedIn, sessionId = sessionId?.let { s -> com.goto.memory.model.SessionId(s) }, score = it.score, ts = nowMs)
        }
        safe(Unit) { store.logUsage(records) }
        // 延迟更新 last_used_at/use_count（§4：不阻塞返回）
        val touchedIds = result.map { it.memory.id }
        val s = scope
        if (s != null) {
            s.launch { safe(Unit) { store.touchUsage(touchedIds, nowMs) } }
        } else {
            safe(Unit) { store.touchUsage(touchedIds, nowMs) }
        }

        return result
    }

    /**
     * 冲突对扩展：对 top 内每条记忆查 mark_conflict 冲突 id；冲突方（active 且未输出）
     * 插入锚点旁，输出组 = {锚点 + 冲突方} 按 updated_at 升序相邻呈现（§4）。
     * 冲突方不在候选池时单独取回评分（无向量/FTS 证据则对应分量为 0）。
     */
    private suspend fun expandConflictPairs(
        top: List<Scored>,
        peerId: com.goto.memory.model.CorePeerId,
        nowMs: Long,
        vectorAvailable: Boolean,
        vecDistanceById: Map<MemoryId, Float>,
        ftsRankById: Map<MemoryId, Float>,
    ): List<Scored> {
        val lookup = conflictLookup ?: return top
        if (top.isEmpty()) return top
        val byId = top.associateBy { it.memory.id }
        val emitted = HashSet<MemoryId>()
        val out = ArrayList<Scored>(top.size)
        for (item in top) {
            if (item.memory.id in emitted) continue
            val group = ArrayList<Scored>(2)
            group.add(item)
            emitted.add(item.memory.id)
            val conflictIds = safe(emptyList<String>()) { lookup.findConflictIds(item.memory.id.value) }
            for (cid in conflictIds) {
                val cidId = MemoryId(cid)
                if (cidId == item.memory.id || cidId in emitted) continue
                val partner = byId[cidId] ?: scoreStandalone(cidId, peerId, nowMs, vectorAvailable, vecDistanceById, ftsRankById)
                if (partner != null) {
                    group.add(partner)
                    emitted.add(cidId)
                }
            }
            // 组内按 updated_at 排序（§4：冲突对相邻、按 updated_at 排序）
            out.addAll(group.sortedBy { it.memory.updatedAt })
        }
        return out
    }

    /** 冲突方不在本轮候选池时：单独取回并按当前档位评分（无证据分量记 0）。 */
    private suspend fun scoreStandalone(
        id: MemoryId,
        peerId: com.goto.memory.model.CorePeerId,
        nowMs: Long,
        vectorAvailable: Boolean,
        vecDistanceById: Map<MemoryId, Float>,
        ftsRankById: Map<MemoryId, Float>,
    ): Scored? {
        val m = safe(emptyList()) { store.getMemories(listOf(id)) }.firstOrNull() ?: return null
        if (m.status != com.goto.memory.model.MemoryStatus.ACTIVE || m.peerId != peerId) return null
        val tags = safe(emptyMap()) { store.getTags(listOf(id)) }
        val b = ScoreBreakdown(
            semantic = scorer.semanticScore(vecDistanceById[id]),
            fts = ftsRankById[id] ?: 0f,
            time = scorer.timeScore(m.updatedAt, nowMs),
            importance = scorer.importanceScore(m.importance),
        )
        return Scored(m, tags[m.id] ?: emptySet(), b, scorer.score(b, vectorAvailable))
    }

    /**
     * 向量通道（§7.2 L0 判定）：vec 扩展可用 + embedding client 可配 + 嵌入成功 + knn 成功
     * → 命中与 vectorAvailable=true（按 L0 加权）；任一环节不可用/失败 → 空命中与 false
     * （本次查询按 L1 降级：w_sem=0 其余归一化）。
     */
    private suspend fun vectorChannel(
        peerId: com.goto.memory.model.CorePeerId,
        queryText: String,
        k: Int,
    ): Pair<List<SearchIndexStore.VecHit>, Boolean> {
        val emb = embedding ?: return emptyList<SearchIndexStore.VecHit>() to false
        if (!searchIndex.vectorAvailable) return emptyList<SearchIndexStore.VecHit>() to false
        val queryVector = safe(null as FloatArray?) { emb.embed(listOf(queryText)).firstOrNull() }
            ?: return emptyList<SearchIndexStore.VecHit>() to false
        val hits = safe(emptyList<SearchIndexStore.VecHit>()) { searchIndex.knn(peerId, queryVector, k) }
        return hits to true
    }

    /** 单通道/写入失败兜底：记日志返回默认值；协程取消照常传播。 */
    private suspend inline fun <T> safe(default: T, block: () -> T): T =
        try {
            block()
        } catch (e: kotlin.coroutines.cancellation.CancellationException) {
            throw e
        } catch (e: Exception) {
            log.w { "retriever channel failed: ${e.message}" }
            default
        }
}
