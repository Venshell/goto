package com.goto.memory.store

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers

/**
 * 存储层统一串行调度器。
 *
 * 背景：本工程全部 store 实现共享**一条** JDBC 连接（SingleConnectionDriver，
 * 见 DriverFactory.kt 头注）。JDBC Connection 非线程安全，且 SQLDelight 事务
 * （BEGIN/COMMIT）跑在同一物理连接上——两个协程并发开事务会交叠导致
 * SQLite「cannot start a transaction within a transaction」。
 *
 * bot 模式下并发来源真实存在：消息处理协程（poller→turn→落库/检索）与
 * sweep/维护协程（T2/MaintenanceJob）可能同时触发 DB 操作。
 *
 * 修复：所有 store 方法统一调度到 [DB_SINGLE_THREAD]（parallelism=1 的 IO 池切片），
 * 事务天然互斥、语句不交叠。单人库吞吐（<10 ops/s 量级）远低于该序列化瓶颈，
 * 换取绝对正确性（Q1 单人自用约束下的正确取舍）。
 */
@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
val DB_SINGLE_THREAD: CoroutineDispatcher = Dispatchers.IO.limitedParallelism(1)
