package goto.app.ui

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import goto.app.AppContainer
import goto.app.service.GotoForegroundService

/**
 * 微信 iLink 登录卡片（手机端接入入口）。
 *
 * 流程：点击登录 → 适配器拉二维码 → 本地 ZXing 渲染 → 微信扫码 → 凭据落盘
 * → 可启动前台服务开始收消息。
 */
@Composable
fun IlinkLoginCard() {
    val context = LocalContext.current
    val controller = remember { AppContainer.loginController(context) }
    val state by controller.ui.collectAsStateWithLifecycle()
    var verifyInput by remember { mutableStateOf("") }
    var serviceRunning by remember { mutableStateOf(false) }

    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text("微信接入（iLink）", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)

            if (AppContainer.hasCredential(context) && !state.running) {
                Text(
                    "已登录。可以启动服务开始收发消息。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.primary,
                )
            }

            // 二维码区
            state.qrContent?.let { qr ->
                Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                    QrCodeImage(qr, sizeDp = 240)
                }
                Text(
                    qr,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.fillMaxWidth(),
                )
                Text(
                    "用微信扫上方二维码（也可复制链接到微信打开）",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            // 配对码输入
            if (state.verifyCodePrompt) {
                OutlinedTextField(
                    value = verifyInput,
                    onValueChange = { verifyInput = it.filter { c -> c.isDigit() }.take(8) },
                    label = { Text("数字配对码") },
                    singleLine = true,
                    isError = state.verifyCodeRetry,
                    supportingText = { Text(if (state.verifyCodeRetry) "上次输入有误，请重试" else "手机上显示的数字") },
                    modifier = Modifier.fillMaxWidth(),
                )
                Button(
                    onClick = {
                        controller.submitVerifyCode(verifyInput)
                        verifyInput = ""
                    },
                    enabled = verifyInput.isNotBlank(),
                ) { Text("提交配对码") }
            }

            state.message?.let { msg ->
                Text(msg, style = MaterialTheme.typography.bodySmall)
            }

            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (!state.running) {
                    Button(onClick = { controller.start() }) {
                        Text(if (AppContainer.hasCredential(context)) "重新登录" else "扫码登录")
                    }
                } else {
                    OutlinedButton(onClick = { controller.cancel() }) { Text("取消") }
                }

                if (AppContainer.hasCredential(context)) {
                    OutlinedButton(onClick = {
                        if (serviceRunning) {
                            GotoForegroundService.stop(context)
                            serviceRunning = false
                        } else {
                            GotoForegroundService.start(context)
                            serviceRunning = true
                        }
                    }) {
                        Text(if (serviceRunning) "停止服务" else "启动服务")
                    }
                }
            }

            Text(
                "登录后凭据保存在手机本地（应用私有目录），不会上传。" +
                    "启动服务后 App 在后台常驻收消息，进程存活期间微信端可正常对话。",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}
