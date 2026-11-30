package goto.app.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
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
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import goto.app.data.ApiClient
import goto.app.data.ApiResult
import goto.app.data.AppSettings
import goto.app.data.StatusResponse
import goto.app.ui.ErrorState
import goto.app.ui.InfoCard
import goto.app.ui.LabeledValue
import goto.app.ui.LoadingState
import goto.app.ui.SmallTag

/**
 * 首页状态总览（GET /api/status）：
 * API version / vector_available / 记忆总数（额外拉一次 memories 列表计数，M1 无 count 端点）。
 */
@Composable
fun HomeScreen(settings: AppSettings, api: ApiClient) {
    var status by remember { mutableStateOf<StatusResponse?>(null) }
    var memoryCount by remember { mutableStateOf(-1) }
    var error by remember { mutableStateOf<String?>(null) }
    var loading by remember { mutableStateOf(true) }
    var reload by remember { mutableStateOf(0) }

    LaunchedEffect(reload, settings.baseUrl) {
        loading = true
        error = null
        when (val st = api.status()) {
            is ApiResult.Ok -> status = st.data
            is ApiResult.Err -> error = st.message
        }
        when (val mems = api.memories(settings.peer)) {
            is ApiResult.Ok -> memoryCount = mems.data.memories.size
            is ApiResult.Err -> if (error == null) error = mems.message
        }
        loading = false
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text("goto 管理端", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
        Text(
            "服务器：${settings.baseUrl}",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )

        when {
            loading && status == null -> LoadingState()
            error != null -> Column {
                ErrorState(error ?: "")
                Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                    Button(onClick = { reload++ }) { Text("重试") }
                }
            }
            else -> {
                status?.let { st ->
                    InfoCard {
                        Row(horizontalArrangement = Arrangement.SpaceBetween, modifier = Modifier.fillMaxWidth()) {
                            Text("API 版本", style = MaterialTheme.typography.labelMedium)
                            SmallTag(st.version.ifBlank { "-" }, MaterialTheme.colorScheme.primary)
                        }
                        LabeledValue("向量检索", if (st.vectorAvailable) "可用" else "不可用（FTS 兜底）")
                        LabeledValue(
                            "记忆总数",
                            if (memoryCount >= 0) "$memoryCount 条" else "加载中…",
                        )
                    }
                }
                Card(Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text("使用说明", style = MaterialTheme.typography.titleSmall)
                        Text(
                            "底部导航切换：记忆浏览、会话时间线、实体网络、用户画像、设置。" +
                                "设置页可切换内嵌模式（127.0.0.1:8718）与远程服务器地址。",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
        }
    }
}
