package com.goto.memory.store

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers

/**
 * Android 侧存储层统一串行调度器（与 jvmMain 的 [DB_SINGLE_THREAD] 同职责同理由）。
 *
 * 为什么仍然必须 parallelism=1：
 * - `AndroidSqliteDriver` 内部对同一 `SupportSQLiteDatabase` 只有一个连接，
 *   SQLDelight 的 `transaction {}`（BEGIN/COMMIT）跑在这条连接上；
 * - 两个协程并发开事务会交叠 → SQLite 报
 *   「cannot start a transaction within a transaction」；
 * - 手写 FTS/向量的 `execSQL` 与 SQLDelight 生成查询共用同一连接，
 *   语句交叠还可能让 FTS 的 delete/insert 配对错乱。
 *
 * 与 JVM 的差异：Android 没有独立的 IO limitedParallelism 常量，
 * 这里同样派生自 Dispatchers.IO（其线程池按需伸缩，限定 1 并发后即串行。
 * 注意：文件/DB 操作不应跑在 Dispatchers.Main 上，故不用 Main）。
 *
 * 单人库吞吐（<10 ops/s 量级）远低于该序列化瓶颈，换取绝对正确性。
 */
@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
val ANDROID_DB_SINGLE_THREAD: CoroutineDispatcher = Dispatchers.IO.limitedParallelism(1)
