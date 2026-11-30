package goto.channel.ilink.store

import goto.channel.ilink.media.PlatformFiles
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerialName
import kotlinx.serialization.json.Json

/**
 * getupdates 游标持久化：`{dataDir}/state/ilink-sync.json`（CHANNEL-DESIGN §2.9）。
 *
 * 崩溃安全约定：buf 持久化先于消息处理（§2.6 成功分支第 2 步）。
 * 对齐上游 `{accountId}.sync.json` 的 `{ get_updates_buf }` 单字段结构。
 */
class UpdatesBufStore(private val dataDir: String) {

    @Serializable
    private data class SyncBufFile(
        @SerialName("get_updates_buf") val getUpdatesBuf: String = "",
    )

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

    /** 加载游标；文件不存在/损坏返回 null（调用方用 "" 起始）。 */
    fun load(): String? {
        if (!PlatformFiles.exists(path)) return null
        return runCatching {
            json.decodeFromString(SyncBufFile.serializer(), PlatformFiles.readBytes(path).decodeToString()).getUpdatesBuf
        }.getOrNull()
    }

    /**
     * 持久化游标（原子写）。buf 为空串时同样落盘（显式重置语义）。
     */
    fun save(getUpdatesBuf: String) {
        PlatformFiles.writeBytesAtomic(
            path,
            json.encodeToString(SyncBufFile.serializer(), SyncBufFile(getUpdatesBuf)).encodeToByteArray(),
        )
    }

    companion object {
        const val FILE_NAME = "ilink-sync.json"
    }
}
