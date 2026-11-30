package goto.channel

/** QR 登录状态（UI 广播用）。 */
enum class LoginState {
    /** 二维码已生成。 */
    QR_READY,

    /** 长轮询中，等待扫码。 */
    WAIT_SCAN,

    /** 已扫码，等待手机确认。 */
    WAIT_CONFIRM,

    /** 需要数字配对码（retry=true 表示上次输错）。 */
    NEED_VERIFY_CODE,

    /** 二维码过期/验证码被封，正在刷新。 */
    QR_REFRESHING,

    /** 服务端判定该 bot 已绑定（成功终态，无需重复登录）。 */
    ALREADY_BOUND,

    /** 登录成功。 */
    CONFIRMED,

    TIMEOUT,
    FAILED,
}

/** 二维码展示数据：content 是需要编码为二维码图的字符串。 */
data class QrCode(val content: String)

/**
 * 登录 UI 抽象：适配器发事件，UI 以挂起函数回填输入。
 * 终端 CLI 与 Compose 各自实现同一接口。
 */
interface LoginUiFlow {
    /** UI 渲染二维码 + 备用链接。 */
    suspend fun onQrCode(qr: QrCode)

    /** 状态广播（fire-and-forget）。 */
    suspend fun onState(state: LoginState)

    /** UI 收集数字配对码（挂起等待用户输入）。 */
    suspend fun requestVerifyCode(retry: Boolean): String

    /** UI 侧取消登录。 */
    fun isCancelled(): Boolean
}
