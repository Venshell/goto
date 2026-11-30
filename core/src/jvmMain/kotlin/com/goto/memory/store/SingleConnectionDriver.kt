package com.goto.memory.store

import app.cash.sqldelight.Query
import app.cash.sqldelight.driver.jdbc.JdbcDriver
import java.sql.Connection
import java.util.Properties

/**
 * 单连接 JdbcDriver（文件库/内存库统一形态）。
 *
 * 背景 bug（FileDbSmokeTest 复现）：SQLDelight 2.0.2 的 JdbcSqliteDriver 对
 * 非内存库走 ThreadedConnectionManager——每条**非事务**语句（connectionAndClose）
 * 执行后 closeConnection 会关闭线程连接。本工程架构是「单连接共享 + 手写 FTS SQL
 * 持有 driver 缓存连接」（DriverFactory.kt 头注），引用被关即全库死。
 * 内存库走 StaticConnectionManager（closeConnection no-op）故测试未暴露。
 *
 * 本类复刻 StaticConnectionManager 的单连接语义：closeConnection 为 no-op，
 * 连接生命周期归 DriverFactory/宿主管理。事务状态由 JdbcDriver 基类的
 * ThreadLocal 实现负责（open Transaction 期间 connectionAndClose 不关连接）。
 * 单人库 + 协程串行化（Dispatchers.IO 队列）下单连接完全够用，与内存库形态一致。
 */
class SingleConnectionDriver private constructor(
    private val connection: Connection,
) : JdbcDriver() {

    /** 查询监听器（复刻 JdbcSqliteDriver 的 LinkedHashMap 形态）。 */
    private val listeners = LinkedHashMap<String, MutableSet<Query.Listener>>()

    override fun getConnection(): Connection = connection

    override fun addListener(vararg queryKeys: String, listener: Query.Listener) {
        synchronized(listeners) {
            queryKeys.forEach { key ->
                listeners.getOrPut(key) { LinkedHashSet() }.add(listener)
            }
        }
    }

    override fun removeListener(vararg queryKeys: String, listener: Query.Listener) {
        synchronized(listeners) {
            queryKeys.forEach { key ->
                listeners[key]?.let { set ->
                    set.remove(listener)
                    if (set.isEmpty()) listeners.remove(key)
                }
            }
        }
    }

    override fun notifyListeners(vararg queryKeys: String) {
        val listenersToNotify: Collection<Query.Listener>
        synchronized(listeners) {
            listenersToNotify = queryKeys.flatMap { key -> listeners[key] ?: emptyList() }.toSet()
        }
        listenersToNotify.forEach { it.queryResultsChanged() }
    }

    /** 单连接永不关闭（no-op）。语句级资源由调用方 use{} 关闭。 */
    override fun closeConnection(connection: Connection) {
        // no-op —— 修复 ThreadedConnectionManager 逐语句关连接的问题
    }

    /** 宿主管理生命周期；no-op 防止误关闭共享连接。 */
    override fun close() {
        // no-op
    }

    companion object {
        /**
         * 打开单连接并包装为 driver。连接属性经 [Properties] 传入
         * （sqlite-jdbc 的 SQLiteConfig：enable_load_extension 必须在此层开启）。
         */
        fun open(url: String, properties: Properties): Pair<SingleConnectionDriver, Connection> {
            val connection = java.sql.DriverManager.getConnection(url, properties)
            val driver = SingleConnectionDriver(connection)
            return driver to connection
        }
    }
}
