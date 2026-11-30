package com.goto.memory.store

import co.touchlab.kermit.Logger
import com.goto.memory.db.AppDatabase
import java.sql.Connection
import java.util.Properties

private val log = Logger.withTag("memory")

/**
 * JVM SQLite 驱动工厂（sqlite-jdbc + FTS5 内置 + sqlite-vec 尝试加载）。
 *
 * 启动顺序（MEMORY-DESIGN §2.5）：
 * 打开连接 → enableLoadExtension → 尝试加载 sqlite-vec → PRAGMA(WAL/synchronous/foreign_keys)
 * → Schema.migrate → FTS rebuild 检查 → vec 一致性检查。
 *
 * 连接模型（实测确认的关键约束）：
 * - `jdbc:sqlite::memory:` 下每条独立连接是**独立数据库**——因此全库只用一条连接：
 *   JdbcSqliteDriver 内部缓存连接（getConnection() 恒返回同一对象），FTS/vec 手写 SQL
 *   与 SQLDelight 生成查询共用它，天然同库、同事务；
 * - 该连接**绝不能 close**（Statements 可以 close，Connection 不行）。
 *
 * 降级语义（§2.4/§7）：vec 扩展加载失败**不抛异常**，记 schema_meta.vec_available=false，
 * FTS-only 模式照常工作（FTS5 随 sqlite-jdbc 内建）。契约第 6 条：扩展路径从参数读取，
 * 默认空 = 不尝试加载，不引入 sqlite-vec 依赖。
 *
 * vec0 表形态（§2.4 版本回退）：
 * - TEXT PRIMARY KEY（sqlite-vec ≥ 0.1.6）：memory_id TEXT PRIMARY KEY + peer_id PARTITION KEY；
 * - 旧版回退：INTEGER PRIMARY KEY rowid 形态（backend="rowid"，检索按 peer over-fetch 再裁剪）。
 */
class DriverFactory {

    data class Config(
        val dbPath: String,                   // "jdbc:sqlite::memory:" 或 "jdbc:sqlite:F:/data/goto.db"
        val vecExtensionPath: String? = null, // sqlite-vec 可加载库路径；null/blank = 不加载
        val embeddingDim: Int = 768,
        val cacheSizeKiB: Int = -20_000,      // 适度 cache（约 20MB）
    )

    class Handles(
        val driver: SingleConnectionDriver,
        val connection: Connection,    // = driver.getConnection() 缓存连接；调用方不得关闭
        val database: AppDatabase,
        val vecAvailable: Boolean,
        val vecBackend: String?,       // "text_pk" | "rowid" | "dim_mismatch" | null（vec 不可用）
        val embeddingDim: Int,
    )

    fun create(config: Config): Handles {
        // 1) 打开单连接（SingleConnectionDriver：文件库与内存库统一单连接形态）：
        //    load extension 能力必须在 SQLiteConfig 连接属性层开启
        //    （冒烟验证：连接建立后 statement 级 PRAGMA enable_load_extension 不生效）
        //    修复：JdbcSqliteDriver 默认的 ThreadedConnectionManager 会在每条非事务
        //    语句后关闭线程连接（FileDbSmokeTest 复现），与单连接共享架构冲突。
        val props = configWithLoadExtension()
        val (driver, connection) = SingleConnectionDriver.open(config.dbPath, props)

        // 2) 尝试加载 sqlite-vec（任何建表/迁移之前，§2.4）；失败不抛异常
        var vecBackend: String? = null
        if (!config.vecExtensionPath.isNullOrBlank()) {
            vecBackend = tryLoadVec(connection, config.vecExtensionPath)
        }
        val vecAvailable = vecBackend != null

        // 3) PRAGMA（WAL 对内存库无效——返回 memory，正常现象；foreign_keys 每连接必须重设）
        connection.createStatement().use { st ->
            st.execute("PRAGMA journal_mode=WAL")
            st.execute("PRAGMA synchronous=NORMAL")
            st.execute("PRAGMA foreign_keys=ON")
            st.execute("PRAGMA cache_size=${config.cacheSizeKiB}")
        }

        val db = AppDatabase(driver)

        // 4) Schema.migrate（版本 1 = DESIGN §3 全量 + S1–S7 修正形态；verifyMigrations 编译期保证）
        val schemaVersion = AppDatabase.Schema.version
        val current = readUserVersion(connection)
        if (current == 0L) {
            AppDatabase.Schema.create(driver)
            writeUserVersion(connection, schemaVersion)
            log.i { "schema created at version $schemaVersion" }
        } else {
            AppDatabase.Schema.migrate(driver, current, schemaVersion)
            log.i { "schema migrated $current -> $schemaVersion" }
        }

        // 5+6) vec 一致性检查（dim 变更→拒绝读写；表缺失且 vec 可用→建表）。
        //      FTS rebuild 检查在 checkAndRepairFts()（SearchIndexStore 就绪后由宿主调用）。
        val embeddingDim = ensureVecTable(connection, db, config.embeddingDim, vecAvailable)

        return Handles(driver, connection, db, vecAvailable, vecBackend, embeddingDim)
    }

    /** vec0 表建立 + 维度一致性检查；返回生效维度（vec 不可用返回 config 值）。 */
    private fun ensureVecTable(
        connection: Connection,
        db: AppDatabase,
        configuredDim: Int,
        vecAvailable: Boolean,
    ): Int {
        val meta = db.schema_metaQueries
        val recordedDim = meta.selectMeta("embedding_dim").executeAsOneOrNull()?.value_?.toLongOrNull()?.toInt()
        if (recordedDim != null && recordedDim != configuredDim) {
            // §2.4 维度变更：拒绝向量读写并告警（修复走重建流程：drop+create+全量重嵌，M1 只标记）
            log.w { "embedding_dim mismatch: schema_meta=$recordedDim config=$configuredDim; vector RW rejected" }
            meta.upsertMeta("vec_available", "false")
            meta.upsertMeta("vec_backend", "dim_mismatch")
            return recordedDim
        }
        if (recordedDim == null) meta.upsertMeta("embedding_dim", configuredDim.toString())
        if (!vecAvailable) {
            meta.upsertMeta("vec_available", "false")
            return configuredDim
        }
        return try {
            ensureVecTableAbs(connection) {
                connection.createStatement().use { st ->
                    st.execute(
                        "CREATE VIRTUAL TABLE memory_vec USING vec0(" +
                            "memory_id TEXT PRIMARY KEY, peer_id TEXT PARTITION KEY, embedding FLOAT[$configuredDim])"
                    )
                }
            }
            meta.upsertMeta("vec_backend", "text_pk")
            meta.upsertMeta("vec_available", "true")
            log.i { "memory_vec ready (text_pk backend, dim=$configuredDim)" }
            configuredDim
        } catch (t: Throwable) {
            // TEXT PRIMARY KEY 需要 sqlite-vec ≥ 0.1.6；失败退回 rowid 形态（§2.4 版本回退）
            log.w { "vec0 text_pk table failed (${t.message}); trying rowid fallback" }
            try {
                ensureVecTableAbs(connection) {
                    connection.createStatement().use { st ->
                        st.execute("CREATE VIRTUAL TABLE memory_vec USING vec0(embedding FLOAT[$configuredDim])")
                        // rowid 形态辅助映射：memory_id/peer_id ↔ vec 表 rowid（§2.4 版本回退）
                        st.execute(
                            "CREATE TABLE IF NOT EXISTS memory_vec_map(" +
                                "rowid_ INTEGER PRIMARY KEY, memory_id TEXT NOT NULL UNIQUE, peer_id TEXT NOT NULL)"
                        )
                    }
                }
                meta.upsertMeta("vec_backend", "rowid")
                meta.upsertMeta("vec_available", "true")
                configuredDim
            } catch (t2: Throwable) {
                log.w { "vec0 fallback failed (${t2.message}); running FTS-only (vec_available=false)" }
                meta.upsertMeta("vec_available", "false")
                meta.upsertMeta("vec_backend", null)
                configuredDim
            }
        }
    }

    private inline fun ensureVecTableAbs(connection: Connection, block: () -> Unit) {
        val exists = connection.createStatement().use { st ->
            st.executeQuery("SELECT count(*) FROM sqlite_master WHERE type='table' AND name='memory_vec'").use { rs ->
                rs.next(); rs.getInt(1) > 0
            }
        }
        if (!exists) block()
    }

    /** 尝试 `load_extension(path)`；任何失败返回 null（降级继续，§2.4）。 */
    private fun tryLoadVec(connection: Connection, path: String): String? {
        return try {
            connection.createStatement().use { st ->
                st.execute("SELECT load_extension('$path')")
            }
            // 能 load 未必能用：最小 vec0 探针确认模块真的注册
            connection.createStatement().use { st ->
                st.execute("CREATE VIRTUAL TABLE __goto_vec_probe USING vec0(embedding FLOAT[4])")
                st.execute("DROP TABLE __goto_vec_probe")
            }
            log.i { "sqlite-vec loaded from $path" }
            "text_pk"
        } catch (t: Throwable) {
            log.w { "sqlite-vec load failed (${t.message}); FTS-only mode" }
            null
        }
    }

    private fun readUserVersion(connection: Connection): Long =
        connection.createStatement().use { st ->
            st.executeQuery("PRAGMA user_version").use { rs -> rs.next(); rs.getLong(1) }
        }

    private fun writeUserVersion(connection: Connection, version: Long) {
        connection.createStatement().use { st -> st.execute("PRAGMA user_version=$version") }
    }

    /**
     * FTS 一致性自检（§2.3，启动自检低频执行）：memories 行数 vs memory_fts 词条数不齐时 rebuild，
     * 执行时间记入 schema_meta.fts_rebuild_at。suspend 端点（rebuildFts/meta.putLong）由宿主在
     * 协程里调用；本方法是启动期的同步便捷版，直接执行 rebuild SQL。
     */
    fun checkAndRepairFts(handles: Handles, now: Long) {
        try {
            handles.connection.createStatement().use { st ->
                val memCount = st.executeQuery("SELECT count(*) FROM memories").use { rs -> rs.next(); rs.getLong(1) }
                val ftsCount = st.executeQuery("SELECT count(*) FROM memory_fts").use { rs -> rs.next(); rs.getLong(1) }
                if (memCount != ftsCount) {
                    log.i { "FTS drift detected (memories=$memCount fts=$ftsCount); rebuilding" }
                    st.execute("INSERT INTO memory_fts(memory_fts) VALUES('rebuild')")
                    st.execute(
                        "INSERT OR REPLACE INTO schema_meta(key, value) VALUES('fts_rebuild_at', '$now')"
                    )
                }
            }
        } catch (t: Throwable) {
            log.w { "FTS check failed: ${t.message}" }
        }
    }
}

/** sqlite-jdbc 配置：enable_load_extension 必须经 SQLiteConfig 连接属性开启。 */
private fun configWithLoadExtension(): Properties {
    val cfg = org.sqlite.SQLiteConfig()
    cfg.enableLoadExtension(true)
    return cfg.toProperties()
}
