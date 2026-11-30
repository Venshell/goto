package goto.channel.ilink.media

import co.touchlab.kermit.Logger
import goto.channel.LocalMediaFile
import goto.channel.ilink.protocol.CdnMedia
import goto.channel.ilink.protocol.GetUploadUrlReq
import goto.channel.ilink.protocol.GetUploadUrlResp
import kotlin.random.Random

/**
 * CDN 上传/下载客户端（CHANNEL-DESIGN §2.4；对齐 cdn/upload.js + cdn-upload.js + pic-decrypt.js）。
 *
 * 上传：getuploadurl（aeskey 用 hex 字符串）→ AES-ECB 加密整文件 → POST 密文
 * → 200 读 `x-encrypted-param` header（下载参数）。4xx 立即失败（信息在 `x-error-message`）；
 * 5xx / 网络错误重试最多 3 次（总尝试 3 次，对齐 UPLOAD_MAX_RETRIES）。
 *
 * 下载：full_url 优先；否则 `{cdnBase}/download?encrypted_query_param=...` → AES-ECB 解密。
 *
 * 签名按契约（M0-CONTRACT 跨人接口）：
 *   downloadMedia(media: CdnMedia, imageHexKey: String?): LocalMediaFile
 *   uploadFile(file: LocalMediaFile, mediaType: Int, toUserId: String): UploadResult
 */
class CdnClient(
    /** 获取 CDN 预签名上传地址（POST ilink/bot/getuploadurl）。由装配层提供（A 的 endpoints）。 */
    private val getUploadUrl: suspend (GetUploadUrlReq) -> GetUploadUrlResp,
    private val config: CdnConfig,
    private val storage: MediaStorage,
    private val http: CdnHttp,
    private val random: Random = Random.Default,
) {

    // ------------------------------------------------------------------
    // 上传
    // ------------------------------------------------------------------

    /**
     * 上传本地文件到 CDN 并返回发送 item 所需的全部字段。
     *
     * 流程（upload.js `uploadMediaToCdn`）：
     * 1. 读文件 → MD5 hex → aeskey=16 随机字节 → filekey=16 随机字节 hex(32)
     * 2. getuploadurl（aeskey 以 hex 上送）
     * 3. 整体 AES 加密后 POST
     */
    suspend fun uploadFile(file: LocalMediaFile, mediaType: Int, toUserId: String): UploadResult {
        val plaintext = storage.readFile(file)
        val rawsize = plaintext.size.toLong()
        val rawfilemd5 = md5Hex(plaintext)
        val filesize = aesEcbPaddedSize(rawsize)
        val filekeyBytes = ByteArray(16).also { random.nextBytes(it) }
        val filekey = AesKeyCodec.bytesToHex(filekeyBytes)
        val aesKeyBytes = ByteArray(16).also { random.nextBytes(it) }
        val aeskeyHex = AesKeyCodec.bytesToHex(aesKeyBytes)

        val req = GetUploadUrlReq(
            filekey = filekey,
            media_type = mediaType,
            to_user_id = toUserId,
            rawsize = rawsize,
            rawfilemd5 = rawfilemd5,
            filesize = filesize,
            no_need_thumb = true,
            aeskey = aeskeyHex, // getuploadurl 中为 hex 字符串（与 item 中 base64 形态不同）
            base_info = config.baseInfo(),
        )
        val resp = getUploadUrl(req)
        val uploadFullUrl = resp.upload_full_url?.trim()?.takeIf { it.isNotEmpty() }
        val uploadParam = resp.upload_param?.takeIf { it.isNotEmpty() }
        if (uploadFullUrl == null && uploadParam == null) {
            throw CdnException("getuploadurl returned no upload URL (need upload_full_url or upload_param)")
        }
        val cdnUrl = uploadFullUrl
            ?: buildCdnUploadUrl(config.cdnBaseUrl, uploadParam!!, filekey)

        val downloadParam = postEncryptedWithRetry(cdnUrl, plaintext, aesKeyBytes)
        return UploadResult(
            filekey = filekey,
            downloadEncryptedQueryParam = downloadParam,
            // 发送 item 中 aes_key = base64(raw16)（send.js 形态；非 getuploadurl 的 hex）
            aesKeyRaw = aesKeyBytes,
            aesKeyBase64 = aesKeyBytes.encodeBase64(),
            rawSize = rawsize,
            fileSizeCiphertext = filesize,
        )
    }

    /**
     * POST 密文到 CDN；4xx 立即抛错，5xx/网络错误重试（总尝试 3 次）。
     * 对齐 cdn-upload.js `uploadBufferToCdn`。
     */
    private suspend fun postEncryptedWithRetry(
        cdnUrl: String,
        plaintext: ByteArray,
        aesKey: ByteArray,
    ): String {
        val ciphertext = AesEcb.encrypt(plaintext, aesKey)
        var lastError: Throwable? = null
        var downloadParam: String? = null
        for (attempt in 1..UPLOAD_MAX_RETRIES) {
            try {
                val res = http.postBytes(cdnUrl, ciphertext)
                if (res.status in 400..499) {
                    val errMsg = res.header("x-error-message") ?: "status ${res.status}"
                    throw CdnClientErrorException("CDN upload client error ${res.status}: $errMsg")
                }
                if (res.status != 200) {
                    val errMsg = res.header("x-error-message") ?: "status ${res.status}"
                    throw CdnServerErrorException("CDN upload server error: $errMsg")
                }
                val param = res.header("x-encrypted-param")
                if (param.isNullOrEmpty()) {
                    throw CdnServerErrorException("CDN upload response missing x-encrypted-param header")
                }
                downloadParam = param
                break
            } catch (e: CdnClientErrorException) {
                throw e // 4xx 立即失败（不重试）
            } catch (e: CdnException) {
                throw e // 语义错误（如超限）不重试
            } catch (e: Exception) {
                lastError = e
                LOG.e { "CDN upload attempt $attempt/$UPLOAD_MAX_RETRIES failed: ${e.message}" }
            }
        }
        return downloadParam ?: throw CdnException(
            "CDN upload failed after $UPLOAD_MAX_RETRIES attempts: ${lastError?.message}",
            lastError,
        )
    }

    // ------------------------------------------------------------------
    // 下载
    // ------------------------------------------------------------------

    /**
     * 下载并解密入站媒体，落盘到 inbound 目录。
     *
     * @param media CdnMedia（encrypt_query_param / aes_key / full_url）
     * @param imageHexKey image_item.aeskey（hex 字符串；入站图片特例，优先于 media.aes_key）
     * @param mime 落盘 mime（决定扩展名）；null → octet-stream（装配层可按 item type 传入）。
     * @param suggestedName 原始文件名（file_item.file_name），仅用于扩展名保留。
     * @return 落盘后的本地文件；无下载参数时返回 null（调用方降级为占位文本）。
     *          下载/解密失败抛异常（调用方按 §2.10 降级）。
     */
    suspend fun downloadMedia(
        media: CdnMedia,
        imageHexKey: String? = null,
        mime: String? = null,
        suggestedName: String? = null,
    ): LocalMediaFile? {
        val url = resolveDownloadUrl(media) ?: return null
        val aesKeyBase64: String? = if (imageHexKey != null) {
            AesKeyCodec.resolveImageKey(imageHexKey, media.aes_key)?.encodeBase64()
        } else {
            media.aes_key
        }
        val encrypted = http.getBytes(url)
        if (encrypted.size.toLong() > MAX_INBOUND_MEDIA_BYTES) {
            throw CdnException("inbound media exceeds limit: ${encrypted.size} > $MAX_INBOUND_MEDIA_BYTES")
        }
        val plaintext = if (aesKeyBase64 != null) {
            AesEcb.decrypt(encrypted, AesKeyCodec.parseAesKey(aesKeyBase64))
        } else {
            encrypted // 上游 image 无 key 时按明文下载（media-download.js downloadPlainCdnBuffer）
        }
        return storage.saveInbound(plaintext, mime = mime, suggestedName = suggestedName)
    }

    /**
     * 下载到内存（不解落盘），用于 EchoBot 图片 echo 等场景；null = 无下载参数。
     */
    suspend fun downloadBytes(media: CdnMedia, imageHexKey: String? = null): ByteArray? {
        val url = resolveDownloadUrl(media) ?: return null
        val aesKeyBase64: String? = if (imageHexKey != null) {
            AesKeyCodec.resolveImageKey(imageHexKey, media.aes_key)?.encodeBase64()
        } else {
            media.aes_key
        }
        val encrypted = http.getBytes(url)
        if (encrypted.size.toLong() > MAX_INBOUND_MEDIA_BYTES) {
            throw CdnException("inbound media exceeds limit: ${encrypted.size} > $MAX_INBOUND_MEDIA_BYTES")
        }
        return if (aesKeyBase64 != null) {
            AesEcb.decrypt(encrypted, AesKeyCodec.parseAesKey(aesKeyBase64))
        } else {
            encrypted
        }
    }

    private fun resolveDownloadUrl(media: CdnMedia): String? {
        val full = media.full_url?.trim()?.takeIf { it.isNotEmpty() }
        if (full != null) return full
        val param = media.encrypt_query_param?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        return buildCdnDownloadUrl(config.cdnBaseUrl, param)
    }

    companion object {
        /** cdn-upload.js UPLOAD_MAX_RETRIES：总尝试 3 次。 */
        const val UPLOAD_MAX_RETRIES = 3

        /** media-download.js WEIXIN_MEDIA_MAX_BYTES：入站保存上限 100MB。 */
        const val MAX_INBOUND_MEDIA_BYTES: Long = 100L * 1024 * 1024
    }
}

// ---------------------------------------------------------------------------
// URL 构造（cdn-url.js；ENABLE_CDN_URL_FALLBACK = true 语义）
// ---------------------------------------------------------------------------

fun buildCdnDownloadUrl(cdnBaseUrl: String, encryptedQueryParam: String): String =
    "${cdnBaseUrl.trimEnd('/')}/download?encrypted_query_param=${urlEncode(encryptedQueryParam)}"

fun buildCdnUploadUrl(cdnBaseUrl: String, uploadParam: String, filekey: String): String =
    "${cdnBaseUrl.trimEnd('/')}/upload?encrypted_query_param=${urlEncode(uploadParam)}&filekey=${urlEncode(filekey)}"

/** encodeURIComponent 等价（commonMain 最小实现）。 */
internal fun urlEncode(s: String): String = buildString {
    for (b in s.encodeToByteArray()) {
        val v = b.toInt() and 0xff
        when {
            v in 'a'.code..'z'.code || v in 'A'.code..'Z'.code || v in '0'.code..'9'.code ||
                v == '-'.code || v == '_'.code || v == '.'.code || v == '~'.code -> append(v.toChar())
            else -> append('%').append(HEX_UPPER[v ushr 4]).append(HEX_UPPER[v and 0x0f])
        }
    }
}

private val HEX_UPPER = "0123456789ABCDEF"

// ---------------------------------------------------------------------------
// 结果与异常
// ---------------------------------------------------------------------------

/** 上传结果：sendmessage 媒体 item 构造所需全部字段（§2.4 出站形态）。 */
data class UploadResult(
    val filekey: String,
    /** x-encrypted-param（下载参数）→ media.encrypt_query_param。 */
    val downloadEncryptedQueryParam: String,
    /** 16 字节原始密钥。 */
    val aesKeyRaw: ByteArray,
    /** base64(raw16) → media.aes_key（发送 item 形态）。 */
    val aesKeyBase64: String,
    /** 明文字节数（file_item.len 用十进制字符串）。 */
    val rawSize: Long,
    /** 密文字节数（mid_size / video_size）。 */
    val fileSizeCiphertext: Long,
)

/** CDN 流程失败（不可重试的语义错误）。 */
class CdnException(message: String, cause: Throwable? = null) : Exception(message, cause)

/** CDN 4xx：立即失败，不重试。 */
class CdnClientErrorException(message: String) : Exception(message)

/** CDN 5xx / 缺 header：可重试错误。 */
class CdnServerErrorException(message: String) : Exception(message)

private val LOG = Logger.withTag("ilink")
