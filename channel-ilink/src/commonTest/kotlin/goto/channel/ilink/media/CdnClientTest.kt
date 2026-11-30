package goto.channel.ilink.media

import goto.channel.ilink.protocol.BaseInfoDto
import goto.channel.ilink.protocol.CdnMedia
import goto.channel.ilink.protocol.GetUploadUrlReq
import goto.channel.ilink.protocol.GetUploadUrlResp
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * CdnClient header 契约测试（§3.4 CDN header 契约行）：
 * 上传 URL 拼装、x-encrypted-param 提取、4xx 不重试 / 5xx 重试 3 次、
 * getuploadurl aeskey 为 hex 形态、下载 URL 拼装与解密。
 */
class CdnClientTest {

    private val key16 = ByteArray(16) { (it + 1).toByte() }

    private fun fakeBaseInfo() = BaseInfoDto(channel_version = "2.4.10", bot_agent = "goto/0.1.0")

    private fun newStorage(): MediaStorage = MediaStorage(dataDir = MediaStorageTest.tempDir())

    /** 可编程假 HTTP。 */
    private class FakeCdnHttp(
        var responses: MutableList<FakeOutcome> = mutableListOf(),
    ) : CdnHttp {
        val posts = mutableListOf<Pair<String, ByteArray>>()
        val gets = mutableListOf<String>()

        override suspend fun getBytes(url: String): ByteArray {
            gets.add(url)
            val o = responses.removeFirstOrNull() ?: FakeOutcome(200, emptyMap(), ByteArray(0))
            if (o.error != null) throw RuntimeException(o.error)
            return o.bytes ?: ByteArray(0)
        }

        override suspend fun postBytes(url: String, body: ByteArray): CdnResponse {
            posts.add(url to body)
            val o = responses.removeFirstOrNull() ?: FakeOutcome(200, mapOf("x-encrypted-param" to "ok"), ByteArray(0))
            val status = o.status
            val headers = o.headers
            return CdnResponse(status) { name -> headers[name] }
        }
    }

    private class FakeOutcome(
        val status: Int,
        val headers: Map<String, String> = emptyMap(),
        val bytes: ByteArray? = null,
        val error: String? = null,
    )

    private fun client(
        storage: MediaStorage,
        http: CdnHttp,
        resp: GetUploadUrlResp,
        captured: MutableList<GetUploadUrlReq>,
    ): CdnClient = CdnClient(
        getUploadUrl = { req ->
            captured.add(req)
            resp
        },
        config = CdnConfig(cdnBaseUrl = "https://cdn.example.com/c2c", baseInfo = ::fakeBaseInfo),
        storage = storage,
        http = http,
    )

    // ------------------------------------------------------------------
    // 上传
    // ------------------------------------------------------------------

    @Test
    fun `upload - happy path with upload_param fallback url`() = runTest {
        val storage = newStorage()
        val http = FakeCdnHttp()
        val captured = mutableListOf<GetUploadUrlReq>()
        val local = storage.saveInbound("hello-cdn".encodeToByteArray(), "image/png", null)
        val c = client(storage, http, GetUploadUrlResp(upload_full_url = null, upload_param = "UP%2FPARAM"), captured)

        val result = c.uploadFile(local, UploadMediaTypeValuesCompat.IMAGE, "peer@im.wechat")

        // getuploadurl 请求契约
        assertEquals(1, captured.size)
        val req = captured[0]
        assertEquals(32, req.filekey.length)
        assertTrue(req.filekey.all { it in "0123456789abcdef" }, "filekey must be 32-char lowercase hex")
        assertEquals(32, req.aeskey.length) // aeskey 也是 32 位 hex
        assertTrue(req.aeskey.all { it in "0123456789abcdef" })
        assertEquals(1, req.media_type)
        assertEquals("peer@im.wechat", req.to_user_id)
        assertEquals(9L, req.rawsize)
        assertEquals(32, req.rawfilemd5.length) // md5 hex 长度
        assertEquals(aesEcbPaddedSize(9L), req.filesize) // 密文尺寸公式
        assertEquals(true, req.no_need_thumb)
        assertEquals("2.4.10", req.base_info.channel_version)

        // CDN POST：fallback URL 拼装（upload_param URL 编码后 → %252F? 不，%2F 已是编码 → 再次编码 %252F）
        assertEquals(1, http.posts.size)
        val (url, body) = http.posts[0]
        assertEquals(
            "https://cdn.example.com/c2c/upload?encrypted_query_param=UP%252FPARAM&filekey=${req.filekey}",
            url,
        )
        // body 是密文：解回应等于明文
        val plaintext = AesEcb.decrypt(body, result.aesKeyRaw)
        assertContentEquals("hello-cdn".encodeToByteArray(), plaintext)
        assertEquals(aesEcbPaddedSize(9L), body.size.toLong())

        // 结果字段
        assertEquals("ok", result.downloadEncryptedQueryParam)
        assertEquals(req.filekey, result.filekey)
        assertContentEquals(AesKeyCodec.hexToBytes(req.aeskey), result.aesKeyRaw) // getuploadurl hex ↔ item base64 同钥
        assertEquals(result.aesKeyRaw.encodeBase64(), result.aesKeyBase64)
        assertEquals(9L, result.rawSize)
        assertEquals(aesEcbPaddedSize(9L), result.fileSizeCiphertext)
    }

    @Test
    fun `upload - prefers upload_full_url`() = runTest {
        val storage = newStorage()
        val http = FakeCdnHttp()
        val captured = mutableListOf<GetUploadUrlReq>()
        val local = storage.saveInbound(ByteArray(5), null, null)
        val c = client(
            storage, http,
            GetUploadUrlResp(upload_full_url = "  https://full.example.com/upload?sig=abc  ", upload_param = "IGNORED"),
            captured,
        )
        c.uploadFile(local, 1, "peer")
        // full_url 被 trim 后优先使用
        assertEquals("https://full.example.com/upload?sig=abc", http.posts[0].first)
    }

    @Test
    fun `upload - missing both url fields fails immediately`() = runTest {
        val storage = newStorage()
        val local = storage.saveInbound(ByteArray(5), null, null)
        val c = client(storage, FakeCdnHttp(), GetUploadUrlResp(null, null), mutableListOf())
        val e = assertFailsWith<CdnException> { c.uploadFile(local, 1, "peer") }
        assertTrue(e.message!!.contains("upload_full_url"))
    }

    @Test
    fun `upload - 4xx fails immediately without retry`() = runTest {
        val storage = newStorage()
        val http = FakeCdnHttp(
            responses = mutableListOf(
                FakeOutcome(403, mapOf("x-error-message" to "forbidden detail")),
            ),
        )
        val local = storage.saveInbound(ByteArray(5), null, null)
        val c = client(storage, http, GetUploadUrlResp(null, "P"), mutableListOf())
        val e = assertFailsWith<CdnClientErrorException> { c.uploadFile(local, 1, "peer") }
        assertTrue(e.message!!.contains("403"))
        assertTrue(e.message!!.contains("forbidden detail"))
        assertEquals(1, http.posts.size) // 未重试
    }

    @Test
    fun `upload - 5xx retries up to 3 attempts then fails`() = runTest {
        val storage = newStorage()
        val http = FakeCdnHttp(
            responses = mutableListOf(
                FakeOutcome(500, mapOf("x-error-message" to "boom1")),
                FakeOutcome(502, emptyMap()),
                FakeOutcome(503, mapOf("x-error-message" to "boom3")),
            ),
        )
        val local = storage.saveInbound(ByteArray(5), null, null)
        val c = client(storage, http, GetUploadUrlResp(null, "P"), mutableListOf())
        val e = assertFailsWith<CdnException> { c.uploadFile(local, 1, "peer") }
        assertTrue(e.message!!.contains("3 attempts"), e.message)
        assertEquals(3, http.posts.size) // 总尝试 3 次（UPLOAD_MAX_RETRIES）
    }

    @Test
    fun `upload - 5xx then success on 2nd attempt`() = runTest {
        val storage = newStorage()
        val http = FakeCdnHttp(
            responses = mutableListOf(
                FakeOutcome(500, emptyMap()),
                FakeOutcome(200, mapOf("x-encrypted-param" to "DL-PARAM"), ByteArray(0)),
            ),
        )
        val local = storage.saveInbound(ByteArray(5), null, null)
        val c = client(storage, http, GetUploadUrlResp(null, "P"), mutableListOf())
        val result = c.uploadFile(local, 1, "peer")
        assertEquals("DL-PARAM", result.downloadEncryptedQueryParam)
        assertEquals(2, http.posts.size)
    }

    @Test
    fun `upload - 200 without x-encrypted-param is retryable server error`() = runTest {
        val storage = newStorage()
        val http = FakeCdnHttp(
            responses = mutableListOf(
                FakeOutcome(200, emptyMap()),
                FakeOutcome(200, emptyMap()),
                FakeOutcome(200, mapOf("x-encrypted-param" to "LATE"), ByteArray(0)),
            ),
        )
        val local = storage.saveInbound(ByteArray(5), null, null)
        val c = client(storage, http, GetUploadUrlResp(null, "P"), mutableListOf())
        val result = c.uploadFile(local, 1, "peer")
        assertEquals("LATE", result.downloadEncryptedQueryParam)
        assertEquals(3, http.posts.size)
    }

    @Test
    fun `upload - network error retries then fails`() = runTest {
        val storage = newStorage()
        val http = FakeCdnHttp(
            responses = mutableListOf(
                FakeOutcome(0, error = "net down"),
                FakeOutcome(0, error = "net down"),
                FakeOutcome(0, error = "net down"),
            ),
        )
        val local = storage.saveInbound(ByteArray(5), null, null)
        val c = client(storage, http, GetUploadUrlResp(null, "P"), mutableListOf())
        assertFailsWith<CdnException> { c.uploadFile(local, 1, "peer") }
        assertEquals(3, http.posts.size)
    }

    // ------------------------------------------------------------------
    // 下载
    // ------------------------------------------------------------------

    @Test
    fun `download - fallback url + decrypt with media_aes_key (hex32 form)`() = runTest {
        val storage = newStorage()
        val plaintext = "voice-bytes-here".encodeToByteArray()
        val encrypted = AesEcb.encrypt(plaintext, key16)
        val aesKeyB64 = AesKeyCodec.bytesToHex(key16).encodeToByteArray().encodeBase64() // hex32 形态
        val http = FakeCdnHttp(responses = mutableListOf(FakeOutcome(200, emptyMap(), encrypted)))
        val c = client(storage, http, GetUploadUrlResp(null, null), mutableListOf())

        val media = CdnMedia(encrypt_query_param = "Q P/ARAM", aes_key = aesKeyB64, full_url = null)
        val file = c.downloadMedia(media, imageHexKey = null)!!
        assertEquals(
            "https://cdn.example.com/c2c/download?encrypted_query_param=Q%20P%2FARAM",
            http.gets[0],
        )
        assertEquals(plaintext.size.toLong(), file.sizeBytes)
        assertContentEquals(plaintext, PlatformFiles.readBytes(file.path))
        PlatformFiles.delete(file.path)
    }

    @Test
    fun `download - image hex key takes priority over media_aes_key`() = runTest {
        val storage = newStorage()
        val plaintext = "image-plain".encodeToByteArray()
        val encrypted = AesEcb.encrypt(plaintext, key16)
        // media.aes_key 故意给错钥；image_item.aeskey hex 正确
        val wrongKeyB64 = ByteArray(16) { 9 }.encodeBase64()
        val http = FakeCdnHttp(responses = mutableListOf(FakeOutcome(200, emptyMap(), encrypted)))
        val c = client(storage, http, GetUploadUrlResp(null, null), mutableListOf())

        val media = CdnMedia(encrypt_query_param = "P", aes_key = wrongKeyB64, full_url = null)
        val file = c.downloadMedia(media, imageHexKey = AesKeyCodec.bytesToHex(key16))!!
        assertContentEquals(plaintext, PlatformFiles.readBytes(file.path))
        PlatformFiles.delete(file.path)
    }

    @Test
    fun `download - full_url takes priority`() = runTest {
        val storage = newStorage()
        val http = FakeCdnHttp(responses = mutableListOf(FakeOutcome(200, emptyMap(), "plain".encodeToByteArray())))
        val c = client(storage, http, GetUploadUrlResp(null, null), mutableListOf())
        val media = CdnMedia(encrypt_query_param = "P", aes_key = null, full_url = "https://direct.example.com/f")
        c.downloadBytes(media, null)
        assertEquals("https://direct.example.com/f", http.gets[0])
    }

    @Test
    fun `download - no params returns null`() = runTest {
        val storage = newStorage()
        val c = client(storage, FakeCdnHttp(), GetUploadUrlResp(null, null), mutableListOf())
        assertEquals(null, c.downloadMedia(CdnMedia(), null))
        assertEquals(null, c.downloadBytes(CdnMedia(full_url = " "), null))
    }

    @Test
    fun `download - raw16 base64 key form works (image media_aes_key)`() = runTest {
        val storage = newStorage()
        val plaintext = "raw16-form".encodeToByteArray()
        val encrypted = AesEcb.encrypt(plaintext, key16)
        val http = FakeCdnHttp(responses = mutableListOf(FakeOutcome(200, emptyMap(), encrypted)))
        val c = client(storage, http, GetUploadUrlResp(null, null), mutableListOf())
        val bytes = c.downloadBytes(CdnMedia(encrypt_query_param = "X", aes_key = key16.encodeBase64()), null)!!
        assertContentEquals(plaintext, bytes)
    }

    @Test
    fun `download - cdn 404 throws`() = runTest {
        val storage = newStorage()
        val http = FakeCdnHttp(responses = mutableListOf(FakeOutcome(0, error = "http 404")))
        val c = client(storage, http, GetUploadUrlResp(null, null), mutableListOf())
        assertFailsWith<Exception> {
            c.downloadBytes(CdnMedia(encrypt_query_param = "X", aes_key = key16.encodeBase64()), null)
        }
    }

    // ------------------------------------------------------------------
    // URL 工具
    // ------------------------------------------------------------------

    @Test
    fun `cdn url builders - encode query params`() {
        assertEquals(
            "https://cdn.example.com/c2c/download?encrypted_query_param=a%2Fb%20c",
            buildCdnDownloadUrl("https://cdn.example.com/c2c/", "a/b c"),
        )
        assertEquals(
            "https://cdn.example.com/c2c/upload?encrypted_query_param=p&filekey=fk",
            buildCdnUploadUrl("https://cdn.example.com/c2c/", "p", "fk"),
        )
    }
}

/** 常量重导出（避免测试直接依赖 protocol 包内部命名变化）。 */
object UploadMediaTypeValuesCompat {
    const val IMAGE = 1
}
