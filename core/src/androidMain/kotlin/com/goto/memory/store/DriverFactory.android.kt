package com.goto.memory.store

import android.content.Context
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import app.cash.sqldelight.db.QueryResult
import app.cash.sqldelight.db.SqlCursor
import app.cash.sqldelight.db.SqlDriver
import app.cash.sqldelight.db.SqlPreparedStatement
import app.cash.sqldelight.db.SqlSchema
import app.cash.sqldelight.driver.android.AndroidSqliteDriver
import com.goto.memory.db.AppDatabase

/**
 * Android SQLite 驱动工厂（MEMORY-DESIGN §2.4 / M3-CONTRACT M3-A）。
 *
 * 关键决策与限制（与 jvmMain DriverFactory 的差异）：
 * - Android 侧用 SQLDelight AndroidSqliteDriver（FrameworkSQLiteOpenHelper 封装系统 SQLite），
 *   dataDir 由应用传入（android-app 用 context.filesDir/goto，本工厂只收库名）。
 * - 契约理想态是「Android 不用系统 SQLite」，但自编译 sqlite .so（含 FTS5 trigram/vec0 扩展）
 *   超出本轮范围——本轮先用系统 SQLite；store 层（Jdbc*Store/FtsSupport，java.sql.Connection）
 *   仍是 jvmMain-only，Android 侧待原生实现后再接入 MemoryEngine。
 * - FTS5 trigram：需要 SQLite ≥ 3.34（trigram tokenizer 3.34.0 引入）。系统 SQLite 版本随 API：
 *   26→3.18 / 28→3.22 / 30→3.28 / 31→3.32 / 33→3.39 / 35→3.44。
 *   即 stock ROM 上 API 33+ 才有 trigram（契约文本「API 30+」按版本映射修正）。
 *   实现用**运行时探针**（temp 表试建 trigram 虚表）替代 SDK 版本硬映射，
 *   可兼容厂商 backport SQLite；探针失败时 DDL 降级重写
 *   `tokenize='trigram'` → `tokenize='unicode61'`（SqlDriver 级 SQL 重写，见
 *   [TrigramRewriteDriver]，不改动 commonMain 的 virtual_tables.sq），并把实际值记入
 *   schema_meta.fts_tokenizer（契约要求）。检索层对 <3 字符查询已有 LIKE 回退兜底，
 *   unicode61 分词下中文子串检索能力受限，属已知降级（MEMORY-DESIGN §2.4）。
 * - PRAGMA：WAL + foreign_keys=ON，与 jvmMain DriverFactory 对齐（onConfigure 阶段执行）。
 * - 版本管理沿用框架机制：helper callback 版本 = AppDatabase.Schema.version，
 *   框架自动维护 PRAGMA user_version；未来追加 *.sqm 时 onUpgrade 自动走 schema.migrate。
 *
 * 平台抽象说明：与 jvmMain DriverFactory 相互独立（不做 expect/actual——两者返回形态不同：
 * JDBC Connection 面向 FtsSupport 手写 SQL，Android SupportSQLiteDatabase 面向 SQLDelight
 * driver），调用方按平台各自组装。
 */
class AndroidDriverFactory(private val context: Context) {

    /** 打开 goto 数据库。上层以 AppDatabase(driver) 包装后使用。 */
    fun create(dbName: String = "goto.db"): SqlDriver =
        AndroidSqliteDriver(
            schema = AppDatabase.Schema,
            context = context,
            name = dbName,
            callback = GotoSchemaCallback(AppDatabase.Schema),
        )
}

/**
 * 建库/迁移回调：trigram 探针 + 失败时 DDL 重写降级 + tokenizer 落 schema_meta。
 */
private class GotoSchemaCallback(
    private val schema: SqlSchema<QueryResult.Value<Unit>>,
) : SupportSQLiteOpenHelper.Callback(schema.version.toInt()) {

    override fun onConfigure(db: SupportSQLiteDatabase) {
        // WAL 提升并发读写；foreign_keys=ON 与 jvmMain DriverFactory 一致
        db.query("PRAGMA journal_mode=WAL").use { it.moveToFirst() }
        db.execSQL("PRAGMA foreign_keys=ON")
    }

    override fun onCreate(db: SupportSQLiteDatabase) {
        val trigram = supportsTrigram(db)
        val driver = schemaDriver(db, trigram)
        schema.create(driver)
        recordTokenizer(db, if (trigram) TOKENIZER_TRIGRAM else TOKENIZER_UNICODE61)
    }

    override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) {
        // 迁移期 DDL 同样可能携带 trigram（未来 .sqm 新增 FTS 相关语句时兜底）
        val trigram = supportsTrigram(db)
        val driver = schemaDriver(db, trigram)
        schema.migrate(driver, oldVersion.toLong(), newVersion.toLong())
        recordTokenizer(db, if (trigram) TOKENIZER_TRIGRAM else TOKENIZER_UNICODE61)
    }

    /** schema 建库/迁移走独立 driver（同 stock AndroidSqliteDriver.Callback 内部做法）。 */
    private fun schemaDriver(db: SupportSQLiteDatabase, trigram: Boolean): SqlDriver {
        val raw = AndroidSqliteDriver(database = db, cacheSize = 1)
        return if (trigram) raw else TrigramRewriteDriver(raw)
    }

    /** 运行时探针：temp 表试建 trigram 虚表，兼容厂商 backport SQLite。 */
    private fun supportsTrigram(db: SupportSQLiteDatabase): Boolean = try {
        db.execSQL("CREATE VIRTUAL TABLE temp.__goto_fts_probe USING fts5(x, tokenize='trigram')")
        db.execSQL("DROP TABLE IF EXISTS temp.__goto_fts_probe")
        true
    } catch (e: Exception) {
        false
    }

    private fun recordTokenizer(db: SupportSQLiteDatabase, tokenizer: String) {
        db.execSQL(
            "INSERT OR REPLACE INTO schema_meta(key, value) VALUES ('$META_KEY_FTS_TOKENIZER', '$tokenizer')",
        )
    }

    companion object {
        const val META_KEY_FTS_TOKENIZER = "fts_tokenizer"
        const val TOKENIZER_TRIGRAM = "trigram"
        const val TOKENIZER_UNICODE61 = "unicode61"
    }
}

/**
 * DDL 重写代理：把建库/迁移语句中的 `tokenize='trigram'` 重写为 `tokenize='unicode61'`。
 * 接口级委托（模式对齐 sqldelight 自带 LogSqliteDriver）；SQLDelight 生成的
 * Schema.create/migrate 经 driver.execute/executeQuery 下发 SQL，两条路径都拦。
 */
private class TrigramRewriteDriver(
    private val inner: SqlDriver,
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

    private fun rewrite(sql: String): String =
        if (sql.contains(TRIGRAM_TOKEN, ignoreCase = true)) {
            sql.replace(TRIGRAM_REGEX, "tokenize='unicode61'")
        } else {
            sql
        }

    private companion object {
        const val TRIGRAM_TOKEN = "tokenize"
        val TRIGRAM_REGEX = Regex("tokenize\\s*=\\s*'trigram'", RegexOption.IGNORE_CASE)
    }
}
