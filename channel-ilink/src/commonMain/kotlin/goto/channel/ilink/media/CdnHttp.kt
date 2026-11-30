package goto.channel.ilink.media

import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.http.HttpHeaders
import io.ktor.http.isSuccess

/**
 * CDN 上传/下载所需的窄 HTTP 面。commonMain 纯接口（跨人依赖最小化），
 * 默认实现 [ktorCdnHttp] 基于 ktor-client。
 *
 * 不依赖 A 的 IlinkHttp：CDN 传输不走 API 网关 header（无 Authorization/iLink-App-Id），
 * 上传仅 `Content-Type: application/octet-stream`（cdn-upload.js 事实）。
 */
interface CdnHttp {
    /** GET 下载：非 2xx 抛 [CdnHttpException]。返回字节数组（content-length 可能缺失）。 */
    suspend fun getBytes(url: String): ByteArray

    /**
     * POST octet-stream 上传：读响应 header（x-encrypted-param / x-error-message），
     * 不解析 body。
     */
    suspend fun postBytes(url: String, body: ByteArray): CdnResponse
}

data class CdnResponse(
    val status: Int,
    val header: (name: String) -> String?,
)

/** 非 2xx 的 CDN 响应。 */
class CdnHttpException(
    val status: Int,
    message: String,
) : Exception(message)

/** ktor 默认实现。 */
fun ktorCdnHttp(client: HttpClient = HttpClient { expectSuccess = false }): CdnHttp =
    object : CdnHttp {
        override suspend fun getBytes(url: String): ByteArray {
            val res: HttpResponse = client.get(url)
            if (!res.status.isSuccess()) {
                throw CdnHttpException(res.status.value, "CDN download ${res.status.value}")
            }
            return res.readRawBytes()
        }

        override suspend fun postBytes(url: String, body: ByteArray): CdnResponse {
            val res: HttpResponse = client.post(url) {
                header(HttpHeaders.ContentType, "application/octet-stream")
                setBody(body)
            }
            val h = res.headers
            return CdnResponse(status = res.status.value) { name -> h[name] }
        }
    }

/** 读取完整 body 字节。 */
internal expect suspend fun HttpResponse.readRawBytes(): ByteArray
