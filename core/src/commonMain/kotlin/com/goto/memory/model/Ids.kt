package com.goto.memory.model

/**
 * 核心标识类型。全部字符串承载，ULID 风格生成保证时间有序。
 * （DESIGN.md §4；MEMORY-DESIGN §1.1 model/ids）
 */
@JvmInline
value class MemoryId(val value: String) {
    override fun toString(): String = value
    companion object {
        fun generate(): MemoryId = MemoryId(newUlid())
    }
}

@JvmInline
value class CorePeerId(val value: String) {
    override fun toString(): String = value
}

@JvmInline
value class SessionId(val value: String) {
    override fun toString(): String = value
    companion object {
        fun generate(): SessionId = SessionId(newUlid())
    }
}

@JvmInline
value class MessageId(val value: String) {
    override fun toString(): String = value
}

@JvmInline
value class EntityId(val value: String) {
    override fun toString(): String = value
    companion object {
        fun generate(): EntityId = EntityId(newUlid())
    }
}

/**
 * 生成 ULID（26 字符 Crockford Base32，时间有序，双形态通用）。
 * 纯 Kotlin 实现，无平台依赖。
 */
fun newUlid(): String {
    val time = System.currentTimeMillis()
    val randomness = kotlin.random.Random.Default.nextBytes(10)
    val bytes = ByteArray(16)
    bytes[0] = ((time shr 40) and 0xFF).toByte()
    bytes[1] = ((time shr 32) and 0xFF).toByte()
    bytes[2] = ((time shr 24) and 0xFF).toByte()
    bytes[3] = ((time shr 16) and 0xFF).toByte()
    bytes[4] = ((time shr 8) and 0xFF).toByte()
    bytes[5] = (time and 0xFF).toByte()
    randomness.copyInto(bytes, 6)
    val encoding = "0123456789ABCDEFGHJKMNPQRSTVWXYZ"
    val sb = StringBuilder(26)
    var bits = 0L
    var rem = 0
    for (byte in bytes) {
        bits = (bits shl 8) or ((byte.toInt() and 0xFF).toLong())
        rem += 8
        while (rem >= 5) {
            sb.append(encoding[((bits shr (rem - 5)) and 0x1F).toInt()])
            rem -= 5
        }
    }
    return sb.toString()
}
