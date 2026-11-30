package com.goto.memory.maintenance

import co.touchlab.kermit.Logger
import com.goto.memory.MemoryEngine
import com.goto.memory.model.MemoryStatus
import com.goto.memory.store.ports.SearchIndexStore

/**
 * 维护配置（MEMORY-DESIGN §3.5 T2 MaintenanceJob）。
 *
 * @param archiveDays 归档空闲阈值（天）：active 记忆最后活跃时间距今超过该值才进入候选
 * @param maxImportance 归档重要度上限：仅 importance **低于**该值的 active 记忆可归档
 * @param archiveBatchLimit 单轮归档批量上限（限速，防止单轮维护长事务过长）
 * @param backfillLimit 单轮补嵌批量上限
 */
data class MaintenanceConfig(
    val archiveDays: Long = 180,
    val maxImportance: Float = 0.5f,
    val archiveBatchLimit: Int = 200,
    val backfillLimit: Int = 100,
)

/**
 * 归档策略摘要（runFullMaintenance 返回值，供宿主日志/管理端展示）。
 */
data class MaintenanceReport(
    val backfilled: Int,
    val archived: Int,
    val ftsChecked: Boolean,
)

/**
 * 记忆维护作业（M3-C：MEMORY-DESIGN §3.5 T2 MaintenanceJob + DESIGN.md §6 第三阶段）。
 *
 * 三件事按序（每轮全量维护）：
 * 1. **unembedded 回填**：engine.backfillEmbeddings（§7 异步补嵌兜底；
 *    engine 未配置 embedding 时为 no-op，不报错）；
 * 2. **自动归档**：status='active' 且最后活跃时间距今 > archiveDays 且 importance < maxImportance
 *    → archiveMemory（status→archived，版本链 change_kind='maintenance'、actor='maintenance'）。
 *    遗忘不删除：归档后 FTS 词条保留，检索 SQL 按 status='active' 过滤；恢复走管理端（后续形态）。
 * 3. **FTS rebuild 自检**：低频执行——驱动级 checkAndRepairFts 只在启动时跑一次；
 *    周期自检走 SearchIndexStore.rebuildFts()，按 ftsInterval 轮间隔节流（默认每 10 轮一次）。
 *
 * 归档口径细节：
 * - 最后活跃时间 = last_used_at，null（从未被检索/使用过）回退 updated_at；
 * - 重要性达标的记忆永不被自动归档（用户核心画像/高价值语义记忆保护）；
 * - 单轮归档条数受 archiveBatchLimit 限速；单条归档失败只日志，不阻断整轮。
 *
 * 无状态、可重入：同一时刻只应有一个维护循环实例调用（宿主 sweep 协程串行触发即可）。
 */
class MaintenanceJob(
    private val engine: MemoryEngine,
    private val searchIndex: SearchIndexStore,
    private val config: MaintenanceConfig = MaintenanceConfig(),
    /** FTS 自检的执行间隔（轮数）：1 = 每轮都做，默认 10（约 10 分钟，sweep 60s 周期）。 */
    private val ftsIntervalRounds: Int = 10,
) {

    private val logger = Logger.withTag("memory")

    /** 轮次计数器（FTS 低频节流）。 */
    private var roundCounter: Int = 0

    /**
     * 一轮全量维护：回填 → 归档 → FTS 自检（按 [ftsIntervalRounds] 节流）。
     * @param nowMs 当前毫秒时间戳（测试注入用；默认系统时钟）
     */
    suspend fun runFullMaintenance(nowMs: Long = System.currentTimeMillis()): MaintenanceReport {
        roundCounter += 1
        val doFts = roundCounter % ftsIntervalRounds == 1 || ftsIntervalRounds <= 1

        // 1) unembedded 回填（无 embedding 配置时 engine 内部 no-op，返回 0）
        val backfilled = engine.backfillEmbeddings(config.backfillLimit)

        // 2) 自动归档
        val idleThresholdMs = config.archiveDays * 24 * 60 * 60 * 1000L
        val cutoff = nowMs - idleThresholdMs
        var archived = 0
        runCatching {
            engine.memoryStore.findArchiveCandidates(
                cutoffMs = cutoff,
                maxImportance = config.maxImportance,
                limit = config.archiveBatchLimit,
            )
        }.onSuccess { candidates ->
            for (memory in candidates) {
                try {
                    engine.memoryStore.archiveMemory(
                        id = memory.id,
                        changeNote = "auto-archive: idle>${config.archiveDays}d, importance<${config.maxImportance}",
                        now = nowMs,
                    )
                    archived += 1
                } catch (t: Throwable) {
                    // 单条失败只日志不阻断（§7 同理：维护动作永不影响记忆主体）
                    logger.w { "archive ${memory.id.value} failed: ${t.message}" }
                }
            }
        }.onFailure { e ->
            logger.w { "findArchiveCandidates failed: ${e.message}" }
        }

        // 3) FTS rebuild 自检（低频节流；rebuild 幂等，漂移时修复索引一致性 §2.3）
        var ftsChecked = false
        if (doFts) {
            runCatching { searchIndex.rebuildFts() }
                .onSuccess { ftsChecked = true }
                .onFailure { e -> logger.w { "FTS rebuild failed: ${e.message}" } }
        }

        logger.i {
            "maintenance round#$roundCounter: backfill up to ${config.backfillLimit}, archived=$archived, fts=$doFts"
        }
        return MaintenanceReport(backfilled = backfilled, archived = archived, ftsChecked = ftsChecked)
    }

    /** 归档后状态断言辅助（管理端/测试用）：确认 id 已处于 archived。 */
    suspend fun isArchived(id: com.goto.memory.model.MemoryId): Boolean =
        engine.memoryStore.getMemory(id)?.status == MemoryStatus.ARCHIVED
}
