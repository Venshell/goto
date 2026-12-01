package com.goto.memory.store

import android.content.Context
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import app.cash.sqldelight.db.QueryResult
import app.cash.sqldelight.db.SqlCursor
import app.cash.sqldelight.db.SqlDriver
import app.cash.sqldelight.db.SqlPreparedStatement
import app.cash.sqldelight.db.SqlSchema
import app.cash.sqldelight.driver.android.AndroidSqliteDriver
import com.goto.memory.db.AppDatabase
import com.goto.memory.store.android.AndroidFtsSupport
import com.goto.memory.store.android.AndroidMemoryStore
import com.goto.memory.store.android.AndroidMessageStore
import com.goto.memory.store.android.AndroidRuntimeMetaStore
import com.goto.memory.store.android.AndroidSearchStore
import com.goto.memory.store.ports.MemoryStore
import com.goto.memory.store.ports.MessageStore
import com.goto.memory.store.ports.RuntimeMetaPort
import com.goto.memory.store.ports.SearchIndexStore

/**
 * Android SQLite 驱动工厂 + store 装配（MEMORY-DESIGN §2.4 / M3-A）。
 *
 * 与 jvmMain `DriverFactory` 的对应关系：
 * - 相同：PRAGMA（WAL / foreign_keys）、Schema 建库迁移、FTS 一致性自检；
 * - 不同：SQL 下发载体。JVM 是 `java.sql.Connection`（FTS 手写 JDBC），
 *   Android 是 `SupportSQLiteDatabase`（SQLDelight 生成查询 + 手写 FTS SQL）。
 *
 * ## 关键设计：自己持有 open helper，拿到「唯一」的 db 实例
 *
 * FTS 同步必须与 `db.transaction {}` **同事务**（§2.6 原子性）。若 FTS 用第二条连接，
 * 回滚后 FTS 会留下孤儿词条，检索出现「已删记忆仍被搜到」。
 *
 * `AndroidSqliteDriver` 把 db 藏在 private lazy 里（反编译确认 `database$delegate`），
 * 没有公开访问器；而依赖 `onOpen` 回调捕获并不可靠——实测 Robolectric 下
 * `AndroidSqliteDriver(schema, context, name, callback)` 这条路径的回调时序不足以稳定拿到实例。
 *
 * 因此采用**确定性方案**：本工厂自己 `FrameworkSQLiteOpenHelper`，
 * 先 `helper.writableDatabase` 显式打开（此时回调内完成建库/迁移），
 * 再用这个实例构造 `AndroidSqliteDriver(sqliteDb)`。
 * 这样 FTS 与 SQLDelight 事务在**同一条连接**上，代码里没有任何"时序假设"，
 * 由 `AndroidStoreTest.transactionRollbackAlsoRollsBackFts` 实证。
 *
 * ## 为什么不用 expect/actual 与 JVM 共享工厂
 * 两者返回形态不同（Connection vs SupportSQLiteDatabase），扩展加载机制也完全不同
 * （JVM `load_extension` vs Android 无原生扩展），各自装配更清晰。
 *
 * ## FTS5 trigram 降级
 * trigram 需 SQLite ≥ 3.34（API 33+）。用**运行时探针**（temp 表试建 trigram 虚表）
 * 替代 SDK 版本硬映射，可兼容厂商 backport；失败时把 DDL 中 `tokenize='trigram'`
 * 重写为 `tokenize='unicode61'`（[TrigramRewriteDriver]，不改 commonMain 的
 * virtual_tables.sq），实际值记入 schema_meta.fts_tokenizer。
 * 检索层对 <3 字符已有 LIKE 回退；unicode61 下中文子串检索受限属已知降级（§2.4）。
 */
class AndroidDriverFactory(private val context: Context) {

    /** 装配完成的存储层句柄集合（对应 JVM `DriverFactory.Handles`）。 */
    class Handles(
        val driver: SqlDriver,
        /** 驱动实际使用的库实例（FTS 手写 SQL 的载体，与事务同连接）。 */
        val sqliteDb: SupportSQLiteDatabase,
        val database: AppDatabase,
        val fts: FtsSupport,
        val memoryStore: MemoryStore,
        val messageStore: MessageStore,
        val searchIndex: SearchIndexStore,
        val runtimeMeta: RuntimeMetaPort,
        /** 连接生命周期归宿主：关闭时调 `helper.close()`。 */
        val helper: SupportSQLiteOpenHelper,
        /** 本机 SQLite 是否编译了 fts5（false → memory_fts 降级为普通表 + LIKE 检索）。 */
        val ftsAvailable: Boolean,
        /** trigram tokenizer 是否可用（false → unicode61，中文子串能力受限）。 */
        val trigramAvailable: Boolean,
    ) {
        /** 释放连接（等价 JVM 侧 driver.close() 的时机）。 */
        fun close() = helper.close()
    }

    /**
     * 打开 goto 数据库并装配全部 store。
     *
     * @param dbName 应用私有目录下的库名（android-app 传 "goto.db"）
     * @param embeddingDim 首次建库写入 schema_meta 的向量维度（已存在则不覆盖）
     */
    fun createHandles(dbName: String = "goto.db", embeddingDim: Int = DEFAULT_EMBEDDING_DIM): Handles {
        val capabilities = SqliteCapabilities()
        val helperConfig = SupportSQLiteOpenHelper.Configuration.builder(context)
            .name(dbName)
            .callback(GotoSchemaCallback(AppDatabase.Schema, capabilities))
            .build()
        val helper = FrameworkSQLiteOpenHelperFactory().create(helperConfig)

        // 显式打开：触发 onConfigure（能力探测）→ onCreate/onUpgrade（按能力重写 DDL）→ onOpen。
        // 返回的实例即本 helper 唯一的连接载体，后续每次 writableDatabase 都是它。
        val sqliteDb = helper.writableDatabase

        // driver 直接绑定该实例（不传 schema/context，避免它另建一个 helper）
        val driver: SqlDriver = AndroidSqliteDriver(database = sqliteDb, cacheSize = 1)
        val db = AppDatabase(driver)

        // 维度记录：与 JVM 一致，只在缺失时写入
        if (db.schema_metaQueries.selectMeta("embedding_dim").executeAsOneOrNull() == null) {
            db.schema_metaQueries.upsertMeta("embedding_dim", embeddingDim.toString())
        }
        // 向量形态标记：Android 走普通 BLOB 表（无原生扩展）
        db.schema_metaQueries.upsertMeta("vec_backend", "blob_table")
        db.schema_metaQueries.upsertMeta("vec_available", "true")

        val fts: FtsSupport = AndroidFtsSupport(sqliteDb, ftsAvailable = capabilities.fts5)
        return Handles(
            driver = driver,
            sqliteDb = sqliteDb,
            database = db,
            fts = fts,
            memoryStore = AndroidMemoryStore(db, fts),
            messageStore = AndroidMessageStore(db),
            searchIndex = AndroidSearchStore(db, fts, ftsAvailable = capabilities.fts5),
            runtimeMeta = AndroidRuntimeMetaStore(db),
            helper = helper,
            ftsAvailable = capabilities.fts5,
            trigramAvailable = capabilities.trigram,
        )
    }

    /**
     * FTS 一致性自检（§2.3，启动期低频）：memories 行数 vs memory_fts 词条数不齐时 rebuild，
     * 并记 schema_meta.fts_rebuild_at。与 JVM 版 `checkAndRepairFts` 行为一致。
     */
    suspend fun checkAndRepairFts(handles: Handles, now: Long) {
        runCatching {
            val memCount = handles.fts.countMemories()
            val ftsCount = handles.fts.countFts()
            if (memCount != ftsCount) {
                handles.fts.rebuild()
                handles.runtimeMeta.put("fts_rebuild_at", now.toString())
            }
        }
    }

    companion object {
        const val META_KEY_FTS_TOKENIZER = "fts_tokenizer"
        /** schema_meta 键：本机 fts5 是否可用（"true"/"false"，供 Inspector 识别降级）。 */
        const val META_KEY_FTS_AVAILABLE = "fts_available"
        const val TOKENIZER_TRIGRAM = "trigram"
        const val TOKENIZER_UNICODE61 = "unicode61"

        /** 默认嵌入维度（MEMORY-DESIGN §7.1）。 */
        const val DEFAULT_EMBEDDING_DIM = 768
    }
}

/**
 * SQLite 能力探测结果（在 onConfigure 建库前填好，工厂读）。
 *
 * 为什么必须先探测再建库：`memory_fts` 是 fts5 虚拟表，若设备没有 fts5 模块，
 * 建库语句本身就会失败——不是「检索降级」而是「整个库建不出来」。
 */
private class SqliteCapabilities {
    @Volatile
    var fts5: Boolean = false

    @Volatile
    var trigram: Boolean = false
}

/**
 * 建库/迁移回调：能力探测（fts5 / trigram）+ 按能力重写 DDL + 记录 tokenizer。
 *
 * 注意：本回调**不负责**把 db 实例传出去——工厂通过 `helper.writableDatabase`
 * 直接持有唯一实例（见 [AndroidDriverFactory] 头注）。
 */
private class GotoSchemaCallback(
    private val schema: SqlSchema<QueryResult.Value<Unit>>,
    /** 能力探测结果，回写给工厂读（探测必须在建库前完成）。 */
    private val capabilities: SqliteCapabilities,
) : SupportSQLiteOpenHelper.Callback(schema.version.toInt()) {

    override fun onConfigure(db: SupportSQLiteDatabase) {
        // WAL 提升并发读写；foreign_keys=ON 与 jvmMain DriverFactory 一致
        db.query("PRAGMA journal_mode=WAL").use { it.moveToFirst() }
        db.execSQL("PRAGMA foreign_keys=ON")
        // 能力探测必须在建库之前——建库语句本身能否执行取决于 fts5 是否存在
        capabilities.fts5 = probesFts5(db)
        capabilities.trigram = capabilities.fts5 && probesTrigram(db)
    }

    override fun onCreate(db: SupportSQLiteDatabase) {
        val driver = schemaDriver(db)
        schema.create(driver)
        recordCapabilities(db)
    }

    override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) {
        val driver = schemaDriver(db)
        schema.migrate(driver, oldVersion.toLong(), newVersion.toLong())
        recordCapabilities(db)
    }

    /** schema 建库/迁移走独立 driver（同 stock AndroidSqliteDriver.Callback 内部做法）。 */
    private fun schemaDriver(db: SupportSQLiteDatabase): SqlDriver {
        val raw = AndroidSqliteDriver(database = db, cacheSize = 1)
        // 能力齐备时无需重写，直接下发原 DDL
        if (capabilities.fts5 && capabilities.trigram) return raw
        return TrigramRewriteDriver(raw, trigram = capabilities.trigram, fts5 = capabilities.fts5)
    }

    /** fts5 是否存在：temp 表试建。缺失时抛 "no such module: fts5"。 */
    private fun probesFts5(db: SupportSQLiteDatabase): Boolean = try {
        db.execSQL("CREATE VIRTUAL TABLE temp.__goto_fts5_probe USING fts5(x)")
        db.execSQL("DROP TABLE IF EXISTS temp.__goto_fts5_probe")
        true
    } catch (e: Exception) {
        false
    }

    /** trigram tokenizer 是否存在（SQLite ≥ 3.34，且 fts5 已编译）。 */
    private fun probesTrigram(db: SupportSQLiteDatabase): Boolean = try {
        db.execSQL("CREATE VIRTUAL TABLE temp.__goto_trigram_probe USING fts5(x, tokenize='trigram')")
        db.execSQL("DROP TABLE IF EXISTS temp.__goto_trigram_probe")
        true
    } catch (e: Exception) {
        false
    }

    /** 把实际生效的能力记入 schema_meta（§2.4 契约要求，供 Inspector/运维识别降级）。 */
    private fun recordCapabilities(db: SupportSQLiteDatabase) {
        val tokenizer = if (capabilities.trigram) TOKENIZER_TRIGRAM else TOKENIZER_UNICODE61
        upsertMeta(db, AndroidDriverFactory.META_KEY_FTS_TOKENIZER, tokenizer)
        upsertMeta(db, AndroidDriverFactory.META_KEY_FTS_AVAILABLE, capabilities.fts5.toString())
    }

    private fun upsertMeta(db: SupportSQLiteDatabase, key: String, value: String) {
        db.execSQL(
            "INSERT OR REPLACE INTO schema_meta(key, value) VALUES (?, ?)",
            arrayOf<Any>(key, value),
        )
    }

    private companion object {
        const val TOKENIZER_TRIGRAM = AndroidDriverFactory.TOKENIZER_TRIGRAM
        const val TOKENIZER_UNICODE61 = AndroidDriverFactory.TOKENIZER_UNICODE61
    }
}

/**
 * DDL 重写代理：按当前设备的 SQLite 能力改写建库/迁移语句。
 *
 * 两处重写（都是「能力不足时换等价可用形态」，不改变表名与列名）：
 *
 * 1. **tokenizer**：trigram 需 SQLite ≥ 3.34，不可用时 `tokenize='trigram'`
 *    → `tokenize='unicode61'`（中文子串能力下降，由检索层 LIKE 回退补偿）。
 * 2. **fts5 虚拟表 → 普通表**：`memory_fts` 是 fts5 虚拟表。若设备 SQLite
 *    未编译 fts5（实测 Robolectric 与真机 API 28 均无），`CREATE VIRTUAL TABLE … USING fts5`
 *    **直接报 `no such module: fts5`**，会导致整个 schema 建不出来、记忆引擎完全不可用。
 *    此时把整条 CREATE 语句替换为等价的普通表 `memory_fts(rowid INTEGER PRIMARY KEY, content TEXT)`，
 *    由 [AndroidFtsSupport] 维护镜像，检索走 LIKE。
 *
 * 接口级委托（模式对齐 sqldelight 自带 LogSqliteDriver）；SQLDelight 生成的
 * Schema.create/migrate 经 driver.execute/executeQuery 下发 SQL，两条路径都拦。
 */
private class TrigramRewriteDriver(
    private val inner: SqlDriver,
    private val trigram: Boolean,
    private val fts5: Boolean,
) : SqlDriver by inner {

    override fun execute(
        identifier: Int?,
        sql: String,
        parameters: Int,
        binders: (SqlPreparedStatement.() -> Unit)?,
    ): QueryResult<Long> = inner.execute(identifier, rewrite(sql), parameters, binders)

    override fun <R> executeQuery(
        identifier: Int?,
        sql: String,
        mapper: (SqlCursor) -> QueryResult<R>,
        parameters: Int,
        binders: (SqlPreparedStatement.() -> Unit)?,
    ): QueryResult<R> = inner.executeQuery(identifier, rewrite(sql), mapper, parameters, binders)

    private fun rewrite(sql: String): String {
        var out = sql
        // ① fts5 虚拟表 → 普通表（必须整体替换 CREATE 语句，不能只改 tokenizer）
        if (!fts5 && FTS_VIRTUAL_TABLE.containsMatchIn(out)) {
            out = FTS_VIRTUAL_TABLE.replace(out, FTS_PLAIN_TABLE)
        }
        // ② trigram → unicode61（仅在真 FTS5 形态下才有意义）
        if (!trigram && out.contains(TRIGRAM_TOKEN, ignoreCase = true)) {
            out = out.replace(TRIGRAM_REGEX, "tokenize='unicode61'")
        }
        return out
    }

    private companion object {
        const val TRIGRAM_TOKEN = "tokenize"
        val TRIGRAM_REGEX = Regex("tokenize\\s*=\\s*'trigram'", RegexOption.IGNORE_CASE)

        /**
         * 匹配生成的 memory_fts 虚拟表 CREATE 语句（含跨行 body 到右括号+分号）。
         * 与 virtual_tables.sq 的定义一一对应；仅在 fts5 不可用时启用。
         */
        val FTS_VIRTUAL_TABLE = Regex(
            "CREATE VIRTUAL TABLE\\s+(?:IF NOT EXISTS\\s+)?memory_fts\\s+USING\\s+fts5\\s*\\([^)]*\\)",
            RegexOption.IGNORE_CASE,
        )

        /** 等价普通表：rowid 对齐 memories.rowid，content 供 LIKE 检索与漂移自检。 */
        const val FTS_PLAIN_TABLE =
            "CREATE TABLE IF NOT EXISTS memory_fts (rowid INTEGER PRIMARY KEY, content TEXT)"
    }
}
