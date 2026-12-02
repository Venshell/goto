package goto.app.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import goto.app.data.EmbeddingSettings
import goto.app.data.LlmSettings
import goto.app.data.Prefs
import goto.app.ui.theme.Dimens
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.launch
import top.yukonga.miuix.kmp.basic.Button
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.CardDefaults
import top.yukonga.miuix.kmp.basic.HorizontalDivider
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextButton
import top.yukonga.miuix.kmp.basic.TextField
import top.yukonga.miuix.kmp.theme.MiuixTheme
import java.net.HttpURLConnection
import java.net.URL

/**
 * 模型服务配置卡片（手机端内嵌运行 LLM 的入口）。
 *
 * 为什么手机端要单独配：内嵌模式下 App 自己跑记忆引擎，模型端点不能依赖
 * 桌面机的 config.json，必须在手机本地配置。
 *
 * MIUIX 改造：整体换成 MIUIX Card + TextField；「快速填入」预设从 Material AssistChip
 * 换成 pill 形自定义标签（库无 Chip，用全圆角 + 淡底，与 MIUI 标签语言一致）。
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

    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.defaultColors(color = MiuixTheme.colorScheme.surfaceContainer),
    ) {
        Column(
            Modifier.padding(Dimens.CardPadding),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text("模型服务", style = MiuixTheme.textStyles.title3)
            Text(
                "手机端独立跑记忆引擎时需要配置模型端点（OpenAI 兼容）。纯远程模式可留空。",
                style = MiuixTheme.textStyles.footnote1,
                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
            )

            // 一键预设（pill 标签）
            Text(
                "快速填入",
                style = MiuixTheme.textStyles.footnote1,
                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
            )
            Row(
                Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Prefs.LLM_PRESETS.forEach { (name, base, model) ->
                    PresetChip(name) {
                        llmBase = base
                        llmModel = model
                        push()
                    }
                }
            }

            MiuixInnerDivider()

            Text("对话模型", style = MiuixTheme.textStyles.body1)
            TextField(
                value = llmBase,
                onValueChange = { llmBase = it },
                label = "Base URL",
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
            TextField(
                value = llmModel,
                onValueChange = { llmModel = it },
                label = "模型名",
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
            TextField(
                value = llmKey,
                onValueChange = { llmKey = it },
                label = "API Key（可选）",
                singleLine = true,
                visualTransformation = if (showKey) VisualTransformation.None else PasswordVisualTransformation(),
                trailingIcon = {
                    TextButton(
                        text = if (showKey) "隐藏" else "显示",
                        onClick = { showKey = !showKey },
                    )
                },
                modifier = Modifier.fillMaxWidth(),
            )

            MiuixInnerDivider()

            Text("嵌入模型（可选，用于语义检索）", style = MiuixTheme.textStyles.body1)
            TextField(
                value = embBase,
                onValueChange = { embBase = it },
                label = "Base URL（留空 = 只用全文检索）",
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
            TextField(
                value = embModel,
                onValueChange = { embModel = it },
                label = "模型名",
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                TextField(
                    value = embKey,
                    onValueChange = { embKey = it },
                    label = "API Key",
                    singleLine = true,
                    visualTransformation = if (showEmbKey) VisualTransformation.None else PasswordVisualTransformation(),
                    modifier = Modifier.weight(1f),
                )
                TextField(
                    value = embDim,
                    onValueChange = { embDim = it.filter { c -> c.isDigit() }.take(5) },
                    label = "维度",
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    modifier = Modifier.width(110.dp),
                )
            }

            Row(
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Button(
                    onClick = {
                        push()
                        testMsg = "已保存"
                    },
                    modifier = Modifier.weight(1f),
                ) { Text("保存配置") }

                TextButton(
                    text = if (testing) "测试中…" else "测试连接",
                    enabled = !testing && llmBase.isNotBlank(),
                    onClick = {
                        testing = true
                        testMsg = null
                        MainScope().launch {
                            testMsg = probeLlm(llmBase.trim(), llmKey.trim(), llmModel.trim())
                            testing = false
                        }
                    },
                    modifier = Modifier.weight(1f),
                )
            }

            testMsg?.let {
                Text(
                    it,
                    style = MiuixTheme.textStyles.footnote1,
                    color = if (it.startsWith("连接成功") || it == "已保存") {
                        MiuixTheme.colorScheme.primary
                    } else {
                        MiuixTheme.colorScheme.error
                    },
                )
            }
        }
    }
}

/** pill 形预设标签：库无 Chip，这里用全圆角 + 主色淡底实现 MIUI 标签形态。 */
@Composable
private fun PresetChip(label: String, onClick: () -> Unit) {
    Box(
        modifier = Modifier
            .clickable(onClick = onClick)
            .background(MiuixTheme.colorScheme.primary.copy(alpha = 0.12f), CircleShape)
            .padding(horizontal = 14.dp, vertical = 7.dp),
    ) {
        Text(
            label,
            style = MiuixTheme.textStyles.footnote1,
            color = MiuixTheme.colorScheme.primary,
        )
    }
}

/** 卡片内分隔线（通栏，与设置页组内线区分：这里卡片本身没有横向内边距）。 */
@Composable
private fun MiuixInnerDivider() {
    HorizontalDivider(
        thickness = Dimens.DividerThickness,
        color = MiuixTheme.colorScheme.onSurface.copy(alpha = Dimens.DividerAlpha),
    )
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
