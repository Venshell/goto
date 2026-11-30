package goto.channel.ilink.tools

/**
 * 工具统一入口（M0-CONTRACT：build.gradle.kts 有并行修改冲突风险时的兜底方案）。
 *
 * 用法：
 * ```
 * gradle :channel-ilink:run                       # 默认 echo（EchoBot）
 * gradle :channel-ilink:run -Pargs=login          # QR 登录 CLI
 * # 或 java -cp ... goto.channel.ilink.tools.IlinkToolsKt login [dataDir]
 * #    java -cp ... goto.channel.ilink.tools.IlinkToolsKt echo  [dataDir]
 * ```
 */
fun main(args: Array<String>) {
    val mode = args.firstOrNull()?.lowercase() ?: "echo"
    val rest = args.drop(1).toTypedArray()
    when (mode) {
        "login" -> runQrLoginCli(rest)
        "echo" -> runEchoBot(rest)
        else -> {
            println("用法：IlinkTools login|echo [dataDir]")
            println("  login  终端 QR 登录（落盘凭据后退出）")
            println("  echo   EchoBot（文本原样回发 + 图片回显）")
            kotlin.system.exitProcess(2)
        }
    }
}
