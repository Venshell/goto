package goto.app.login

import android.content.Context
import goto.app.AppContainer
import goto.channel.LoginState
import goto.channel.LoginUiFlow
import goto.channel.QrCode
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume

/**
 * 手机端 iLink 登录控制器。
 *
 * 把 channel-api 的 [LoginUiFlow]（适配器发事件、UI 回填输入）桥接成 Compose 可观测状态：
 * - 适配器推二维码/状态 → 更新 [_state] → Compose 重组渲染
 * - 需要配对码时挂起协程，等 UI 通过 [submitVerifyCode] 回填
 *
 * 单例（AppContainer 持有）：登录流程跨页面存活，切到别的 tab 再回来仍能继续扫码。
 */
class LoginController(private val context: Context) {

    /** 登录卡片的可渲染状态。 */
    data class UiState(
        val running: Boolean = false,
        val qrContent: String? = null,
        val state: LoginState? = null,
        val verifyCodePrompt: Boolean = false,
        val verifyCodeRetry: Boolean = false,
        val message: String? = null,
        val accountId: String? = null,
        val ownerPeerId: String? = null,
        val done: Boolean = false,
    )

    private val _ui = MutableStateFlow(UiState())
    val ui: StateFlow<UiState> = _ui.asStateFlow()

    /** 配对码回填通道（挂起等待 UI 输入）。 */
    private var verifyCodeContinuation: ((String) -> Unit)? = null

    @Volatile
    private var cancelled = false

    /** 发起登录（幂等：已在跑则忽略）。 */
    fun start() {
        if (_ui.value.running) return
        cancelled = false
        _ui.value = UiState(running = true, message = "正在获取二维码…")
        goto.app.AppContainer.launchLoginOn(goto.app.AppContainer.serviceScope, context, this)
    }

    /** 取消登录：适配器侧观察 isCancelled 后中止长轮询。 */
    fun cancel() {
        cancelled = true
        verifyCodeContinuation?.let { runCatching { it("") } }
        verifyCodeContinuation = null
        _ui.value = _ui.value.copy(running = false, message = "已取消", qrContent = null, verifyCodePrompt = false)
    }

    /** UI 提交配对码。 */
    fun submitVerifyCode(code: String) {
        val cont = verifyCodeContinuation ?: return
        verifyCodeContinuation = null
        _ui.value = _ui.value.copy(verifyCodePrompt = false, message = "正在验证…")
        cont(code)
    }

    internal fun isCancelled(): Boolean = cancelled

    internal suspend fun onQrCode(qr: QrCode) {
        _ui.value = _ui.value.copy(qrContent = qr.content, message = "请用微信扫描二维码")
    }

    internal fun onState(state: LoginState) {
        val msg = when (state) {
            LoginState.QR_READY -> "二维码已生成"
            LoginState.WAIT_SCAN -> "等待扫码…"
            LoginState.WAIT_CONFIRM -> "已扫码，请在手机上确认"
            LoginState.NEED_VERIFY_CODE -> "需要输入配对码"
            LoginState.QR_REFRESHING -> "二维码已过期，正在刷新…"
            LoginState.ALREADY_BOUND -> "该账号已绑定"
            LoginState.CONFIRMED -> "登录成功"
            LoginState.TIMEOUT -> "登录超时"
            LoginState.FAILED -> "登录失败"
        }
        _ui.value = _ui.value.copy(state = state, message = msg)
    }

    internal suspend fun requestVerifyCode(retry: Boolean): String =
        suspendCancellableCoroutine { cont ->
            _ui.value = _ui.value.copy(
                verifyCodePrompt = true,
                verifyCodeRetry = retry,
                message = if (retry) "配对码错误，请重新输入" else "请输入手机上的数字配对码",
            )
            verifyCodeContinuation = { code ->
                if (cont.isActive) cont.resume(code)
            }
            cont.invokeOnCancellation { verifyCodeContinuation = null }
        }

    internal fun onSuccess(accountId: String, ownerPeerId: String?) {
        _ui.value = _ui.value.copy(
            running = false,
            done = true,
            accountId = accountId,
            ownerPeerId = ownerPeerId,
            qrContent = null,
            message = "登录成功：$accountId",
        )
    }

    internal fun onFailure(reason: String) {
        _ui.value = _ui.value.copy(running = false, message = "登录失败：$reason")
    }

    internal fun buildFlow(): LoginUiFlow = object : LoginUiFlow {
        override suspend fun onQrCode(qr: QrCode) = this@LoginController.onQrCode(qr)
        override suspend fun onState(state: LoginState) = this@LoginController.onState(state)
        override suspend fun requestVerifyCode(retry: Boolean): String =
            this@LoginController.requestVerifyCode(retry)
        override fun isCancelled(): Boolean = this@LoginController.isCancelled()
    }
}
