package goto.channel.ilink.media

/**
 * 文件系统访问的最小 expect 面（commonMain 存储/媒体逻辑复用；jvmMain 用 java.io 实现）。
 * module-internal：仅供 media/ 与 store/ 使用。
 */
internal expect object PlatformFiles {
    fun exists(path: String): Boolean
    fun mkdirs(path: String): Boolean
    /** 原子写：先写临时文件再 rename，崩溃时不留半截 JSON。 */
    fun writeBytesAtomic(path: String, bytes: ByteArray)
    fun readBytes(path: String): ByteArray
    fun delete(path: String): Boolean
    fun joinPath(base: String, vararg parts: String): String
    fun basename(path: String): String
    fun sizeOf(path: String): Long
}

/** 当前 epoch 毫秒。 */
internal expect fun nowEpochMs(): Long

/** ISO-8601 UTC 时间戳（如 2026-11-29T15:04:05Z）。 */
internal expect fun nowIsoUtc(): String
