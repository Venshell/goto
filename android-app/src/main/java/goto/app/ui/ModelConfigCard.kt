package goto.app.ui

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import goto.app.data.EmbeddingSettings
import goto.app.data.LlmSettings
import goto.app.data.Prefs
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.launch
import java.net.HttpURLConnection
import java.net.URL

/**
 * 模型服务配置卡片（手机端内嵌运行 LLM 的入口）。
 *
 * 为什么手机端要单独配：内嵌模式下 App 自己跑记忆引擎，模型端点不能依赖
 * 桌面机的 config.json，必须在手机本地配置。
 */
@Composable
fun ModelConfigCard(
    llm: LlmSettings,
    embedding: EmbeddingSettings,
    vectorDim: Int,
    onChange: (LlmSettings, EmbeddingSettings, Int) -> Unit,
) {
    var llmBase by remember(llm.baseUrl) { mutableStateOf(llm.baseUrl) }
    var llmKey by remember(llm.apiKey) { mutableStateOf(llm.apiKey) }
    var llmModel by remember(llm.model) { mutableStateOf(llm.model) }
    var showKey by remember { mutableStateOf(false) }

    var embBase by remember(embedding.baseUrl) { mutableStateOf(embedding.baseUrl) }
    var embKey by remember(embedding.apiKey) { mutableStateOf(embedding.apiKey) }
    var embModel by remember(embedding.model) { mutableStateOf(embedding.model) }
    var embDim by remember(embedding.dim) { mutableStateOf(embedding.dim.toString()) }
    var showEmbKey by remember { mutableStateOf(false) }

    var testMsg by remember { mutableStateOf<String?>(null) }
    var testing by remember { mutableStateOf(false) }

    fun push() = onChange(
        LlmSettings(llmBase.trim(), llmKey.trim(), llmModel.trim()),
        EmbeddingSettings(embBase.trim(), embKey.trim(), embModel.trim(), embDim.toIntOrNull() ?: 1024),
        embDim.toIntOrNull() ?: 1024,
    )

    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text("模型服务", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
            Text(
                "手机端独立跑记忆引擎时需要配置模型端点（OpenAI 兼容）。纯远程模式可留空。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            // 一键预设
            Text("快速填入", style = MaterialTheme.typography.labelMedium)
            Row(
                Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Prefs.LLM_PRESETS.forEach { (name, base, model) ->
                    AssistChip(
                        onClick = {
                            llmBase = base
                            llmModel = model
                            push()
                        },
                        label = { Text(name, style = MaterialTheme.typography.labelSmall) },
                    )
                }
            }

            HorizontalDivider()

            Text("对话模型", style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.Medium)
            OutlinedTextField(
                value = llmBase,
                onValueChange = { llmBase = it },
                label = { Text("Base URL") },
                placeholder = { Text("http://127.0.0.1:17950/v1") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
            OutlinedTextField(
                value = llmModel,
                onValueChange = { llmModel = it },
                label = { Text("模型名") },
                placeholder = { Text("glm-5.3-flash") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
            OutlinedTextField(
                value = llmKey,
                onValueChange = { llmKey = it },
                label = { Text("API Key（可选）") },
                singleLine = true,
                visualTransformation = if (showKey) VisualTransformation.None else PasswordVisualTransformation(),
                trailingIcon = {
                    TextButton(onClick = { showKey = !showKey }) {
                        Text(if (showKey) "隐藏" else "显示", style = MaterialTheme.typography.labelSmall)
                    }
                },
                modifier = Modifier.fillMaxWidth(),
            )

            HorizontalDivider()

            Text("嵌入模型（可选，用于语义检索）", style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.Medium)
            OutlinedTextField(
                value = embBase,
                onValueChange = { embBase = it },
                label = { Text("Base URL") },
                placeholder = { Text("留空 = 只用全文检索") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
            OutlinedTextField(
                value = embModel,
                onValueChange = { embModel = it },
                label = { Text("模型名") },
                placeholder = { Text("bge-m3") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = embKey,
                    onValueChange = { embKey = it },
                    label = { Text("API Key") },
                    singleLine = true,
                    visualTransformation = if (showEmbKey) VisualTransformation.None else PasswordVisualTransformation(),
                    modifier = Modifier.weight(1f),
                )
                OutlinedTextField(
                    value = embDim,
                    onValueChange = { embDim = it.filter { c -> c.isDigit() }.take(5) },
                    label = { Text("维度") },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    modifier = Modifier.width(100.dp),
                )
            }

            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                Button(onClick = {
                    push()
                    testMsg = "已保存"
                }) { Text("保存模型配置") }

                OutlinedButton(
                    enabled = !testing && llmBase.isNotBlank(),
                    onClick = {
                        testing = true
                        testMsg = null
                        MainScope().launch {
                            testMsg = probeLlm(llmBase.trim(), llmKey.trim(), llmModel.trim())
                            testing = false
                        }
                    },
                ) { Text(if (testing) "测试中…" else "测试连接") }
            }

            testMsg?.let {
                Text(
                    it,
                    style = MaterialTheme.typography.bodySmall,
                    color = if (it.startsWith("连接成功") || it == "已保存") {
                        MaterialTheme.colorScheme.primary
                    } else {
                        MaterialTheme.colorScheme.error
                    },
                )
            }
        }
    }
}

/** 探测 LLM 端点：GET /models 或发一条极短 chat 请求。 */
private fun probeLlm(baseUrl: String, apiKey: String, model: String): String {
    return try {
        val base = baseUrl.trimEnd('/')
        val url = URL("$base/models")
        val conn = (url.openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = 8000
            readTimeout = 8000
            if (apiKey.isNotBlank()) setRequestProperty("Authorization", "Bearer $apiKey")
        }
        val code = conn.responseCode
        conn.disconnect()
        when {
            code in 200..299 -> "连接成功：端点可达（HTTP $code）"
            code == 401 -> "端点可达但鉴权失败（401），请检查 API Key"
            code == 404 -> "端点返回 404，请确认 Base URL 是否含 /v1"
            else -> "端点返回 HTTP $code"
        }
    } catch (e: Exception) {
        "连接失败：${e.message ?: e.javaClass.simpleName}"
    }
}
