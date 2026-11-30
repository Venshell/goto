package goto.channel.ilink.tools

import co.touchlab.kermit.Logger
import goto.channel.LoginState
import goto.channel.LoginUiFlow
import goto.channel.QrCode
import goto.channel.ilink.IlinkChannelAdapter
import goto.channel.ilink.IlinkConfig
import kotlinx.coroutines.runBlocking

/**
 * 终端 QR 登录工具（M0 验收步骤 1）。
 *
 * 用法（统一入口）：
 * ```
 * gradle :channel-ilink:run -Pargs=login
 * # 或 java -cp ... goto.channel.ilink.tools.IlinkToolsKt login [dataDir]
 * ```
 *
 * 流程：get_bot_qrcode → 打印二维码链接（提示用手机扫码；可用任意二维码生成器渲染）→
 * 35s 长轮询状态；need_verifycode 时 stdin 读数字配对码；ALREADY_BOUND/CONFIRMED 打印成功；
 * 成功落盘 `{dataDir}/credentials/ilink-account.json` 后退出。
 */
fun runQrLoginCli(args: Array<String>) = runBlocking {
    // 可选第 1 个参数：dataDir 覆盖（默认 IlinkConfig.dataDir = ./data/ilink）
    val config = if (args.isNotEmpty()) IlinkConfig(dataDir = args[0]) else IlinkConfig()
    Logger.withTag("ilink").i { "QR login tool, dataDir=${config.dataDir}" }

    val adapter = IlinkChannelAdapter(config)

    val cli = object : LoginUiFlow {
        @Volatile
        private var cancelled = false

        override suspend fun onQrCode(qr: QrCode) {
            println()
            println("==================================================")
            println("请用微信扫描二维码完成登录。二维码内容（URL）：")
            println(qr.content)
            println("（可将上方链接粘贴到任意二维码生成器渲染后扫码）")
            println("==================================================")
        }

        override suspend fun onState(state: LoginState) {
            when (state) {
                LoginState.QR_READY -> println("[登录] 二维码已生成，等待扫码…")
                LoginState.WAIT_SCAN -> println("[登录] 长轮询中，等待扫码…")
                LoginState.WAIT_CONFIRM -> println("[登录] 已扫码，请在手机上确认登录…")
                LoginState.NEED_VERIFY_CODE -> {} // 配对码提示在 requestVerifyCode 中打印
                LoginState.QR_REFRESHING -> println("[登录] 二维码已过期/验证码被封，正在刷新…")
                LoginState.ALREADY_BOUND -> println("[登录] 该 bot 已绑定，无需重复登录（本地凭据有效）。")
                LoginState.CONFIRMED -> println("[登录] 登录成功！")
                LoginState.TIMEOUT -> println("[登录] 登录超时，请重试。")
                LoginState.FAILED -> println("[登录] 登录失败。")
            }
        }

        override suspend fun requestVerifyCode(retry: Boolean): String {
            if (retry) {
                println("[登录] 上次配对码输入错误，请重新输入。")
            } else {
                println("[登录] 需要数字配对码：请查看手机微信展示的配对码。")
            }
            print("输入配对码 > ")
            System.out.flush()
            val line = readlnOrNull() ?: ""
            return line.trim()
        }

        override fun isCancelled(): Boolean = cancelled
    }

    // Ctrl+C 优雅退出：CLI 登录是短时任务，runLogin 自带 480s deadline；直接 Ctrl+C 终止即可。

    val account = adapter.login(cli)
    if (account != null) {
        println()
        println("登录成功，凭据已写入 ${config.dataDir}/credentials/ilink-account.json")
        println("  account_id   = ${account.accountId}")
        println("  base_url     = ${account.endpointHint ?: "(default)"}")
        println("  owner_peer_id= ${account.ownerPeerId ?: "(none)"}")
        println("现在可以运行 EchoBot：gradle :channel-ilink:run")
    } else {
        println()
        println("登录未完成（已绑定/超时/失败/取消）。如该 bot 此前已绑定，凭据仍然有效，可直接运行 EchoBot。")
    }
}
