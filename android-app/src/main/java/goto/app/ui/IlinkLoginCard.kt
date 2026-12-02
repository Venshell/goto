package goto.app.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import goto.app.AppContainer
import goto.app.service.GotoForegroundService
import goto.app.ui.theme.Dimens
import top.yukonga.miuix.kmp.basic.Button
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.CardDefaults
import top.yukonga.miuix.kmp.basic.HorizontalDivider
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextButton
import top.yukonga.miuix.kmp.basic.TextField
import top.yukonga.miuix.kmp.theme.MiuixTheme

/**
 * 微信 iLink 登录卡片（手机端接入入口）。
 *
 * 流程：点击登录 → 适配器拉二维码 → 本地 ZXing 渲染 → 微信扫码 → 凭据落盘
 * → 可启动前台服务开始收消息。
 *
 * MIUIX 改造：Material Card → MIUIX Card（方圆形 16dp 圆角、无阴影、surfaceContainer 底）；
 * 输入框换 MIUIX TextField；次要操作（取消/启动服务）用 TextButton 降低视觉权重，
 * 让主操作（扫码登录）保持唯一强调点。
 */
@Composable
fun IlinkLoginCard() {
    val context = LocalContext.current
    val controller = remember { AppContainer.loginController(context) }
    val state by controller.ui.collectAsStateWithLifecycle()
    var verifyInput by remember { mutableStateOf("") }
    var serviceRunning by remember { mutableStateOf(false) }

    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.defaultColors(color = MiuixTheme.colorScheme.surfaceContainer),
    ) {
        Column(
            Modifier.padding(Dimens.CardPadding),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text("微信接入", style = MiuixTheme.textStyles.title3)

            if (AppContainer.hasCredential(context) && !state.running) {
                Text(
                    "已登录。可以启动服务开始收发消息。",
                    style = MiuixTheme.textStyles.footnote1,
                    color = MiuixTheme.colorScheme.primary,
                )
            }

            // 二维码区
            state.qrContent?.let { qr ->
                Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                    QrCodeImage(qr, sizeDp = 240)
                }
                Text(
                    qr,
                    style = MiuixTheme.textStyles.footnote2,
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                    modifier = Modifier.fillMaxWidth(),
                )
                Text(
                    "用微信扫上方二维码（也可复制链接到微信打开）",
                    style = MiuixTheme.textStyles.footnote2,
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                )
            }

            // 配对码输入
            if (state.verifyCodePrompt) {
                TextField(
                    value = verifyInput,
                    onValueChange = { verifyInput = it.filter { c -> c.isDigit() }.take(8) },
                    label = "数字配对码",
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                Text(
                    if (state.verifyCodeRetry) "上次输入有误，请重试" else "手机上显示的数字",
                    style = MiuixTheme.textStyles.footnote2,
                    color = if (state.verifyCodeRetry) {
                        MiuixTheme.colorScheme.error
                    } else {
                        MiuixTheme.colorScheme.onSurfaceVariantSummary
                    },
                )
                Button(
                    onClick = {
                        controller.submitVerifyCode(verifyInput)
                        verifyInput = ""
                    },
                    enabled = verifyInput.isNotBlank(),
                    modifier = Modifier.fillMaxWidth(),
                ) { Text("提交配对码") }
            }

            state.message?.let { msg ->
                Text(msg, style = MiuixTheme.textStyles.footnote1)
            }

            Row(horizontalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.fillMaxWidth()) {
                if (!state.running) {
                    Button(
                        onClick = { controller.start() },
                        modifier = Modifier.weight(1f),
                    ) {
                        Text(if (AppContainer.hasCredential(context)) "重新登录" else "扫码登录")
                    }
                } else {
                    TextButton(
                        text = "取消",
                        onClick = { controller.cancel() },
                        modifier = Modifier.weight(1f),
                    )
                }

                if (AppContainer.hasCredential(context)) {
                    TextButton(
                        text = if (serviceRunning) "停止服务" else "启动服务",
                        onClick = {
                            if (serviceRunning) {
                                GotoForegroundService.stop(context)
                                serviceRunning = false
                            } else {
                                GotoForegroundService.start(context)
                                serviceRunning = true
                            }
                        },
                        modifier = Modifier.weight(1f),
                    )
                }
            }

            HorizontalDivider(
                thickness = Dimens.DividerThickness,
                color = MiuixTheme.colorScheme.onSurface.copy(alpha = Dimens.DividerAlpha),
            )
            Text(
                "登录后凭据保存在手机本地（应用私有目录），不会上传。" +
                    "启动服务后 App 在后台常驻收消息，进程存活期间微信端可正常对话。",
                style = MiuixTheme.textStyles.footnote2,
                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
            )
        }
    }
}
