package com.goto.memory.store.ports

/**
 * schema_meta 运行元数据读写（MEMORY-DESIGN S5 新表，§2.4/§2.5/§5.3/§7）。
 *
 * 已知 key 约定（value 一律 TEXT 存储）：
 * - `embedding_dim`：vec0 表 FLOAT[dim] 的 dim，重建表时变更（§2.4 维度变更流程）；
 * - `vec_available`："true"/"false"——sqlite-vec 扩展加载结果（§2.4 失败降级）；
 * - `fts_rebuild_at` / `vec_rebuild_at`：最近 rebuild 毫秒时间戳；
 * - `vec_backend`："text_pk" | "rowid"——两种 vec0 形态标记（§2.4 版本回退）；
 * - `token_calibration`：TokenEstimator 校准系数（§5.3）。
 */
interface RuntimeMetaPort {

    /** 读取 key 对应值；不存在返回 null。 */
    suspend fun get(key: String): String?

    /** 写入（UPSERT；事务内可与其他写操作组合）。 */
    suspend fun put(key: String, value: String)

    /** 便捷读写。 */
    suspend fun getLong(key: String): Long? = get(key)?.toLongOrNull()

    suspend fun putLong(key: String, value: Long) = put(key, value.toString())

    suspend fun getBool(key: String): Boolean = get(key)?.toBooleanStrictOrNull() ?: false

    suspend fun putBool(key: String, value: Boolean) = put(key, value.toString())
}
