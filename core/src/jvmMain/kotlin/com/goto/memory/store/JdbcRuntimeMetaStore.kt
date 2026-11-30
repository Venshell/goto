package com.goto.memory.store

import com.goto.memory.db.AppDatabase
import com.goto.memory.store.ports.RuntimeMetaPort

/** schema_meta 读写实现（S5 新表）。 */
class JdbcRuntimeMetaStore(private val db: AppDatabase) : RuntimeMetaPort {

    override suspend fun get(key: String): String? =
        db.schema_metaQueries.selectMeta(key).executeAsOneOrNull()?.value_

    override suspend fun put(key: String, value: String) {
        db.schema_metaQueries.upsertMeta(key, value)
    }
}
