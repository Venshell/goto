package goto.channel.ilink.auth

import goto.channel.LoginState
import goto.channel.ilink.protocol.IlinkEndpoints
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * §2.5 QR 登录状态机表驱动测试（§3.4 测试矩阵：状态转移、刷新计数上限、
 * redirect host 切换、confirmed 必需字段缺失 → FAILED）。
 */
class QrLoginStateMachineTest {

    private val confirmedInput = QrLoginStateMachine.StatusInput(
        status = "confirmed",
        botToken = "TOKEN",
        ilinkBotId = "hex@im.bot",
        baseUrl = "https://real.example.com",
        ilinkUserId = "owner@im.wechat",
    )

    // ------------------------------------------------------------------
    // 单步转移表
    // ------------------------------------------------------------------

    @Test
    fun `wait continues polling`() {
        val m = QrLoginStateMachine()
        assertEquals(LoginStates.Phase.Polling, m.onStatus(QrLoginStateMachine.StatusInput("wait")))
    }

    @Test
    fun `network wait input treated as polling`() {
        val m = QrLoginStateMachine()
        assertEquals(LoginStates.Phase.Polling, m.onStatus(QrLoginStateMachine.StatusInput.NETWORK_WAIT))
    }

    @Test
    fun `scaned enters wait confirm and flags scanned`() {
        val m = QrLoginStateMachine()
        assertEquals(LoginStates.Phase.WaitConfirm, m.onStatus(QrLoginStateMachine.StatusInput("scaned")))
        assertTrue(m.scannedSeen)
    }

    @Test
    fun `scaned after pending verify code clears it`() {
        val m = QrLoginStateMachine()
        m.onStatus(QrLoginStateMachine.StatusInput("need_verifycode"))
        m.provideVerifyCode("123456")
        assertTrue(m.hasPendingVerifyCode())
        assertEquals(LoginStates.Phase.WaitConfirm, m.onStatus(QrLoginStateMachine.StatusInput("scaned")))
        assertFalse(m.hasPendingVerifyCode(), "scaned 应视为验证通过并清除 pending")
    }

    @Test
    fun `need_verifycode requests repoll and reports retry false first`() {
        val m = QrLoginStateMachine()
        val actions = mutableListOf<QrLoginStateMachine.Action>()
        val phase = m.onStatus(QrLoginStateMachine.StatusInput("need_verifycode")) { actions.add(it) }
        assertTrue(phase is LoginStates.Phase.NeedVerifyCode)
        assertFalse((phase as LoginStates.Phase.NeedVerifyCode).retry)
        assertEquals<List<QrLoginStateMachine.Action>>(listOf(QrLoginStateMachine.Action.RepollImmediately), actions)
    }

    @Test
    fun `need_verifycode second time retry true and verify code carried in next poll`() {
        val m = QrLoginStateMachine()
        m.onStatus(QrLoginStateMachine.StatusInput("need_verifycode"))
        m.provideVerifyCode("000000")
        val phase = m.onStatus(QrLoginStateMachine.StatusInput("need_verifycode"))
        assertTrue(phase is LoginStates.Phase.NeedVerifyCode)
        assertTrue((phase as LoginStates.Phase.NeedVerifyCode).retry, "再次 need_verifycode = 上次输错")
        assertEquals("000000", m.currentVerifyCode())
    }

    @Test
    fun `expired refreshes qr within limit`() {
        val m = QrLoginStateMachine()
        val actions = mutableListOf<QrLoginStateMachine.Action>()
        val phase = m.onStatus(QrLoginStateMachine.StatusInput("expired")) { actions.add(it) }
        assertEquals(LoginStates.Phase.QrRefreshing, phase)
        assertEquals<List<QrLoginStateMachine.Action>>(listOf(QrLoginStateMachine.Action.RefreshQrCode), actions)
        assertEquals(2, m.qrRefreshCount)
    }

    @Test
    fun `expired beyond limit fails - max two actual refreshes`() {
        val m = QrLoginStateMachine()
        // 计数器初始 1；先自增再判断 >3 → 第 3 次 expired 时失效。
        m.onStatus(QrLoginStateMachine.StatusInput("expired")) // count=2, 刷新第1次
        m.onStatus(QrLoginStateMachine.StatusInput("expired")) // count=3, 刷新第2次
        val phase = m.onStatus(QrLoginStateMachine.StatusInput("expired")) // count=4 > 3 → FAILED
        assertTrue(phase is LoginStates.Phase.Failed)
        assertEquals(4, m.qrRefreshCount)
    }

    @Test
    fun `verify_code_blocked clears pending and refreshes`() {
        val m = QrLoginStateMachine()
        m.onStatus(QrLoginStateMachine.StatusInput("need_verifycode"))
        m.provideVerifyCode("999")
        val actions = mutableListOf<QrLoginStateMachine.Action>()
        val phase = m.onStatus(QrLoginStateMachine.StatusInput("verify_code_blocked")) { actions.add(it) }
        assertEquals(LoginStates.Phase.QrRefreshing, phase)
        assertFalse(m.hasPendingVerifyCode(), "blocked 需清 pending 配对码")
        assertEquals<List<QrLoginStateMachine.Action>>(listOf(QrLoginStateMachine.Action.RefreshQrCode), actions)
        assertEquals(2, m.qrRefreshCount)
    }

    @Test
    fun `verify_code_blocked beyond limit fails`() {
        val m = QrLoginStateMachine()
        m.onStatus(QrLoginStateMachine.StatusInput("verify_code_blocked"))
        m.onStatus(QrLoginStateMachine.StatusInput("verify_code_blocked"))
        val phase = m.onStatus(QrLoginStateMachine.StatusInput("verify_code_blocked"))
        assertTrue(phase is LoginStates.Phase.Failed)
    }

    @Test
    fun `binded_redirect is success terminal`() {
        val m = QrLoginStateMachine()
        assertEquals(LoginStates.Phase.AlreadyBound, m.onStatus(QrLoginStateMachine.StatusInput("binded_redirect")))
    }

    @Test
    fun `scaned_but_redirect switches polling base`() {
        val m = QrLoginStateMachine()
        assertEquals(
            QrLoginStateMachine.DEFAULT_QR_BASE_URL,
            m.pollingBaseUrl,
        )
        val phase = m.onStatus(
            QrLoginStateMachine.StatusInput("scaned_but_redirect", redirectHost = "idc1.example.com"),
        )
        assertEquals(LoginStates.Phase.WaitConfirm, phase)
        assertEquals("https://idc1.example.com", m.pollingBaseUrl)
    }

    @Test
    fun `scaned_but_redirect without host keeps current base`() {
        val m = QrLoginStateMachine()
        m.onStatus(
            QrLoginStateMachine.StatusInput("scaned_but_redirect", redirectHost = "idc1.example.com"),
        )
        m.onStatus(QrLoginStateMachine.StatusInput("scaned_but_redirect", redirectHost = null))
        assertEquals("https://idc1.example.com", m.pollingBaseUrl, "redirect_host 缺失按原 host 继续")
    }

    @Test
    fun `confirmed success carries all four fields`() {
        val m = QrLoginStateMachine()
        val phase = m.onStatus(confirmedInput)
        assertTrue(phase is LoginStates.Phase.Confirmed)
        phase as LoginStates.Phase.Confirmed
        assertEquals("hex@im.bot", phase.accountId)
        assertEquals("TOKEN", phase.botToken)
        assertEquals("https://real.example.com", phase.baseUrl)
        assertEquals("owner@im.wechat", phase.userId)
    }

    @Test
    fun `confirmed without ilink_bot_id fails`() {
        val m = QrLoginStateMachine()
        val phase = m.onStatus(
            QrLoginStateMachine.StatusInput(
                status = "confirmed",
                botToken = "TOKEN",
                ilinkBotId = null,
            ),
        )
        assertTrue(phase is LoginStates.Phase.Failed)
    }

    @Test
    fun `confirmed without ilink_bot_id fails - null and empty`() {
        val m = QrLoginStateMachine()
        // 上游 JS 语义：!ilink_bot_id 为真（null/空串）→ 失败；空白串是 truthy，视为有效。
        val phaseNull = m.onStatus(
            QrLoginStateMachine.StatusInput(status = "confirmed", botToken = "TOKEN", ilinkBotId = null),
        )
        assertTrue(phaseNull is LoginStates.Phase.Failed)
        val phaseEmpty = m.onStatus(
            QrLoginStateMachine.StatusInput(status = "confirmed", botToken = "TOKEN", ilinkBotId = ""),
        )
        assertTrue(phaseEmpty is LoginStates.Phase.Failed)
    }

    @Test
    fun `unknown status fails and missing status fails`() {
        val m = QrLoginStateMachine()
        assertTrue(m.onStatus(QrLoginStateMachine.StatusInput("banana")) is LoginStates.Phase.Failed)
        assertTrue(m.onStatus(QrLoginStateMachine.StatusInput(null)) is LoginStates.Phase.Failed)
    }

    @Test
    fun `deadline expiry returns timeout`() {
        val m = QrLoginStateMachine()
        assertEquals(LoginStates.Phase.Timeout, m.onDeadlineExpired())
    }

    // ------------------------------------------------------------------
    // 序列场景（表驱动）
    // ------------------------------------------------------------------

    /** 表驱动：场景 → 步骤序列 → 期望终态。 */
    private data class Scenario(
        val name: String,
        val steps: List<QrLoginStateMachine.StatusInput>,
        val expectedTerminal: Class<*>,
    )

    private val scenarios = listOf(
        Scenario(
            "straight confirm",
            listOf(
                QrLoginStateMachine.StatusInput("wait"),
                QrLoginStateMachine.StatusInput("scaned"),
                confirmedInput,
            ),
            LoginStates.Phase.Confirmed::class.java,
        ),
        Scenario(
            "verify code then confirm",
            listOf(
                QrLoginStateMachine.StatusInput("wait"),
                QrLoginStateMachine.StatusInput("need_verifycode"),
                QrLoginStateMachine.StatusInput("scaned"),
                confirmedInput,
            ),
            LoginStates.Phase.Confirmed::class.java,
        ),
        Scenario(
            "one expired then confirm",
            listOf(
                QrLoginStateMachine.StatusInput("expired"),
                QrLoginStateMachine.StatusInput("scaned"),
                confirmedInput,
            ),
            LoginStates.Phase.Confirmed::class.java,
        ),
        Scenario(
            "redirect then confirm",
            listOf(
                QrLoginStateMachine.StatusInput("scaned_but_redirect", redirectHost = "idc9.example.net"),
                QrLoginStateMachine.StatusInput("scaned"),
                confirmedInput,
            ),
            LoginStates.Phase.Confirmed::class.java,
        ),
        Scenario(
            "three expired gives up",
            listOf(
                QrLoginStateMachine.StatusInput("expired"),
                QrLoginStateMachine.StatusInput("expired"),
                QrLoginStateMachine.StatusInput("expired"),
            ),
            LoginStates.Phase.Failed::class.java,
        ),
        Scenario(
            "blocked then blocked then blocked gives up",
            listOf(
                QrLoginStateMachine.StatusInput("verify_code_blocked"),
                QrLoginStateMachine.StatusInput("verify_code_blocked"),
                QrLoginStateMachine.StatusInput("verify_code_blocked"),
            ),
            LoginStates.Phase.Failed::class.java,
        ),
        Scenario(
            "binded redirect terminal",
            listOf(QrLoginStateMachine.StatusInput("wait"), QrLoginStateMachine.StatusInput("binded_redirect")),
            LoginStates.Phase.AlreadyBound::class.java,
        ),
    )

    @Test
    fun `scenario table - drives sequences to expected terminals`() {
        for (scenario in scenarios) {
            val m = QrLoginStateMachine()
            // need_verifycode 场景自动回填一个码（模拟 UI requestVerifyCode）
            var lastPhase: LoginStates.Phase? = null
            for (step in scenario.steps) {
                lastPhase = m.onStatus(step)
                if (lastPhase is LoginStates.Phase.NeedVerifyCode) {
                    m.provideVerifyCode("123456")
                }
            }
            assertTrue(
                scenario.expectedTerminal.isInstance(lastPhase),
                "scenario '${scenario.name}': expected ${scenario.expectedTerminal.simpleName}, got $lastPhase",
            )
        }
    }

    @Test
    fun `scenario detail - redirect scenario switched host`() {
        val m = QrLoginStateMachine()
        m.onStatus(QrLoginStateMachine.StatusInput("scaned_but_redirect", redirectHost = "idc9.example.net"))
        m.onStatus(QrLoginStateMachine.StatusInput("scaned"))
        val phase = m.onStatus(confirmedInput)
        assertTrue(phase is LoginStates.Phase.Confirmed)
        assertEquals("https://idc9.example.net", m.pollingBaseUrl, "轮询 host 保持 redirect 后的值")
    }

    // ------------------------------------------------------------------
    // LoginStates 映射
    // ------------------------------------------------------------------

    @Test
    fun `phase to spi state mapping`() {
        assertEquals(LoginState.QR_READY, LoginStates.toSpiState(LoginStates.Phase.QrReady("x")))
        assertEquals(LoginState.WAIT_SCAN, LoginStates.toSpiState(LoginStates.Phase.Polling))
        assertEquals(LoginState.WAIT_CONFIRM, LoginStates.toSpiState(LoginStates.Phase.WaitConfirm))
        assertEquals(
            LoginState.NEED_VERIFY_CODE,
            LoginStates.toSpiState(LoginStates.Phase.NeedVerifyCode(retry = false)),
        )
        assertEquals(LoginState.QR_REFRESHING, LoginStates.toSpiState(LoginStates.Phase.QrRefreshing))
        assertEquals(LoginState.ALREADY_BOUND, LoginStates.toSpiState(LoginStates.Phase.AlreadyBound))
        assertEquals(
            LoginState.CONFIRMED,
            LoginStates.toSpiState(LoginStates.Phase.Confirmed(null, "a", null, null)),
        )
        assertEquals(LoginState.TIMEOUT, LoginStates.toSpiState(LoginStates.Phase.Timeout))
        assertEquals(LoginState.FAILED, LoginStates.toSpiState(LoginStates.Phase.Failed("boom")))
    }

    // ------------------------------------------------------------------
    // BaseInfo 常量（协议事实锚点）
    // ------------------------------------------------------------------

    @Test
    fun `protocol constants match source of truth`() {
        assertEquals("https://ilinkai.weixin.qq.com", QrLoginStateMachine.DEFAULT_QR_BASE_URL)
        assertEquals(480_000L, QrLoginStateMachine.DEFAULT_TOTAL_DEADLINE_MS)
        assertEquals(5 * 60_000L, QrLoginStateMachine.ACTIVE_LOGIN_TTL_MS)
        assertEquals(3, QrLoginStateMachine().maxQrRefreshCount)
        assertEquals("3", IlinkEndpoints.DEFAULT_BOT_TYPE)
        assertEquals(35_000L, IlinkEndpoints.DEFAULT_LONG_POLL_TIMEOUT_MS)
        assertEquals(15_000L, IlinkEndpoints.DEFAULT_API_TIMEOUT_MS)
        assertEquals(10_000L, IlinkEndpoints.DEFAULT_CONFIG_TIMEOUT_MS)
    }
}
