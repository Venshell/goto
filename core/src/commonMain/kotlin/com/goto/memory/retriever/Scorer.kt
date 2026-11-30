package com.goto.memory.retriever

import com.goto.memory.model.ScoreBreakdown
import kotlin.math.abs
import kotlin.math.pow

/** clamp 到 [0,1]。 */
private fun clamp01(v: Float): Float = v.coerceIn(0f, 1f)

/**
 * 评分权重与时间衰减配置（MEMORY-DESIGN §4：线性加权，权重/半衰期全部可配，经 config.json 热生效）。
 * 默认 w_sem=0.45 / w_fts=0.25 / w_time=0.15 / w_imp=0.15；half_life 默认 30 天。
 */
data class ScorerConfig(
    val wSemantic: Float = 0.45f,
    val wFts: Float = 0.25f,
    val wTime: Float = 0.15f,
    val wImportance: Float = 0.15f,
    val halfLifeDays: Float = 30f,
) {
    /**
     * §7.2 L1/L2 降级形态：w_sem=0，其余权重按原比例归一化（权重和保持 1）。
     * 剩余权重之和 ≤ 0 时返回全 0（此时 score 恒为 0）。
     */
    fun withoutVector(): ScorerConfig {
        val rest = wFts + wTime + wImportance
        if (rest <= 0f) return copy(wSemantic = 0f, wFts = 0f, wTime = 0f, wImportance = 0f)
        return copy(
            wSemantic = 0f,
            wFts = wFts / rest,
            wTime = wTime / rest,
            wImportance = wImportance / rest,
        )
    }

    /** 是否启用语义分量（用于区分 L0 / L1+L2 档位）。 */
    val vectorEnabled: Boolean get() = wSemantic > 0f
}

/**
 * 混合检索评分器（MEMORY-DESIGN §4 公式；选线性加权而非 RRF——逐项可解释，
 * 支撑 DESIGN.md §4 RetrievedMemory.scoreBreakdown 的「为什么这条排前」）。
 *
 * 分量公式：
 *   s_sem  = clamp(1 − distance_cosine, 0, 1)     # sqlite-vec cosine distance ∈ [0,2]
 *   s_fts  = |bm25| / (|bm25| + 1)                # FTS5 bm25 越负匹配越好，取绝对值单调映射到 (0,1]，无命中记 0
 *   s_time = 0.5 ^ (Δdays / half_life_days)       # Δdays = now − updated_at（内容新鲜度基准，非 created_at）
 *   s_imp  = importance                           # 落库时已归一 0~1
 *
 * 通道证据缺失时对应分量为 0（如仅 FTS 命中 → s_sem=0；保底通道 → s_sem=s_fts=0）。
 * 系统级无向量（§7.2 L1/L2 降级）时按 [withoutVector] 权重评分：w_sem=0 且其余归一化。
 */
class Scorer(private val config: ScorerConfig = ScorerConfig()) {

    /** s_sem；distance 为 null（无向量证据）时记 0。 */
    fun semanticScore(cosineDistance: Float?): Float =
        cosineDistance?.let { clamp01(1f - it) } ?: 0f

    /** s_fts；bm25 为 null（无命中）时记 0。 */
    fun ftsScore(bm25: Float?): Float =
        bm25?.let { val a = abs(it); a / (a + 1f) } ?: 0f

    /** s_time = 0.5^(Δdays/half_life)；Δdays 取非负。 */
    fun timeScore(updatedAtMs: Long, nowMs: Long): Float {
        val deltaDays = (nowMs - updatedAtMs).coerceAtLeast(0L).toDouble() / 86_400_000.0
        val halfLife = config.halfLifeDays.toDouble().coerceAtLeast(1e-9)
        return 0.5.pow(deltaDays / halfLife).toFloat()
    }

    /** s_imp = importance（clamp 到 0~1）。 */
    fun importanceScore(importance: Float): Float = clamp01(importance)

    /** 逐项分解（Inspector 展示用）。 */
    fun breakdown(
        cosineDistance: Float?,
        bm25: Float?,
        updatedAtMs: Long,
        importance: Float,
        nowMs: Long,
    ): ScoreBreakdown = ScoreBreakdown(
        semantic = semanticScore(cosineDistance),
        fts = ftsScore(bm25),
        time = timeScore(updatedAtMs, nowMs),
        importance = importanceScore(importance),
    )

    /**
     * 线性加权总分。
     * @param vectorAvailable 本次查询是否处于向量可用档位（§7.2 L0）；false = L1/L2 降级（w_sem=0 其余归一化）。
     */
    fun score(b: ScoreBreakdown, vectorAvailable: Boolean = true): Float {
        val cfg = if (vectorAvailable) config else config.withoutVector()
        val sem = if (vectorAvailable) b.semantic else 0f
        return cfg.wSemantic * sem + cfg.wFts * b.fts + cfg.wTime * b.time + cfg.wImportance * b.importance
    }

    /** 便捷入口：一次算出 breakdown 并加权。 */
    fun score(
        cosineDistance: Float?,
        bm25: Float?,
        updatedAtMs: Long,
        importance: Float,
        nowMs: Long,
        vectorAvailable: Boolean = true,
    ): Float = score(breakdown(cosineDistance, bm25, updatedAtMs, importance, nowMs), vectorAvailable)
}
