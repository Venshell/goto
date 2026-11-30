package goto.channel.ilink.auth

import goto.channel.LoginState

/**
 * SPI [LoginState] ↔ 内部状态/事件语义的映射与判定辅助（契约：LoginStates.kt）。
 * 状态机本体在 [QrLoginStateMachine]；这里只做"内部结论 → UI 广播状态"的翻译。
 */
object LoginStates {

    /** 状态机一轮的结论。 */
    sealed interface Phase {
        /** 已拿到二维码（新登录或刷新成功）。 */
        data class QrReady(val content: String) : Phase

        /** 继续轮询（wait 等）。 */
        data object Polling : Phase

        /** 已扫码，等待确认。 */
        data object WaitConfirm : Phase

        /** 请求 UI 收集配对码；retry=true 表示上次输错。 */
        data class NeedVerifyCode(val retry: Boolean) : Phase

        /** 正在刷新二维码（expired / verify_code_blocked 触发且未超次数）。 */
        data object QrRefreshing : Phase

        /** 终态：该 bot 已绑定（成功，无需重复登录，不落盘）。 */
        data object AlreadyBound : Phase

        /** 终态：登录成功。 */
        data class Confirmed(
            val botToken: String?,
            val accountId: String,
            val baseUrl: String?,
            val userId: String?,
        ) : Phase

        /** 终态：总 deadline 到期。 */
        data object Timeout : Phase

        /** 终态：失败（刷新超限/刷新失败/confirmed 缺字段等）。 */
        data class Failed(val message: String) : Phase
    }

    /** Phase → SPI 广播状态。 */
    fun toSpiState(phase: Phase): LoginState? = when (phase) {
        is Phase.QrReady -> LoginState.QR_READY
        Phase.Polling -> LoginState.WAIT_SCAN
        Phase.WaitConfirm -> LoginState.WAIT_CONFIRM
        is Phase.NeedVerifyCode -> LoginState.NEED_VERIFY_CODE
        Phase.QrRefreshing -> LoginState.QR_REFRESHING
        Phase.AlreadyBound -> LoginState.ALREADY_BOUND
        is Phase.Confirmed -> LoginState.CONFIRMED
        Phase.Timeout -> LoginState.TIMEOUT
        is Phase.Failed -> LoginState.FAILED
    }
}
