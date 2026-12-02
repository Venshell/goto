package com.goto.memory.store.android

import com.goto.memory.db.AppDatabase
import com.goto.memory.store.ANDROID_DB_SINGLE_THREAD
import com.goto.memory.store.ports.RuntimeMetaPort
import kotlinx.coroutines.withContext

/**
 * schema_meta 读写（Android 实现）。
 *
 * 与 jvmMain `JdbcRuntimeMetaStore` 等价；SQLDelight Queries 调用方式相同，
 * 仅调度器换成 Android 单线程（读写与其它 store 共用一条连接，必须串行）。
 */
class AndroidRuntimeMetaStore(
    private val db: AppDatabase,
) : RuntimeMetaPort {

    override suspend fun get(key: String): String? = withContext(ANDROID_DB_SINGLE_THREAD) {
        db.schema_metaQueries.selectMeta(key).executeAsOneOrNull()?.value_
    }

    override suspend fun put(key: String, value: String) = withContext(ANDROID_DB_SINGLE_THREAD) {
        db.schema_metaQueries.upsertMeta(key, value)
        Unit
    }
}