package goto.channel.ilink.store

import goto.channel.ilink.media.PlatformFiles
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/**
 * peerId → context_token 映射（CHANNEL-DESIGN §2.7/§2.9）。
 *
 * 落盘 `{dataDir}/state/ilink-context-tokens.json`，内存缓存 + 写穿（write-through）。
 * 每条入站消息的 context_token 更新；出站时 send 优先 OutboundMessage.replyTicket，
 * 缺省查 store（重启后仍能对老用户主动发送）。
 */
class ContextTokenStore(private val dataDir: String) {

    @Serializable
    private data class TokenFile(val tokens: Map<String, String> = emptyMap())

    private val json = Json {
        ignoreUnknownKeys = true
        isLenient = true
        encodeDefaults = true
    }

    private val path: String by lazy {
        val dir = PlatformFiles.joinPath(dataDir, "state")
        PlatformFiles.mkdirs(dir)
        PlatformFiles.joinPath(dir, FILE_NAME)
    }

    private val lock = Any()
    private var cache: MutableMap<String, String>? = null

    private fun map(): MutableMap<String, String> {
        synchronized(lock) {
            cache?.let { return it }
            val loaded = if (PlatformFiles.exists(path)) {
                runCatching {
                    json.decodeFromString(TokenFile.serializer(), PlatformFiles.readBytes(path).decodeToString()).tokens
                }.getOrDefault(emptyMap())
            } else {
                emptyMap()
            }
            return loaded.toMutableMap().also { cache = it }
        }
    }

    /** 写入/覆盖某 peer 的最新 ticket（内存 + 盘）。 */
    fun put(peerId: String, contextToken: String) {
        synchronized(lock) {
            map()[peerId] = contextToken
            flushLocked()
        }
    }

    /** 查询；缺失返回 null。 */
    fun get(peerId: String): String? = synchronized(lock) { map()[peerId] }

    /** 全量只读快照。 */
    fun snapshot(): Map<String, String> = synchronized(lock) { map().toMap() }

    /** 清空（重绑账号时）。 */
    fun clear() {
        synchronized(lock) {
            cache = mutableMapOf()
            flushLocked()
        }
    }

    private fun flushLocked() {
        val m = cache ?: return
        PlatformFiles.writeBytesAtomic(
            path,
            json.encodeToString(TokenFile.serializer(), TokenFile(m.toMap())).encodeToByteArray(),
        )
    }

    companion object {
        const val FILE_NAME = "ilink-context-tokens.json"
    }
}
