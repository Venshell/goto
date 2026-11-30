package goto.channel.ilink.auth

/**
 * §2.5 QR 登录状态机：纯逻辑、无 IO、可表驱动测试。
 *
 * 输入是 `get_qrcode_status` 响应解析结果（status 字符串 + 可选字段），输出是
 * [LoginStates.Phase]（动作 + 终态结论）。轮询循环本身（sleep 1s、deadline 检查、
 * 调 UI requestVerifyCode）由驱动方（QrLoginClient / adapter）执行。
 *
 * 上游事实（login-qr.js waitForWeixinLogin）：
 * - `wait` → 继续轮询；
 * - `scaned` → 若有 pendingVerifyCode 视为验证通过并清除；进入 WAIT_CONFIRM；
 * - `need_verifycode` → UI 收集配对码（retry = 已有 pending 即上次输错）；存 pending；
 *   立即带 verify_code 重新轮询（驱动方跳过 1s sleep）；
 * - `expired` / `verify_code_blocked` → 刷新计数（初始 1，先自增再判断 >3 放弃，
 *   实际最多刷新 2 次）；blocked 另需清 pending；
 * - `binded_redirect` → 终态 ALREADY_BOUND（不落盘）；
 * - `scaned_but_redirect` → 切换轮询 host 为 https://{redirect_host}（缺失按原 host 继续）；
 * - `confirmed` → 必须含 ilink_bot_id，否则 FAILED；提取四字段 → CONFIRMED；
 * - 客户端 35s 超时 / 网关错误 → 驱动方视为 wait 继续轮询（本状态机不感知）；
 * - 总 deadline 480s 到期 → TIMEOUT（驱动方判定并调用 [onDeadlineExpired]）。
 */
class QrLoginStateMachine {

    /** 刷新上限（login-qr.js `MAX_QR_REFRESH_COUNT`；计数器语义：初始 1，先自增再判断）。 */
    val maxQrRefreshCount: Int = 3

    /** 内部可变会话状态（一个登录会话一个实例；刷新二维码时部分字段重置）。 */
    var pendingVerifyCode: String? = null
        private set

    /** 当前轮询 base host（scaned_but_redirect 切换）。 */
    var pollingBaseUrl: String = DEFAULT_QR_BASE_URL
        private set

    /** 已扫过码（用于驱动方决定是否重复打印；状态机维护其重置语义）。 */
    var scannedSeen: Boolean = false
        private set

    /** 刷新计数器（初始 1；每次 expired/blocked 先自增再判断 > max）。 */
    var qrRefreshCount: Int = 1
        private set

    // ------------------------------------------------------------------
    // 输入模型
    // ------------------------------------------------------------------

    /** `get_qrcode_status` 响应的解析结果（DTO 的最小投影）。 */
    data class StatusInput(
        val status: String?,
        val botToken: String? = null,
        val ilinkBotId: String? = null,
        val baseUrl: String? = null,
        val ilinkUserId: String? = null,
        val redirectHost: String? = null,
    ) {
        companion object {
            /** 客户端 35s 超时 / 网关错误 → 视为 wait（login-qr.js pollQRStatus catch）。 */
            val NETWORK_WAIT = StatusInput(status = "wait")
        }
    }

    // ------------------------------------------------------------------
    // 驱动方回调的动作请求
    // ------------------------------------------------------------------

    /** 状态机要求的动作。 */
    sealed interface Action {
        /** 立即带当前 pending 码重新轮询（跳过 1s sleep）。 */
        data object RepollImmediately : Action

        /** 刷新二维码：重新 get_bot_qrcode，替换 qrcode/img，重置扫码态与 pending。 */
        data object RefreshQrCode : Action
    }

    /**
     * 处理一次轮询结果。
     *
     * @param onAction 状态机不直接执行 IO：need_verifycode / 刷新等动作通过此回调交驱动方
     * @return 本轮结论（含终态）
     */
    fun onStatus(input: StatusInput, onAction: (Action) -> Unit = {}): LoginStates.Phase = when (input.status) {
        "wait" -> onWait()
        "scaned" -> onScaned()
        "need_verifycode" -> onNeedVerifyCode(onAction)
        "expired" -> onExpired(onAction)
        "verify_code_blocked" -> onVerifyCodeBlocked(onAction)
        "binded_redirect" -> LoginStates.Phase.AlreadyBound
        "scaned_but_redirect" -> onScanedButRedirect(input)
        "confirmed" -> onConfirmed(input)
        null -> LoginStates.Phase.Failed("status field missing in get_qrcode_status response")
        else -> LoginStates.Phase.Failed("unknown qrcode status: ${input.status}")
    }

    private fun onWait(): LoginStates.Phase = LoginStates.Phase.Polling

    private fun onScaned(): LoginStates.Phase {
        // 若携带了配对码且服务端返回 scaned，说明验证码正确，清除暂存（login-qr.js）
        if (pendingVerifyCode != null) {
            clearPendingVerifyCode()
        }
        scannedSeen = true
        return LoginStates.Phase.WaitConfirm
    }

    private fun onNeedVerifyCode(onAction: (Action) -> Unit): LoginStates.Phase {
        // 首次进入提示输入；再次进入（已有 pending）说明上次输入错误（retry=true）
        val retry = pendingVerifyCode != null
        // 驱动方需调用 LoginUiFlow.requestVerifyCode(retry) 并回填：
        // 用回调请求 + provideVerifyCode 两段式，保持状态机无 IO。
        onAction(Action.RepollImmediately)
        return LoginStates.Phase.NeedVerifyCode(retry)
    }

    private fun onExpired(onAction: (Action) -> Unit): LoginStates.Phase {
        qrRefreshCount++
        if (qrRefreshCount > maxQrRefreshCount) {
            return LoginStates.Phase.Failed("二维码多次失效，连接流程已停止。请稍后再试。")
        }
        clearPendingVerifyCode()
        resetScanState()
        onAction(Action.RefreshQrCode)
        return LoginStates.Phase.QrRefreshing
    }

    private fun onVerifyCodeBlocked(onAction: (Action) -> Unit): LoginStates.Phase {
        // 清 pending 配对码 + 刷新二维码（计数逻辑与 expired 相同）
        clearPendingVerifyCode()
        qrRefreshCount++
        if (qrRefreshCount > maxQrRefreshCount) {
            return LoginStates.Phase.Failed("多次输入错误，连接流程已停止。请稍后再试。")
        }
        resetScanState()
        onAction(Action.RefreshQrCode)
        return LoginStates.Phase.QrRefreshing
    }

    private fun onScanedButRedirect(input: StatusInput): LoginStates.Phase {
        // 读 redirect_host → 轮询 base 切为 https://{redirect_host}；缺失按原 host 继续
        val host = input.redirectHost
        if (!host.isNullOrEmpty()) {
            pollingBaseUrl = "https://$host"
        }
        return LoginStates.Phase.WaitConfirm
    }

    private fun onConfirmed(input: StatusInput): LoginStates.Phase {
        // 必须含 ilink_bot_id 否则失败（login-qr.js confirmed 分支）
        val botId = input.ilinkBotId
        if (botId.isNullOrEmpty()) {
            return LoginStates.Phase.Failed("登录失败：服务器未返回 ilink_bot_id。")
        }
        return LoginStates.Phase.Confirmed(
            botToken = input.botToken,
            accountId = botId,
            baseUrl = input.baseUrl,
            userId = input.ilinkUserId,
        )
    }

    // ------------------------------------------------------------------
    // 驱动方回填与查询
    // ------------------------------------------------------------------

    /** UI 收集到配对码后回填（need_verifycode 之后）。 */
    fun provideVerifyCode(code: String) {
        pendingVerifyCode = code.trim()
    }

    /** 刷新二维码成功后由驱动方调用：替换轮询 qrcode 已属驱动方数据；这里重置会话新鲜度语义。 */
    fun onQrRefreshed() {
        // 上游 refreshQRCode 会重置 startedAt（5 分钟 TTL）与 scannedPrinted。
        // startedAt 由驱动方维护；状态机只重置扫码可见态。
        resetScanState()
    }

    /** 总 deadline 到期（默认 480s，驱动方计时）→ TIMEOUT。 */
    fun onDeadlineExpired(): LoginStates.Phase = LoginStates.Phase.Timeout

    /** 轮询是否应携带 verify_code（need_verifycode 后为 true）。 */
    fun hasPendingVerifyCode(): Boolean = !pendingVerifyCode.isNullOrEmpty()

    /** 当前待携带的 verify_code（null 表示不带）。 */
    fun currentVerifyCode(): String? = pendingVerifyCode?.takeIf { it.isNotEmpty() }

    private fun clearPendingVerifyCode() {
        pendingVerifyCode = null
    }

    private fun resetScanState() {
        scannedSeen = false
    }

    companion object {
        /** login-qr.js `FIXED_BASE_URL`。 */
        const val DEFAULT_QR_BASE_URL: String = "https://ilinkai.weixin.qq.com"

        /** login-qr.js `ACTIVE_LOGIN_TTL_MS`（二维码会话新鲜度，刷新时重置）。 */
        const val ACTIVE_LOGIN_TTL_MS: Long = 5 * 60_000L

        /** 总等待 deadline 默认值（waitForWeixinLogin opts.timeoutMs）。 */
        const val DEFAULT_TOTAL_DEADLINE_MS: Long = 480_000L

        /** 轮询轮次间 sleep（need_verifycode 后立即重轮询跳过此等待）。 */
        const val POLL_INTERVAL_MS: Long = 1_000L
    }
}
