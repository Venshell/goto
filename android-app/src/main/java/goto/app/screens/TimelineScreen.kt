package goto.app.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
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
import goto.app.data.AppSettings
import goto.app.data.MessageItem
import goto.app.data.SessionItem
import goto.app.ui.ErrorState
import goto.app.ui.LoadingState
import goto.app.ui.SmallTag
import goto.app.ui.dataOrNull
import goto.app.ui.formatTs
import goto.app.ui.sessionStateColor
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.launch

/**
 * 时间线（GET /api/sessions?peer= → GET /api/sessions/{id}/messages）：
 * 会话列表（state/时间/summary）→ 点击进入消息回放，inbound 左 / outbound 右气泡。
 */
@Composable
fun TimelineScreen(settings: AppSettings, api: ApiClient) {
    var selectedSession by remember { mutableStateOf<SessionItem?>(null) }
    val current = selectedSession
    if (current == null) {
        SessionListScreen(settings, api, onOpen = { selectedSession = it })
    } else {
        MessageReplayScreen(settings, api, session = current, onBack = { selectedSession = null })
    }
}

// ==================== 会话列表 ====================

@Composable
private fun SessionListScreen(settings: AppSettings, api: ApiClient, onOpen: (SessionItem) -> Unit) {
    var sessions by remember { mutableStateOf<List<SessionItem>>(emptyList()) }
    var error by remember { mutableStateOf<String?>(null) }
    var loading by remember { mutableStateOf(true) }
    var reload by remember { mutableStateOf(0) }

    LaunchedEffect(reload, settings.baseUrl) {
        loading = true
        when (val r = api.sessions(settings.peer)) {
            is goto.app.data.ApiResult.Ok -> {
                sessions = r.data.sessions.sortedByDescending { it.lastMsgAt }
                error = null
            }
            is goto.app.data.ApiResult.Err -> error = r.message
        }
        loading = false
    }

    Column(Modifier.fillMaxSize()) {
        ScreenHeader("会话时间线")
        when {
            loading && sessions.isEmpty() -> LoadingState()
            error != null -> ErrorState(error ?: "")
            sessions.isEmpty() -> EmptyHint("暂无会话")
            else -> LazyColumn(
                contentPadding = androidx.compose.foundation.layout.PaddingValues(16.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                items(sessions, key = { it.id }) { s ->
                    Card(Modifier.fillMaxWidth().clickable { onOpen(s) }) {
                        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                SmallTag(s.state, sessionStateColor(s.state))
                                Spacer(Modifier.padding(4.dp))
                                Text(
                                    "最后消息 ${formatTs(s.lastMsgAt)}",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.weight(1f),
                                )
                                Text("›", style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                            Text(
                                s.summary ?: "（无摘要）",
                                style = MaterialTheme.typography.bodyMedium,
                                maxLines = 2,
                                color = if (s.summary == null) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.onSurface,
                            )
                            Text(
                                "开始于 ${formatTs(s.startedAt)}",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
            }
        }
    }
}

// ==================== 消息回放 ====================

@Composable
private fun MessageReplayScreen(settings: AppSettings, api: ApiClient, session: SessionItem, onBack: () -> Unit) {
    var messages by remember { mutableStateOf<List<MessageItem>>(emptyList()) }
    var error by remember { mutableStateOf<String?>(null) }
    var loading by remember { mutableStateOf(true) }
    var extractMsg by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(session.id) {
        loading = true
        when (val r = api.sessionMessages(session.id)) {
            is goto.app.data.ApiResult.Ok -> {
                messages = r.data.messages
                error = null
            }
            is goto.app.data.ApiResult.Err -> error = r.message
        }
        loading = false
    }

    Column(Modifier.fillMaxSize()) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            androidx.compose.material3.IconButton(onClick = onBack) {
                Text("←", style = MaterialTheme.typography.titleLarge)
            }
            Column(Modifier.weight(1f)) {
                Text("会话回放", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                Text(
                    "${formatTs(session.startedAt)} · ${messages.size} 条消息",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            androidx.compose.material3.TextButton(onClick = {
                MainScope().launch {
                    when (val r = api.triggerExtract(session.id)) {
                        is goto.app.data.ApiResult.Ok -> extractMsg = "已触发记忆提取"
                        is goto.app.data.ApiResult.Err -> extractMsg = "提取失败：${r.message}"
                    }
                }
            }) {
                Text("提取")
            }
        }
        extractMsg?.let {
            Text(
                it,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.primary,
                modifier = Modifier.padding(horizontal = 16.dp),
            )
        }

        when {
            loading -> LoadingState()
            error != null -> ErrorState(error ?: "")
            messages.isEmpty() -> EmptyHint("该会话无消息记录")
            else -> LazyColumn(
                contentPadding = androidx.compose.foundation.layout.PaddingValues(16.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                items(messages, key = { it.id }) { m -> MessageBubble(m) }
            }
        }
    }
}

@Composable
private fun MessageBubble(m: MessageItem) {
    val inbound = m.direction == "inbound"
    Row(
        Modifier.fillMaxWidth(),
        horizontalArrangement = if (inbound) Arrangement.Start else Arrangement.End,
    ) {
        Card(
            colors = CardDefaults.cardColors(
                containerColor = if (inbound) MaterialTheme.colorScheme.surfaceVariant else MaterialTheme.colorScheme.primaryContainer,
            ),
            shape = RoundedCornerShape(
                topStart = if (inbound) 2.dp else 14.dp,
                topEnd = if (inbound) 14.dp else 2.dp,
                bottomStart = 14.dp,
                bottomEnd = 14.dp,
            ),
            modifier = Modifier.widthIn(max = 300.dp),
        ) {
            Column(Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(m.content, style = MaterialTheme.typography.bodyMedium)
                Text(
                    "${if (inbound) "对方" else "我"} · ${formatTs(m.ts)}",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

// ==================== 共用小件 ====================

@Composable
internal fun ScreenHeader(title: String) {
    Text(
        title,
        style = MaterialTheme.typography.titleLarge,
        fontWeight = FontWeight.SemiBold,
        modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
    )
}

@Composable
internal fun EmptyHint(text: String) {
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        Text(text, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}
