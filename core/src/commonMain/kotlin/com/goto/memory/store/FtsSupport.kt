package com.goto.memory.store

/**
 * FTS5 全文索引支撑（平台抽象）。
 *
 * 为什么需要抽象：FTS5 的特殊语法（'delete' 命令行、MATCH / bm25 / snippet / rebuild）
 * 无法经 SQLDelight 解析生成，必须手写 SQL。JVM 侧下发 SQL 的载体是
 * `java.sql.Connection`，Android 侧是 `SupportSQLiteDatabase`——两者同名不同类，
 * 故在此定义平台无关契约，由各平台实现。
 *
 * 三同步点（MEMORY-DESIGN §2.3，不用触发器）：
 * ① [insert]（与记忆写入同事务）；② [delete]（external content 模式必须带旧值）；
 * ③ [edit]（先删旧值再写新值，两语句配对）。
 * status 变化（softDelete/supersede）**不同步 FTS**，检索侧按 status='active' 过滤。
 */
interface FtsSupport {

    /**
     * ① 插入词条（新记忆落库时，与记忆同事务）。
     *
     * 注意：这三个同步点提供 Suspend 与 Sync 两套签名。**事务内必须用 Sync 版**——
     * SQLDelight 的 `transaction {}` 块不是挂起上下文，无法调用 suspend 函数；
     * 而 FTS 同步必须与记忆写入同事务（MEMORY-DESIGN §2.6 原子性要求）。
     * Suspend 版供事务外场景（rebuild / 后台补同步）使用。
     */
    fun insertSync(rowid: Long, content: String)

    /** ② 删除词条（硬删；external content 模式必须带旧内容）。 */
    fun deleteSync(rowid: Long, oldContent: String)

    /** ③ 编辑词条（先删旧值再插新值，两语句配对）。 */
    fun editSync(rowid: Long, oldContent: String, newContent: String) {
        deleteSync(rowid, oldContent)
        insertSync(rowid, newContent)
    }

    fun rowidForMemorySync(memoryId: String): Long?

    fun contentForMemorySync(memoryId: String): String?

    suspend fun insert(rowid: Long, content: String) = insertSync(rowid, content)

    suspend fun delete(rowid: Long, oldContent: String) = deleteSync(rowid, oldContent)

    suspend fun edit(rowid: Long, oldContent: String, newContent: String) = editSync(rowid, oldContent, newContent)

    suspend fun rowidForMemory(memoryId: String): Long? = rowidForMemorySync(memoryId)

    suspend fun contentForMemory(memoryId: String): String? = contentForMemorySync(memoryId)

    /** 一致性修复：`INSERT INTO memory_fts(memory_fts) VALUES('rebuild')`。 */
    suspend fun rebuild()

    /**
     * 全文检索（bm25 排序）。
     *
     * @param matchExpr 已构造好的 FTS5 MATCH 表达式（由上层 buildMatchExpr 产出，
     *   形如 `"严重过敏"` 或 `"词一" AND "词二"`）。实现层**不得二次转义**——
     *   重复 quote 会变成 `""严重过敏""` 导致永不命中（曾因此让 4 个测试失败）。
     * @return 命中行（memoryId / 归一化 rank ∈ (0,1] / snippet 摘录），无命中为空。
     */
    suspend fun search(
        peerId: String,
        matchExpr: String,
        kind: String?,
        limit: Int,
    ): List<FtsHit>

    /**
     * 短查询回退（<3 字符 trigram 不命中）：LIKE 子串匹配，固定 rank 0.5。
     */
    suspend fun searchLike(peerId: String, query: String, kind: String?, limit: Int): List<FtsHit>

    suspend fun countFts(): Long

    suspend fun countMemories(): Long

    data class FtsHit(val memoryId: String, val rank: Float, val snippet: String)
}
