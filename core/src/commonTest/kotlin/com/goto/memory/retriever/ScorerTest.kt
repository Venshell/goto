package com.goto.memory.retriever

import com.goto.memory.model.ScoreBreakdown
import kotlin.math.pow
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Scorer 公式数值断言（MEMORY-DESIGN §4 已知输入输出）。 */
class ScorerTest {

    private val scorer = Scorer()

    // ---- s_sem ----

    @Test
    fun semanticScore_clampMapping() {
        // cosdist=0 → 完全相似 → 1.0
        assertEquals(1.0f, scorer.semanticScore(0f), 1e-6f)
        // cosdist=1 → 0.0
        assertEquals(0.0f, scorer.semanticScore(1f), 1e-6f)
        // cosdist=0.3 → 0.7
        assertEquals(0.7f, scorer.semanticScore(0.3f), 1e-6f)
        // cosdist<0（异常输入）clamp 到 1；>2（极端）clamp 到 0
        assertEquals(1.0f, scorer.semanticScore(-0.5f), 1e-6f)
        assertEquals(0.0f, scorer.semanticScore(2.5f), 1e-6f)
        // 无向量证据 → 0
        assertEquals(0.0f, scorer.semanticScore(null), 1e-6f)
    }

    // ---- s_fts ----

    @Test
    fun ftsScore_absOverAbsPlusOne() {
        // bm25=-1 → |1|/(1+1)=0.5
        assertEquals(0.5f, scorer.ftsScore(-1f), 1e-6f)
        // bm25=0（命中但弱）→ 0
        assertEquals(0.0f, scorer.ftsScore(0f), 1e-6f)
        // bm25=-4 → 4/5=0.8
        assertEquals(0.8f, scorer.ftsScore(-4f), 1e-6f)
        // 大负值 → 逼近 1
        assertEquals(0.9f, scorer.ftsScore(-9f), 1e-3f)
        // 无命中 → 0
        assertEquals(0.0f, scorer.ftsScore(null), 1e-6f)
    }

    // ---- s_time ----

    @Test
    fun timeScore_halfLifeDecay() {
        val now = 1_000_000_000_000L
        // updated_at = now → s_time=1
        assertEquals(1.0f, scorer.timeScore(now, now), 1e-6f)
        // Δdays = half_life(30天) → 0.5
        val thirtyDaysMs = (30L * 86_400_000L)
        assertEquals(0.5f, scorer.timeScore(now - thirtyDaysMs, now), 1e-4f)
        // Δdays = 2×half_life → 0.25
        assertEquals(0.25f, scorer.timeScore(now - 2 * thirtyDaysMs, now), 1e-4f)
        // 未来时间戳（时钟偏移）不产生 >1 的分
        assertTrue(scorer.timeScore(now + 86_400_000L, now) <= 1.0f)
    }

    @Test
    fun timeScore_customHalfLife() {
        val s = Scorer(ScorerConfig(halfLifeDays = 10f))
        val now = 1_000_000_000_000L
        assertEquals(0.5f, s.timeScore(now - 10L * 86_400_000L, now), 1e-4f)
    }

    // ---- s_imp / breakdown / score ----

    @Test
    fun importanceScore_identityAndClamp() {
        assertEquals(0.8f, scorer.importanceScore(0.8f), 1e-6f)
        assertEquals(1.0f, scorer.importanceScore(1.5f), 1e-6f)
        assertEquals(0.0f, scorer.importanceScore(-0.2f), 1e-6f)
    }

    @Test
    fun breakdown_components() {
        val now = 1_000_000_000_000L
        val b = scorer.breakdown(
            cosineDistance = 0.25f,       // s_sem=0.75
            bm25 = -3f,                   // s_fts=0.75
            updatedAtMs = now - 86_400_000L, // 1 天 → 0.5^(1/30)
            importance = 0.9f,
            nowMs = now,
        )
        assertEquals(0.75f, b.semantic, 1e-6f)
        assertEquals(0.75f, b.fts, 1e-6f)
        val expectTime = 0.5.pow(1.0 / 30.0).toFloat()
        assertEquals(expectTime, b.time, 1e-4f)
        assertEquals(0.9f, b.importance, 1e-6f)
    }

    @Test
    fun score_defaultWeights_linearCombination() {
        val now = 1_000_000_000_000L
        val b = ScoreBreakdown(semantic = 1f, fts = 1f, time = 1f, importance = 1f)
        // 全 1 分量 × 默认权重 0.45+0.25+0.15+0.15 = 1.0
        assertEquals(1.0f, scorer.score(b), 1e-6f)

        // 逐项验证：s_sem=0.8, s_fts=0.4, s_time=0.6, s_imp=0.2
        val mixed = ScoreBreakdown(0.8f, 0.4f, 0.6f, 0.2f)
        val expected = 0.45f * 0.8f + 0.25f * 0.4f + 0.15f * 0.6f + 0.15f * 0.2f
        assertEquals(expected, scorer.score(mixed), 1e-5f)
    }

    @Test
    fun score_degradedWeights_normalization() {
        // §7.2 L1 降级：w_sem=0，其余 (0.25,0.15,0.15) 归一化 → 和为 1
        val cfg = ScorerConfig().withoutVector()
        assertEquals(0f, cfg.wSemantic, 1e-6f)
        assertEquals(0.4545454f, cfg.wFts, 1e-4f)        // 0.25/0.55
        assertEquals(0.2727272f, cfg.wTime, 1e-4f)       // 0.15/0.55
        assertEquals(0.2727272f, cfg.wImportance, 1e-4f)
        assertEquals(1.0f, cfg.wFts + cfg.wTime + cfg.wImportance, 1e-5f)

        // 全 1 分量、降级模式下总分仍为 1（归一化保证量纲不变）
        val b = ScoreBreakdown(semantic = 1f, fts = 1f, time = 1f, importance = 1f)
        assertEquals(1.0f, scorer.score(b, vectorAvailable = false), 1e-5f)

        // 语义分量在降级下不参与：s_sem=0 也得同样的分
        val bNoSem = ScoreBreakdown(semantic = 0f, fts = 1f, time = 1f, importance = 1f)
        assertEquals(scorer.score(b, vectorAvailable = false), scorer.score(bNoSem, vectorAvailable = false), 1e-5f)
    }

    @Test
    fun score_degradedWeights_zeroRest() {
        // 极端配置：其余权重全 0 → withoutVector 全 0，score 恒 0
        val s = Scorer(ScorerConfig(wSemantic = 1f, wFts = 0f, wTime = 0f, wImportance = 0f))
        val b = ScoreBreakdown(semantic = 0f, fts = 1f, time = 1f, importance = 1f)
        assertEquals(0f, s.score(b, vectorAvailable = false), 1e-6f)
    }
}
