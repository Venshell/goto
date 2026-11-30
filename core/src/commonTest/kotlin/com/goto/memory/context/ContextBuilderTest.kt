package com.goto.memory.context

import com.goto.memory.model.Confidence
import com.goto.memory.model.CorePeerId
import com.goto.memory.model.Memory
import com.goto.memory.model.MemoryId
import com.goto.memory.model.MemoryKind
import com.goto.memory.model.MemoryStatus
import com.goto.memory.model.RetrievedMemory
import com.goto.memory.model.ScoreBreakdown
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** ContextBuilder 分层渲染/冲突相邻/预算裁剪/空层处理（MEMORY-DESIGN §5）。 */
class ContextBuilderTest {

    private val peer = CorePeerId("peer-1")
    private val now = 1_764_000_000_000L   // 2026-01 附近，固定日期基准

    private val builder = ContextBuilder()

    private fun retrieved(
        id: String,
        content: String,
        confidence: Confidence,
        kind: MemoryKind,
        updatedAt: Long = now,
        score: Float = 1f,
        importance: Float = 0.5f,
    ): RetrievedMemory = RetrievedMemory(
        memory = Memory(
            id = MemoryId(id),
            peerId = peer,
            kind = kind,
            content = content,
            confidence = confidence,
            status = MemoryStatus.ACTIVE,
            importance = importance,
            createdAt = updatedAt,
            updatedAt = updatedAt,
            lastUsedAt = null,
            useCount = 0,
            supersededBy = null,
            sourceSession = null,
            embeddedAt = null,
        ),
        score = score,
        breakdown = ScoreBreakdown(0f, 0f, 0f, 0f),
        tags = emptySet(),
    )

    // ---- 三层渲染 ----

    @Test
    fun threeLayers_renderedWithCorrectMapping() {
        val result = builder.build(
            memories = listOf(
                retrieved("F1", "用户对花生严重过敏", Confidence.USER_STATED, MemoryKind.SEMANTIC, updatedAt = ts(2026, 5, 12)),
                retrieved("V1", "用户认为远程办公更高效", Confidence.USER_STATED, MemoryKind.USER_MODEL, updatedAt = ts(2026, 6, 1)),
                retrieved("I1", "用户偏好深夜工作", Confidence.INFERRED, MemoryKind.SEMANTIC, updatedAt = ts(2026, 6, 2)),
            ),
            sourceCounts = mapOf("I1" to 2),
        )
        assertNotNull(result)
        assertTrue(result.contains("【长期记忆（自动检索）】"))
        assertTrue(result.contains("【/长期记忆】"))
        assertTrue(result.contains("— 确定事实（用户明确表达过）—"))
        assertTrue(result.contains("— 历史观点（用户观点及其演变，演变过程保留）—"))
        assertTrue(result.contains("— 模型推断（系统推断，非用户原话，仅供参考）—"))
        // 事实层带日期
        assertTrue(result.contains("(2026-05-12) 用户对花生严重过敏"))
        // 观点层无版本链 → 单时间戳（月精度）
        assertTrue(result.contains("(2026-06) 用户认为远程办公更高效"))
        // 推断层带依据条数
        assertTrue(result.contains("(推断于 2026-06，依据 2 条来源) 用户偏好深夜工作"))
        // 层序：事实 → 观点 → 推断
        val iFacts = result.indexOf("确定事实")
        val iViews = result.indexOf("历史观点")
        val iInferred = result.indexOf("模型推断")
        assertTrue(iFacts < iViews && iViews < iInferred)
    }

    @Test
    fun viewLayer_versionChainArrow() {
        val result = builder.build(
            memories = listOf(
                retrieved("V1", "认为 Kotlin 适合长期项目", Confidence.USER_STATED, MemoryKind.USER_MODEL, updatedAt = ts(2026, 1, 10)),
            ),
            versionChains = mapOf("V1" to listOf(ts(2025, 3, 5))),
        )
        assertNotNull(result)
        // (旧时间 → 新时间) 箭头标注（§5.2 版本链）
        assertTrue(result.contains("(2025-03 → 2026-01) 认为 Kotlin 适合长期项目"))
    }

    @Test
    fun inferredLayer_requiresSourceCount() {
        val result = builder.build(
            memories = listOf(
                retrieved("I1", "用户偏好深夜工作", Confidence.SYNTHESIZED, MemoryKind.SEMANTIC, updatedAt = ts(2026, 6, 2)),
            ),
        )
        assertNotNull(result)
        // 未提供 sourceCounts → 依据 1 条（保守缺省，不虚报）
        assertTrue(result.contains("依据 1 条来源"))
    }

    // ---- 会话去重 ----

    @Test
    fun sessionDedup_skipsMemoryAlreadyInSessionText() {
        val result = builder.build(
            memories = listOf(
                retrieved("F1", "用户对花生严重过敏", Confidence.USER_STATED, MemoryKind.SEMANTIC),
                retrieved("F2", "用户正在准备马拉松", Confidence.USER_STATED, MemoryKind.SEMANTIC),
            ),
            sessionText = "刚才聊到：用户对花生严重过敏，所以别点花生酱。",
        )
        assertNotNull(result)
        assertTrue(result.contains("马拉松"))
        assertFalse(result.contains("(2026-01) 用户对花生严重过敏"))
    }

    // ---- 冲突相邻 ----

    @Test
    fun conflictPair_adjacentWithinLayer() {
        val old = retrieved("C1", "认为远程办公低效", Confidence.USER_STATED, MemoryKind.USER_MODEL, updatedAt = ts(2025, 3, 1), score = 0.9f)
        val new = retrieved("C2", "认为远程办公高效", Confidence.USER_STATED, MemoryKind.USER_MODEL, updatedAt = ts(2026, 1, 1), score = 0.8f)
        val result = builder.build(
            memories = listOf(old, new),
            conflictIds = mapOf("C1" to listOf("C2"), "C2" to listOf("C1")),
        )
        assertNotNull(result)
        val i1 = result.indexOf("远程办公低效")
        val i2 = result.indexOf("远程办公高效")
        // 冲突对相邻；组内按 updated_at 升序（旧前新后）
        assertTrue(i1 >= 0 && i2 >= 0)
        assertTrue(i1 < i2)
        // 各自带时间戳（不做仲裁、不隐藏任何一方）
        assertTrue(result.contains("(2025-03) 认为远程办公低效"))
        assertTrue(result.contains("(2026-01) 认为远程办公高效"))
    }

    // ---- 空层处理 ----

    @Test
    fun emptyLayers_noTitleRendered() {
        // 只有推断内容 → 只渲染推断层标题
        val result = builder.build(
            memories = listOf(
                retrieved("I1", "用户偏好深夜工作", Confidence.INFERRED, MemoryKind.SEMANTIC),
            ),
        )
        assertNotNull(result)
        assertFalse(result.contains("确定事实"))
        assertFalse(result.contains("历史观点"))
        assertTrue(result.contains("模型推断"))
    }

    @Test
    fun allEmpty_returnsNull() {
        assertNull(builder.build(emptyList()))
        // 全部被会话去重过滤
        assertNull(
            builder.build(
                memories = listOf(retrieved("F1", "用户对花生严重过敏", Confidence.USER_STATED, MemoryKind.SEMANTIC)),
                sessionText = "用户对花生严重过敏",
            ),
        )
    }

    // ---- 预算裁剪 ----

    @Test
    fun budgetTrim_inferredFirst_lowScoreFirst() {
        // 总预算 320：层预算 45/35/20 分配后可容纳事实 5 条 + 推断最高分 1 条；
        // 推断层 fitBlocks 只放得下 1 条且选中的是最高分 I5（低分 I1 被层内预算裁掉）。
        fun longFact(n: Int) = "事实内容第 $n 条很长很长很长很长很长很长很长很长"
        fun longInferred(n: Int) = "推断内容第 $n 条也很长很长很长很长很长很长"
        val facts = (1..10).map {
            retrieved("F$it", longFact(it), Confidence.USER_STATED, MemoryKind.SEMANTIC, score = it / 10f)
        }
        val inferred = (1..5).map {
            retrieved("I$it", longInferred(it), Confidence.INFERRED, MemoryKind.SEMANTIC, score = it / 10f)
        }
        val small = ContextBuilder(config = ContextBuilder.Config(totalBudget = 320))
        val result = small.build(memories = facts + inferred, contextWindowTokens = 8192)
        assertNotNull(result)
        val est = TokenEstimator()
        assertTrue(est.estimate(result) <= 320)
        // 推断层只保留最高分 I5；低分推断（I1）被裁
        assertTrue(result.contains(longInferred(5)))
        assertFalse(result.contains(longInferred(1)))
        // 事实层保留高分（F10），低分（F1）被裁
        assertTrue(result.contains(longFact(10)))
        assertFalse(result.contains(longFact(1)))
    }

    @Test
    fun budgetTrim_window20PercentCap() {
        // 窗口很小：min(1200, 20%×窗口) 生效
        val facts = (1..10).map {
            retrieved("F$it", "事实条目内容填充填充填充填充填充填充", Confidence.USER_STATED, MemoryKind.SEMANTIC)
        }
        val result = builder.build(memories = facts, contextWindowTokens = 1000)   // 20% = 200
        assertNotNull(result)
        assertTrue(TokenEstimator().estimate(result) <= 200)
    }

    @Test
    fun longItem_compressedUnder120Tokens() {
        // 单条 >120 token：超长压要点（只删不增）
        val longContent = buildString {
            append("用户长期项目背景：")
            repeat(30) { n -> append("这是第 $n 个里程碑，涉及很多细节描述，需要压缩成要点。") }
        }
        val result = builder.build(
            memories = listOf(retrieved("F1", longContent, Confidence.USER_STATED, MemoryKind.SEMANTIC)),
        )
        assertNotNull(result)
        // 每行 ≤120 token：取第一条内容行验证
        val line = result.lineSequence().firstOrNull { it.startsWith("(") }
        assertNotNull(line)
        assertTrue(TokenEstimator().estimate(line) <= 120)
        // 压缩不虚构：时间戳前缀保留
        assertTrue(line.startsWith("("))
    }

    // ---- 工具 ----

    /** 便捷：从年月日构造 UTC 毫秒（与 ContextBuilder.formatDate 的 civil 算法对齐）。 */
    private fun ts(year: Int, month: Int, day: Int, hour: Int = 12): Long {
        // days-from-civil（Howard Hinnant 逆算法）
        val y = if (month <= 2) year - 1 else year
        val era = (if (y >= 0) y else y - 399) / 400
        val yoe = y - era * 400
        val mp = if (month > 2) month - 3 else month + 9
        val doy = (153 * mp + 2) / 5 + day - 1
        val doe = yoe * 365 + yoe / 4 - yoe / 100 + doy
        val days = era * 146_097L + doe - 719_468
        return days * 86_400_000L + hour * 3_600_000L
    }
}
