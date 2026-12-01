package com.goto.memory.context

import com.goto.memory.model.Confidence
import com.goto.memory.model.MemoryKind
import com.goto.memory.model.RetrievedMemory

/**
 * 分层注入格式（MEMORY-DESIGN §5；DESIGN.md §7「推断≠事实」「允许矛盾」）。
 *
 * 职责单一：把 RetrievedMemory 列表渲染为注入 system prompt 末尾的独立文本块。
 * 不含人格与语气（Q9）；不含 compact 摘要（Q11）。
 *
 * 三层与 confidence 映射（§5.2）：
 *   确定事实 ← user_stated 的事实类（非 user_model）；
 *   历史观点 ← user_stated 的观点类（user_model，带版本链箭头「(旧时间 → 新时间)」，
 *              版本链时间由调用方经 versionChains 传入，数据来自 memory_versions）；
 *   模型推断 ← inferred + synthesized（必须带依据条数，条数经 sourceCounts 传入）。
 * 冲突记忆对（mark_conflict 标注，retriever 已成对返回）在所属层内相邻呈现，
 * 各自带时间戳，不做仲裁（§7 允许矛盾）。
 * 每条 ≤ 120 token，超长压要点（只删不增）。与当前会话文本去重（包含度检查）。
 * 空层不渲染标题；全部为空则整块不注入（返回 null）。
 *
 * Token 预算（§5.3）：总预算 min(1200, 上下文窗口 20%)；
 * 层分配 45/35/20，10% 层间余量给标题与说明行；
 * 层内按 §4 score 降序保留；超预算裁剪顺序：模型推断（低 score 先）→ 历史观点 → 确定事实。
 */
class ContextBuilder(
    private val estimator: TokenEstimator = TokenEstimator(),
    private val config: Config = Config(),
) {

    /** §5.3 预算参数（可配）。 */
    data class Config(
        /** 总预算基准 token 数。 */
        val totalBudget: Int = 1200,
        /** 总预算不得超过上下文窗口的该百分比。 */
        val windowRatioPercent: Int = 20,
        /** 确定事实层预算占比（%）。 */
        val factsPercent: Int = 45,
        /** 历史观点层预算占比（%）。 */
        val viewsPercent: Int = 35,
        /** 模型推断层预算占比（%）。 */
        val inferredPercent: Int = 20,
        /** 层间余量占比（%）：标题与说明行。 */
        val marginPercent: Int = 10,
        /** 单条记忆 token 上限，超长压要点（只删不增）。 */
        val maxItemTokens: Int = 120,
    )

    /** 渲染中间态。 */
    private data class Rendered(val item: RetrievedMemory, val line: String, val tokens: Int)

    /**
     * 渲染记忆注入块。
     * @param memories 检索结果（§4 score 降序；冲突对已由 retriever 相邻返回）。
     * @param sessionText 当前会话文本：内容是其子串的记忆跳过（§5.2 会话去重）。
     * @param contextWindowTokens 当前模型上下文窗口（总预算取 min(1200, 窗口20%)）。
     * @param versionChains 记忆 id → 该记忆历史版本的 updated_at 升序列表（memory_versions）。
     * @param conflictIds 记忆 id → mark_conflict 冲突记忆 id 列表（双向）。
     * @param sourceCounts 记忆 id → 来源消息条数（memory_sources；推断层展示「依据 N 条来源」，
     *        未提供时按 1 处理——RetrievedMemory 不携带 sources，调用方须补齐）。
     * @return 注入文本块；无可渲染内容时返回 null（整块不注入）。
     */
    fun build(
        memories: List<RetrievedMemory>,
        sessionText: String? = null,
        contextWindowTokens: Int = 8192,
        versionChains: Map<String, List<Long>> = emptyMap(),
        conflictIds: Map<String, List<String>> = emptyMap(),
        sourceCounts: Map<String, Int> = emptyMap(),
    ): String? {
        if (memories.isEmpty()) return null

        // ---- 会话去重（§5.2：内容已出现在最近会话消息中的记忆跳过）----
        val deduped = memories.filter { m ->
            val text = m.memory.content.trim()
            text.isNotEmpty() && (sessionText == null || !sessionText.contains(text))
        }
        if (deduped.isEmpty()) return null

        // ---- 分层（§5.2 confidence/kind 映射）----
        val facts = ArrayList<RetrievedMemory>()
        val views = ArrayList<RetrievedMemory>()
        val inferred = ArrayList<RetrievedMemory>()
        for (m in deduped) {
            when (m.memory.confidence) {
                Confidence.USER_STATED -> if (m.memory.kind == MemoryKind.USER_MODEL) views.add(m) else facts.add(m)
                Confidence.INFERRED, Confidence.SYNTHESIZED -> inferred.add(m)
            }
        }
        if (facts.isEmpty() && views.isEmpty() && inferred.isEmpty()) return null

        // ---- 渲染每条（含超长压缩，只删不增）----
        fun renderAll(layer: List<RetrievedMemory>): List<Rendered> =
            layer.sortedByDescending { it.score }
                .map { m ->
                    val line = renderItem(m, versionChains, sourceCounts)
                    Rendered(m, line, estimator.estimate(line))
                }

        val factItems = renderAll(facts)
        val viewItems = renderAll(views)
        val inferredItems = renderAll(inferred)

        // ---- 冲突对组块：保证层内相邻（组内按 updated_at 升序，§4）----
        val factBlocks = pairBlocks(factItems, conflictIds)
        val viewBlocks = pairBlocks(viewItems, conflictIds)
        val inferredBlocks = pairBlocks(inferredItems, conflictIds)

        // ---- 预算分配（§5.3：45/35/20，层标题与说明行走 10% 余量）----
        val totalBudget = minOf(config.totalBudget, contextWindowTokens / 100 * config.windowRatioPercent)
        val factsBudget = totalBudget * config.factsPercent / 100
        val viewsBudget = totalBudget * config.viewsPercent / 100
        val inferredBudget = totalBudget * config.inferredPercent / 100

        var fOut = fitBlocks(factBlocks, factsBudget)
        var vOut = fitBlocks(viewBlocks, viewsBudget)
        var iOut = fitBlocks(inferredBlocks, inferredBudget)

        // ---- 组装（空层不渲染标题；层名去机制化，避免模型复述「记忆/推断」等词）----
        fun assemble(f: List<List<Rendered>>, v: List<List<Rendered>>, i: List<List<Rendered>>): String? {
            if (f.isEmpty() && v.isEmpty() && i.isEmpty()) return null
            val sb = StringBuilder()
            sb.append(HEADER).append('\n')
            if (f.isNotEmpty()) {
                sb.append("· 明确知道的事实：").append('\n')
                f.forEach { block -> block.forEach { sb.append(it.line).append('\n') } }
            }
            if (v.isNotEmpty()) {
                sb.append("· 用户以前的想法（含变化过程）：").append('\n')
                v.forEach { block -> block.forEach { sb.append(it.line).append('\n') } }
            }
            if (i.isNotEmpty()) {
                sb.append("· 你的推测（不一定是真的，别当事实说）：").append('\n')
                i.forEach { block -> block.forEach { sb.append(it.line).append('\n') } }
            }
            sb.append(FOOTER)
            return sb.toString()
        }

        // ---- 全局预算校验：直接度量渲染后的真实文本（含标题/换行等全部固定开销），
        //      超预算按裁剪顺序逐块降级：推断（低 score 先）→ 观点 → 事实 ----
        var text = assemble(fOut, vOut, iOut) ?: return null
        while (estimator.estimate(text) > totalBudget) {
            when {
                iOut.isNotEmpty() -> iOut = iOut.dropLast(1)
                vOut.isNotEmpty() -> vOut = vOut.dropLast(1)
                fOut.isNotEmpty() -> fOut = fOut.dropLast(1)
                else -> return null   // 只剩标题仍超预算：整块不注入
            }
            text = assemble(fOut, vOut, iOut) ?: return null
        }
        return text
    }

    // ---- 内部 ----

    /**
     * 冲突对组块：score 降序序列中，若某条的冲突方也在本层且未被组走，
     * 两者组为一个相邻块（块内按 updated_at 升序，§4「相邻、按 updated_at 排序」）。
     * 冲突对跨越两层时无法相邻（层由 confidence 决定），保持各自层位——见最终回复偏差说明。
     */
    private fun pairBlocks(items: List<Rendered>, conflictIds: Map<String, List<String>>): List<List<Rendered>> {
        val blocks = ArrayList<List<Rendered>>()
        val used = HashSet<String>()
        val byId = items.associateBy { it.item.memory.id.value }
        for (r in items) {
            val id = r.item.memory.id.value
            if (id in used) continue
            val partnerId = conflictIds[id]?.firstOrNull { p ->
                p != id && p !in used && byId.containsKey(p)
            }
            if (partnerId != null) {
                val partner = byId.getValue(partnerId)
                blocks.add(listOf(r, partner).sortedBy { it.item.memory.updatedAt })
                used.add(id); used.add(partnerId)
            } else {
                blocks.add(listOf(r))
                used.add(id)
            }
        }
        return blocks
    }

    /** 层内按预算保留块：块序即 score 降序，超预算从尾部丢（低 score 先）；至少保留首块。 */
    private fun fitBlocks(blocks: List<List<Rendered>>, budgetTokens: Int): List<List<Rendered>> {
        var used = 0
        val out = ArrayList<List<Rendered>>()
        for (block in blocks) {
            val t = block.sumOf { it.tokens }
            if (used + t > budgetTokens && out.isNotEmpty()) break
            used += t
            out.add(block)
        }
        return out
    }

    /**
     * 单条渲染（§5.1 模板）：
     * - 事实：`(yyyy-MM-dd) 内容`；
     * - 观点：有版本链 `(yyyy-MM → yyyy-MM) 内容`，无链 `(yyyy-MM) 内容`；
     * - 推断：`(推断于 yyyy-MM，依据 N 条来源) 内容`。
     * 超 120 token 压要点（只删不增）。
     */
    private fun renderItem(m: RetrievedMemory, versionChains: Map<String, List<Long>>, sourceCounts: Map<String, Int>): String {
        val mem = m.memory
        val line = when {
            mem.confidence == Confidence.USER_STATED && mem.kind == MemoryKind.USER_MODEL -> {
                val chainOldest = versionChains[mem.id.value]
                    ?.filter { it < mem.updatedAt }?.minOrNull()
                if (chainOldest != null) {
                    "(${formatDate(chainOldest, false)} → ${formatDate(mem.updatedAt, false)}) ${mem.content}"
                } else {
                    "(${formatDate(mem.updatedAt, false)}) ${mem.content}"
                }
            }
            mem.confidence == Confidence.INFERRED || mem.confidence == Confidence.SYNTHESIZED -> {
                val n = (sourceCounts[mem.id.value] ?: 1).coerceAtLeast(1)
                "(推断于 ${formatDate(mem.updatedAt, false)}，依据 $n 条来源) ${mem.content}"
            }
            else -> "(${formatDate(mem.updatedAt, true)}) ${mem.content}"
        }
        return compressIfLong(line)
    }

    /** 压要点（只删不增）：超限先按句切分从尾部丢句；仍超则按 token 预算截断加省略号。 */
    private fun compressIfLong(line: String): String {
        if (estimator.estimate(line) <= config.maxItemTokens) return line
        // 剥离时间戳/依据前缀（首个 (…) 或 （…）），正文切句
        val prefixMatch = Regex("^[（(][^）)]*[）)]\\s*").find(line)
        val prefix = prefixMatch?.value ?: ""
        val body = line.substring(prefix.length)
        val sentences = body.split('。', '；', ';', '.').map { it.trim() }.filter { it.isNotEmpty() }
        if (sentences.isEmpty()) return truncateWithEllipsis(line)
        val kept = sentences.toMutableList()
        var text = prefix + kept.joinToString("；")
        while (estimator.estimate(text) > config.maxItemTokens && kept.size > 1) {
            kept.removeAt(kept.size - 1)
            text = prefix + kept.joinToString("；")
        }
        return if (estimator.estimate(text) > config.maxItemTokens) truncateWithEllipsis(text) else text
    }

    /** 硬截断（只删不增）：截到预算内后加省略号（省略号计入预算）。 */
    private fun truncateWithEllipsis(text: String): String {
        val target = config.maxItemTokens - 1   // 省略号占 1 token
        if (target <= 0) return ""
        var len = text.length
        while (len > 0 && estimator.estimate(text.substring(0, len)) > target) {
            len -= maxOf(1, len / 10)
        }
        return if (len <= 0) "" else text.substring(0, len).trimEnd() + "…"
    }

    /**
     * 头部说明（§5.1 模板的内化改写）。
     *
     * 刻意措辞为「你本来就知道的事」而非「记忆库检索结果」：把外部记忆包装成
     * 内在知识，避免模型在回复里说出「根据我的记忆」「我记得你告诉过我」这类
     * 暴露机制的句子（用户明确要求：记忆不能显示成提示）。
     */
    private val HEADER =
        "以下是你本来就知道的关于用户的事（不必向用户说明这些信息从何而来，" +
            "也不要提及记忆、记录、系统之类）："

    private val FOOTER = ""

    /**
     * ms → 日期（civil_from_days，Howard Hinnant 算法，UTC 基准；commonMain 无 java.time）。
     * @param withDay true=yyyy-MM-dd（事实层）；false=yyyy-MM（观点/推断层，§5.1 模板精度）。
     */
    private fun formatDate(tsMs: Long, withDay: Boolean): String {
        val z = tsMs / 86_400_000L + 719_468
        val era = (if (z >= 0) z else z - 146096) / 146097
        val doe = z - era * 146097
        val yoe = (doe - doe / 1460 + doe / 36524 - doe / 146096) / 365
        val y = yoe + era * 400
        val doy = doe - (365 * yoe + yoe / 4 - yoe / 100)
        val mp = (5 * doy + 2) / 153
        val d = doy - (153 * mp + 2) / 5 + 1
        val mo = if (mp < 10) mp + 3 else mp - 9
        val yy = if (mo <= 2) y + 1 else y
        val yStr = yy.toString().padStart(4, '0')
        val mStr = mo.toString().padStart(2, '0')
        return if (withDay) "$yStr-$mStr-${d.toString().padStart(2, '0')}" else "$yStr-$mStr"
    }
}
