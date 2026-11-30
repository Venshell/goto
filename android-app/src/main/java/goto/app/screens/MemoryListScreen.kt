package goto.app.screens

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.horizontalScroll
import androidx.compose.material3.Card
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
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
import goto.app.data.AppSettings
import goto.app.data.MemoryItem
import goto.app.ui.ErrorState
import goto.app.ui.LoadingState
import goto.app.ui.SmallTag
import goto.app.ui.confidenceColor
import goto.app.ui.confidenceLabel
import goto.app.ui.dataOrNull
import goto.app.ui.formatTs
import goto.app.ui.kindLabel
import goto.app.ui.statusLabel

/**
 * 记忆浏览（GET /api/memories?peer=&status=&kind=）：
 * 搜索框（客户端过滤 content/tags）+ kind/status 过滤 chips + LazyColumn 记忆卡。
 */
@Composable
fun MemoryListScreen(settings: AppSettings, api: ApiClient, onOpenMemory: (String) -> Unit) {
    val kinds = listOf("", "episodic", "semantic", "procedural", "user_model")
    val statuses = listOf("", "active", "superseded", "archived", "deleted")

    var all by remember { mutableStateOf<List<MemoryItem>>(emptyList()) }
    var query by remember { mutableStateOf("") }
    var kind by remember { mutableStateOf("") }
    var status by remember { mutableStateOf("") }
    var error by remember { mutableStateOf<String?>(null) }
    var loading by remember { mutableStateOf(true) }
    var reload by remember { mutableStateOf(0) }

    // kind/status 变化走服务端过滤；纯文本搜索客户端过滤（M1 端点无 q 参数，不发明契约）
    LaunchedEffect(kind, status, reload, settings.baseUrl) {
        loading = true
        error = null
        when (val r = api.memories(settings.peer, status = status.ifBlank { null }, kind = kind.ifBlank { null })) {
            is goto.app.data.ApiResult.Ok -> {
                all = r.data.memories
                error = null
            }
            is goto.app.data.ApiResult.Err -> error = r.message
        }
        loading = false
    }

    val filtered = all.filter { m ->
        (query.isBlank() || m.content.contains(query, ignoreCase = true) || m.tags.any { it.contains(query, ignoreCase = true) })
    }

    Column(Modifier.fillMaxSize()) {
        Column(Modifier.padding(horizontal = 16.dp)) {
            OutlinedTextField(
                value = query,
                onValueChange = { query = it },
                label = { Text("搜索内容/标签") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
            Spacer(Modifier.height(8.dp))
            Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                kinds.forEach { k -> FilterChip(selected = kind == k, onClick = { kind = k }, label = { Text(if (k.isBlank()) "全部类型" else goto.app.ui.kindChipLabel(k)) }) }
            }
            Row(Modifier.padding(top = 4.dp).horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                statuses.forEach { s -> FilterChip(selected = status == s, onClick = { status = s }, label = { Text(if (s.isBlank()) "全部状态" else goto.app.ui.statusChipLabel(s)) }) }
            }
        }

        when {
            loading && all.isEmpty() -> LoadingState()
            error != null -> ErrorState(error ?: "")
            filtered.isEmpty() -> EmptyHint("没有匹配的记忆")
            else -> LazyColumn(
                modifier = Modifier.fillMaxSize(),
                contentPadding = androidx.compose.foundation.layout.PaddingValues(16.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                items(filtered, key = { it.id }) { m -> MemoryCard(m) { onOpenMemory(m.id) } }
            }
        }
    }
}

@Composable
private fun MemoryCard(m: MemoryItem, onClick: () -> Unit) {
    Card(Modifier.fillMaxWidth().clickable(onClick = onClick)) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    goto.app.ui.kindLabel(m.kind),
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.weight(1f),
                )
                SmallTag(goto.app.ui.confidenceLabel(m.confidence), confidenceColor(m.confidence))
                Spacer(Modifier.padding(4.dp))
                SmallTag(goto.app.ui.statusLabel(m.status), MaterialTheme.colorScheme.outline)
            }
            Text(m.content, style = MaterialTheme.typography.bodyMedium, maxLines = 3)
            if (m.tags.isNotEmpty()) {
                Text(
                    "标签：${m.tags.joinToString("、")}",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Row(horizontalArrangement = Arrangement.SpaceBetween, modifier = Modifier.fillMaxWidth()) {
                Text(
                    "更新 ${formatTs(m.updatedAt)}",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Text(
                    "重要度 %.2f".format(m.importance),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}
