package goto.channel.ilink.auth

import co.touchlab.kermit.Logger
import goto.channel.ChannelErrorSeverity
import goto.channel.ChannelException
import goto.channel.ilink.protocol.IlinkEndpoints
import goto.channel.ilink.protocol.IlinkHttp
import goto.channel.ilink.protocol.QrCodeResponse
import goto.channel.ilink.protocol.QrStatusResponse

/**
 * QR 登录网络客户端（契约签名）：
 * - [fetchQrCode]：POST get_bot_qrcode?bot_type=3（FIXED_BASE_URL 起点，body 无 base_info）
 * - [pollQrStatus]：GET get_qrcode_status（35s 长轮询；网关错误 → wait 响应，继续轮询）
 *
 * 另提供 [runLogin]：把 [QrLoginStateMachine] 与上述两个调用装配成完整登录循环
 * （1s 轮次间隔、need_verifycode 后立即重轮询、刷新二维码、480s 总 deadline）。
 */
class QrLoginClient(
    private val http: IlinkHttp,
    private val endpoints: IlinkEndpoints,
) {
    private val logger = Logger.withTag("ilink")

    /** 登录成功产物（对齐 login-qr.js waitForWeixinLogin 返回值）。 */
    data class LoginResult(
        val connected: Boolean,
        val alreadyBound: Boolean = false,
        val botToken: String? = null,
        val accountId: String? = null,
        val baseUrl: String? = null,
        val userId: String? = null,
        val message: String,
    )

    /**
     * 获取二维码（从 [baseUrl] 起，默认 FIXED_BASE_URL）。
     * @param localTokens 本地已有账号 bot token（0 或 1 个，最多 10 个），服务端据此识别已绑定
     */
    suspend fun fetchQrCode(localTokens: List<String>, baseUrl: String = QrLoginStateMachine.DEFAULT_QR_BASE_URL): QrCodeResponse =
        endpoints.getBotQrcode(localTokens = localTokens, baseUrl = baseUrl)

    /**
     * 轮询 QR 状态（从 [baseUrl] 起，支持 IDC redirect 切换后的 host）。
     * 客户端 35s 超时 / 网关错误（如 CF 524）→ 返回 `{status="wait"}` 继续轮询（login-qr.js 事实）。
     */
    suspend fun pollQrStatus(qrcode: String, verifyCode: String?, baseUrl: String): QrStatusResponse = try {
        endpoints.pollQrStatus(qrcode = qrcode, verifyCode = verifyCode, baseUrl = baseUrl)
    } catch (e: ChannelException) {
        // 非 2xx（网关错误）与网络错误一律视为 wait；超时亦同。
        logger.w { "pollQRStatus: network/gateway error, will retry: ${e.message}" }
        QrStatusResponse(status = "wait")
    }

    /**
     * 完整登录循环：获取二维码 → 状态机驱动轮询 → 终态。
     *
     * @param ui UI 交互（二维码渲染 / 状态广播 / 配对码收集 / 取消检测）
     * @param localTokens 本地账号 token（识别 binded_redirect）
     * @param nowMs 毫秒时钟（commonMain 无平台 API，必填注入；测试可注入假时钟）
     * @param totalDeadlineMs 总等待 deadline，默认 480000
     * @param sleepMs 轮次间隔挂起（可注入测试；生产为 delay）
     * @param onRefresh 刷新二维码的执行器（重新 get_bot_qrcode）；返回新二维码或 null=失败
     */
    suspend fun runLogin(
        ui: goto.channel.LoginUiFlow,
        localTokens: List<String>,
        nowMs: () -> Long,
        totalDeadlineMs: Long = QrLoginStateMachine.DEFAULT_TOTAL_DEADLINE_MS,
        sleepMs: suspend (Long) -> Unit = { kotlinx.coroutines.delay(it) },
        onRefresh: suspend () -> QrCodeResponse?,
    ): LoginResult {
        val machine = QrLoginStateMachine()
        val deadline = nowMs() + totalDeadlineMs
        var qr: QrCodeResponse = fetchQrCode(localTokens)
        var qrStartedAt = nowMs()
        ui.onQrCode(goto.channel.QrCode(qr.qrcode_img_content.orEmpty()))
        ui.onState(goto.channel.LoginState.QR_READY)

        while (nowMs() < deadline) {
            if (ui.isCancelled()) {
                return LoginResult(connected = false, message = "登录已取消。")
            }
            // 二维码会话 5 分钟 TTL（ACTIVE_LOGIN_TTL_MS）；过期强制刷新（不消耗 expired 计数）
            if (nowMs() - qrStartedAt >= QrLoginStateMachine.ACTIVE_LOGIN_TTL_MS) {
                val refreshed = onRefresh()
                if (refreshed == null) {
                    return LoginResult(connected = false, message = "刷新二维码失败。")
                }
                qr = refreshed
                qrStartedAt = nowMs()
                machine.onQrRefreshed()
                ui.onQrCode(goto.channel.QrCode(qr.qrcode_img_content.orEmpty()))
                ui.onState(goto.channel.LoginState.QR_REFRESHING)
            }
            val resp = pollQrStatus(qr.qrcode.orEmpty(), machine.currentVerifyCode(), machine.pollingBaseUrl)
            val phase = machine.onStatus(
                QrLoginStateMachine.StatusInput(
                    status = resp.status,
                    botToken = resp.bot_token,
                    ilinkBotId = resp.ilink_bot_id,
                    baseUrl = resp.baseurl,
                    ilinkUserId = resp.ilink_user_id,
                    redirectHost = resp.redirect_host,
                ),
            )
            when (phase) {
                is LoginStates.Phase.QrReady -> Unit
                LoginStates.Phase.Polling -> ui.onState(goto.channel.LoginState.WAIT_SCAN)
                LoginStates.Phase.WaitConfirm -> ui.onState(goto.channel.LoginState.WAIT_CONFIRM)
                is LoginStates.Phase.NeedVerifyCode -> {
                    ui.onState(goto.channel.LoginState.NEED_VERIFY_CODE)
                    val code = ui.requestVerifyCode(phase.retry)
                    machine.provideVerifyCode(code)
                    // 立即带 verify_code 重新轮询（跳过 1s sleep）
                    continue
                }
                LoginStates.Phase.QrRefreshing -> {
                    ui.onState(goto.channel.LoginState.QR_REFRESHING)
                    val refreshed = onRefresh()
                    if (refreshed == null) {
                        return LoginResult(connected = false, message = "刷新二维码失败。")
                    }
                    qr = refreshed
                    qrStartedAt = nowMs()
                    machine.onQrRefreshed()
                    ui.onQrCode(goto.channel.QrCode(qr.qrcode_img_content.orEmpty()))
                }
                LoginStates.Phase.AlreadyBound ->
                    return LoginResult(
                        connected = false,
                        alreadyBound = true,
                        message = "已连接过此 OpenClaw，无需重复连接。",
                    )
                is LoginStates.Phase.Confirmed ->
                    return LoginResult(
                        connected = true,
                        botToken = phase.botToken,
                        accountId = phase.accountId,
                        baseUrl = phase.baseUrl,
                        userId = phase.userId,
                        message = "已将此 OpenClaw 连接到微信。",
                    )
                is LoginStates.Phase.Failed -> return LoginResult(connected = false, message = phase.message)
                LoginStates.Phase.Timeout -> return LoginResult(connected = false, message = "登录超时，请重试。")
            }
            sleepMs(QrLoginStateMachine.POLL_INTERVAL_MS)
        }
        return LoginResult(connected = false, message = "登录超时，请重试。")
    }

    companion object {
        /** 非法配置兜底异常（预留：当前 QR 流程无 FATAL 分支）。 */
        fun fatal(message: String, cause: Throwable? = null): ChannelException =
            ChannelException(ChannelErrorSeverity.FATAL, message, cause)
    }
}
