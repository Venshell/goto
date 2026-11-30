package goto.channel.ilink.store

import goto.channel.ilink.media.PlatformFiles
import goto.channel.ilink.media.nowIsoUtc
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/**
 * 凭证存储：`{dataDir}/credentials/ilink-account.json`（CHANNEL-DESIGN §2.9）。
 *
 * M0 采用 `plain-dev`（明文直存 token）；字段结构与 §2.9 一致，
 * `token_cipher`/`key_source` 保留以便 M3 引入 AES-256-GCM / os-keychain 时平滑迁移。
 */
class CredentialStore(private val dataDir: String) {

    @Serializable
    data class StoredCredential(
        /** ilink: ilink_bot_id（如 "hex@im.bot"）。 */
        @SerialName("account_id") val accountId: String,
        /** 登录 confirmed 返回的长期 API base；缺失回退 defaultBaseUrl。 */
        @SerialName("base_url") val baseUrl: String? = null,
        /** ilink: ilink_user_id（扫码绑定者，owner 放行来源）。 */
        @SerialName("owner_peer_id") val ownerPeerId: String? = null,
        /**
         * token 密文。M0 plain-dev 直接存 token 明文；
         * M3 形态为 `aes256gcm:v1:<base64(nonce|ciphertext|tag)>`。
         */
        @SerialName("token_cipher") val tokenCipher: String,
        /** plain-dev | passphrase | os-keychain。 */
        @SerialName("key_source") val keySource: String = KEY_SOURCE_PLAIN_DEV,
        @SerialName("saved_at") val savedAt: String? = null,
    ) {
        companion object {
            const val KEY_SOURCE_PLAIN_DEV = "plain-dev"
            const val KEY_SOURCE_PASSPHRASE = "passphrase"
            const val KEY_SOURCE_OS_KEYCHAIN = "os-keychain"
        }

        /** M0：plain-dev 即明文。 */
        val token: String get() = tokenCipher
    }

    private val json = Json {
        ignoreUnknownKeys = true
        isLenient = true
        prettyPrint = true
        encodeDefaults = true
    }

    private val path: String by lazy {
        val dir = PlatformFiles.joinPath(dataDir, "credentials")
        PlatformFiles.mkdirs(dir)
        PlatformFiles.joinPath(dir, FILE_NAME)
    }

    /** 读取已存凭证；不存在或解析失败返回 null。 */
    fun load(): StoredCredential? {
        if (!PlatformFiles.exists(path)) return null
        return runCatching {
            json.decodeFromString(StoredCredential.serializer(), PlatformFiles.readBytes(path).decodeToString())
        }.getOrNull()
    }

    /** 落盘（原子写）。savedAt 缺省取当前 UTC 时间。 */
    fun save(credential: StoredCredential) {
        val withTs = if (credential.savedAt == null) credential.copy(savedAt = nowIsoUtc()) else credential
        PlatformFiles.writeBytesAtomic(path, json.encodeToString(StoredCredential.serializer(), withTs).encodeToByteArray())
    }

    /** 删除凭证（登出/重绑清理用）。 */
    fun clear(): Boolean = PlatformFiles.delete(path)

    /** 是否存在有效凭证。 */
    fun exists(): Boolean = load() != null

    companion object {
        const val FILE_NAME = "ilink-account.json"
    }
}
