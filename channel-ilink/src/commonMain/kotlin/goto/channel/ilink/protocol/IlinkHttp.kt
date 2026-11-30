package goto.channel.ilink.protocol

import co.touchlab.kermit.Logger
import goto.channel.ChannelErrorSeverity
import goto.channel.ChannelException
import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.network.sockets.ConnectTimeoutException
import io.ktor.client.plugins.HttpRequestTimeoutException
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.timeout
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import io.ktor.http.isSuccess
import kotlinx.coroutines.CancellationException

/**
 * HTTP 传输封装（对齐 api.js `apiPostFetch` / `apiGetFetch` / `buildHeaders` / `classifyFetchError`）。
 *
 * 事实（CHANNEL-DESIGN §2.1）：
 * - POST header：Content-Type=application/json、AuthorizationType=ilink_bot_token、
 *   X-WECHAT-UIN（随机 uint32→十进制→base64）、iLink-App-Id、iLink-App-ClientVersion、
 *   SKRouteTag?（配置）、Authorization=Bearer {token}?（仅有 token 时）。
 * - GET header（全插件唯一 GET：QR 状态轮询）：只带 iLink-App-Id / iLink-App-ClientVersion /
 *   SKRouteTag?，**不带** Authorization / AuthorizationType / X-WECHAT-UIN / Content-Type。
 * - 超时三档：35s（长轮询）/ 15s（常规）/ 10s（轻量）。
 * - 非 2xx 抛 ChannelException(RETRYABLE)；错误分类（dns/tcp/tls/timeout）仅日志用。
 */
class IlinkHttp(
    private val client: HttpClient,
    private val config: ConfigAccess,
) {
    /** IlinkHttp 所需的最小配置面（解耦装配层）。 */
    interface ConfigAccess {
        val ilinkAppId: String
        val appVersion: String
        val routeTag: String?
    }

    /** 错误分类结果（仅日志/诊断用）。 */
    enum class ErrorType { TIMEOUT, DNS, TCP, TLS, UNKNOWN }

    data class ClassifiedError(val type: ErrorType, val description: String, val code: String?)

    private val logger = Logger.withTag("ilink")

    /** GET/POST 共享的公共 header（api.js `buildCommonHeaders`）。 */
    private fun commonHeaders(builder: io.ktor.client.request.HttpRequestBuilder) {
        builder.header("iLink-App-Id", config.ilinkAppId)
        builder.header("iLink-App-ClientVersion", BaseInfo.clientVersionHeader(config.appVersion))
        config.routeTag?.takeIf { it.isNotBlank() }?.let { builder.header("SKRouteTag", it) }
    }

    /** POST header（api.js `buildHeaders`）。 */
    private fun postHeaders(builder: io.ktor.client.request.HttpRequestBuilder, token: String?) {
        builder.headers[HttpHeaders.ContentType] = "application/json"
        builder.header("AuthorizationType", "ilink_bot_token")
        builder.header("X-WECHAT-UIN", BaseInfo.randomWechatUin())
        commonHeaders(builder)
        token?.trim()?.takeIf { it.isNotEmpty() }?.let { builder.header(HttpHeaders.Authorization, "Bearer $it") }
    }

    /** 组装 URL：baseUrl 补尾斜杠后与 endpoint 拼接（api.js `ensureTrailingSlash` + URL 语义）。 */
    private fun buildUrl(baseUrl: String, endpoint: String): String {
        val base = if (baseUrl.endsWith("/")) baseUrl else "$baseUrl/"
        return base + endpoint.removePrefix("/")
    }

    /**
     * POST JSON。非 2xx 抛 ChannelException(RETRYABLE)；协程取消透传（外部 abort 语义）。
     * @param timeoutMs null 表示不设客户端超时（api.js 语义）
     */
    suspend fun postJson(
        baseUrl: String,
        endpoint: String,
        body: String,
        token: String?,
        timeoutMs: Long?,
        label: String,
    ): String {
        val url = buildUrl(baseUrl, endpoint)
        try {
            val response: HttpResponse = client.post(url) {
                postHeaders(this, token)
                timeoutMs?.let { timeout { requestTimeoutMillis = it } }
                setBody(body)
            }
            val rawText = response.bodyAsText()
            if (!response.status.isSuccess()) {
                throw ChannelException(ChannelErrorSeverity.RETRYABLE, "$label ${response.status.value}: $rawText")
            }
            return rawText
        } catch (e: ChannelException) {
            throw e
        } catch (e: CancellationException) {
            // ktor 的请求超时异常继承 CancellationException：内部超时不透传，
            // 转为 ChannelException(RETRYABLE)，让 getUpdates 的"超时→空响应"控制流可识别。
            if (isKtorRequestTimeout(e)) {
                throw wrapNetworkError(e, "$label POST", url, timeoutMs)
            }
            throw e
        } catch (e: Throwable) {
            throw wrapNetworkError(e, "$label POST", url, timeoutMs)
        }
    }

    /**
     * GET（QR 状态轮询专用 header 集）。非 2xx 抛 ChannelException(RETRYABLE)。
     * @param timeoutMs null 表示不设客户端超时
     */
    suspend fun get(
        baseUrl: String,
        endpoint: String,
        timeoutMs: Long?,
        label: String,
    ): String {
        val url = buildUrl(baseUrl, endpoint)
        try {
            val response: HttpResponse = client.get(url) {
                commonHeaders(this)
                timeoutMs?.let { timeout { requestTimeoutMillis = it } }
            }
            val rawText = response.bodyAsText()
            if (!response.status.isSuccess()) {
                throw ChannelException(ChannelErrorSeverity.RETRYABLE, "$label ${response.status.value}: $rawText")
            }
            return rawText
        } catch (e: ChannelException) {
            throw e
        } catch (e: CancellationException) {
            // GET（QR 轮询）：内部超时统一转 ChannelException，由 pollQrStatus 归一为 wait。
            if (isKtorRequestTimeout(e)) {
                throw wrapNetworkError(e, "$label GET", url, timeoutMs)
            }
            throw e
        } catch (e: Throwable) {
            throw wrapNetworkError(e, "$label GET", url, timeoutMs)
        }
    }

    /** ktor 请求超时族判定（HttpRequestTimeoutException / ConnectTimeoutException 均为 CancellationException 子类）。 */
    private fun isKtorRequestTimeout(e: Throwable): Boolean =
        e is HttpRequestTimeoutException || e is ConnectTimeoutException

    /** 错误分类（api.js `classifyFetchError` 等价：timeout/dns/tcp/tls）。 */
    fun classify(e: Throwable): ClassifiedError {
        // 走 cause 链找 ktor 超时（wrapNetworkError 会把原异常作为 cause 保留）
        var cur: Throwable? = e
        while (cur != null) {
            if (isKtorRequestTimeout(cur)) {
                return ClassifiedError(ErrorType.TIMEOUT, "request timeout", null)
            }
            cur = cur.cause
        }
        if (e is CancellationException) {
            return ClassifiedError(ErrorType.TIMEOUT, "cancelled", null)
        }
        val cause = e.cause
        val s = (e.message ?: "") + " " + (cause?.toString() ?: "") + " " + (cause?.message ?: "")
        val matched = e.message?.takeIf { it.isNotBlank() } ?: cause?.toString()
        return when {
            s.contains("ENOTFOUND") || s.contains("EAI_AGAIN") || s.contains("getaddrinfo") ||
                s.contains("UnknownHost") ->
                ClassifiedError(ErrorType.DNS, "DNS resolution failed, check DNS configuration", matched)
            s.contains("ECONNREFUSED") || s.contains("Connection refused") ->
                ClassifiedError(ErrorType.TCP, "TCP connection refused", matched)
            s.contains("ETIMEDOUT") || s.contains("ConnectTimeout") || s.contains("ENETUNREACH") ||
                s.contains("EHOSTUNREACH") || s.contains("Network is unreachable") ->
                ClassifiedError(ErrorType.TCP, "TCP connection timeout or unreachable", matched)
            s.contains("SSL") || s.contains("TLS") || s.contains("CERT") || s.contains("UNABLE_TO_VERIFY") ||
                s.contains("DEPTH_ZERO") ->
                ClassifiedError(ErrorType.TLS, "TLS handshake error", matched)
            else -> ClassifiedError(ErrorType.UNKNOWN, "network request failed", matched)
        }
    }

    private fun wrapNetworkError(e: Throwable, label: String, url: String, timeoutMs: Long?): ChannelException {
        val classified = classify(e)
        logger.e {
            "$label fetch failed url=$url timeoutMs=${timeoutMs ?: "none"} " +
                "type=${classified.type} description=${classified.description} error=$e"
        }
        return ChannelException(ChannelErrorSeverity.RETRYABLE, "$label fetch failed: ${classified.description}", e)
    }

    /** 共享客户端工厂：CIO 引擎 + 超时插件。 */
    companion object {
        fun defaultHttpClient(): HttpClient = HttpClient(CIO) {
            expectSuccess = false
            install(HttpTimeout)
        }
    }
}
