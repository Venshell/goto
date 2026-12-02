package goto.app.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import goto.app.data.ApiClient
import goto.app.data.ApiResult
import goto.app.data.AppSettings
import goto.app.data.Prefs
import goto.app.ui.IlinkLoginCard
import goto.app.ui.ModelConfigCard
import goto.app.ui.InfoCard
import goto.app.ui.LabeledValue
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.launch

/**
 * 设置：BaseUrl 输入（SharedPreferences 持久化）+ peer 标识 + 内嵌/远程模式说明 + 测试连接。
 */
@Composable
fun SettingsScreen(
    settings: AppSettings,
    api: ApiClient,
    onSettingsSaved: (AppSettings) -> Unit,
    onOpenLicenses: () -> Unit = {},
) {
    val context = LocalContext.current
    var baseUrl by remember(settings.baseUrl) { mutableStateOf(settings.baseUrl) }
    var peer by remember(settings.peer) { mutableStateOf(settings.peer) }
    var testResult by remember { mutableStateOf<String?>(null) }
    var testing by remember { mutableStateOf(false) }
    var savedMsg by remember { mutableStateOf<String?>(null) }

    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text("设置", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold)

        IlinkLoginCard()

        ModelConfigCard(
            llm = settings.llm,
            embedding = settings.embedding,
            vectorDim = settings.vectorDim,
            onChange = { llm, emb, dim ->
                val updated = settings.copy(llm = llm, embedding = emb, vectorDim = dim)
                Prefs.save(context, updated.baseUrl, updated.peer, llm, emb, dim)
                onSettingsSaved(updated)
            },
        )

        OutlinedTextField(
            value = baseUrl,
            onValueChange = {
                baseUrl = it
                savedMsg = null
            },
            label = { Text("服务器地址 BaseUrl") },
            supportingText = { Text("内嵌模式 http://127.0.0.1:8718；远程填局域网地址，如 http://192.168.1.10:8718") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )
        OutlinedTextField(
            value = peer,
            onValueChange = {
                peer = it
                savedMsg = null
            },
            label = { Text("peer 标识") },
            supportingText = { Text("API 列表/画像端点的必填参数（如 iLink 账号 ID）") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )

        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(onClick = {
                val normalized = baseUrl.trim().removeSuffix("/")
                Prefs.save(context, normalized, peer.trim())
                api.baseUrl = normalized
                onSettingsSaved(AppSettings(normalized, peer.trim()))
                savedMsg = "已保存"
                testResult = null
            }) {
                Text("保存")
            }
            OutlinedButton(enabled = !testing, onClick = {
                testing = true
                testResult = null
                val probe = ApiClient()
                probe.baseUrl = baseUrl.trim().removeSuffix("/")
                MainScope().launch {
                    testResult = when (val r = probe.status()) {
                        is ApiResult.Ok ->
                            "连接成功：API ${r.data.version}，向量检索${if (r.data.vectorAvailable) "可用" else "不可用"}"
                        is ApiResult.Err -> "连接失败：${r.message}"
                    }
                    probe.close()
                    testing = false
                }
            }) {
                Text(if (testing) "测试中…" else "测试连接")
            }
        }

        savedMsg?.let {
            Text(it, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
        }
        testResult?.let {
            Text(
                it,
                style = MaterialTheme.typography.bodySmall,
                color = if (it.startsWith("连接成功")) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error,
            )
        }

        InfoCard {
            Text("模式说明", style = MaterialTheme.typography.titleSmall)
            LabeledValue("内嵌模式", "App 前台服务内嵌 goto server，地址 127.0.0.1:8718")
            LabeledValue("远程模式", "桌面/服务器运行 goto server，手机连同一局域网访问")
            Text(
                "内嵌模式需在上方「模型服务」配置 LLM 端点；远程模式只需填对 BaseUrl。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }

        // 开源许可：履行 Apache-2.0 声明义务（MIUIX / Compose / Ktor 等）
        OutlinedButton(onClick = onOpenLicenses, modifier = Modifier.fillMaxWidth()) {
            Text("开源许可")
        }
    }
}
