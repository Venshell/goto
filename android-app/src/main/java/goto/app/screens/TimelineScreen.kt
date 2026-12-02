package goto.app.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import goto.app.data.ApiClient
import goto.app.data.AppSettings
import goto.app.data.MessageItem
import goto.app.data.SessionItem
import goto.app.ui.ErrorState
import goto.app.ui.LoadingState
import goto.app.ui.components.MiuixEmptyState
import goto.app.ui.components.MiuixTag
import goto.app.ui.formatTs
import goto.app.ui.sessionStateColor
import goto.app.ui.theme.Dimens
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.launch
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.CardDefaults
import top.yukonga.miuix.kmp.basic.IconButton
import top.yukonga.miuix.kmp.basic.MiuixScrollBehavior
import top.yukonga.miuix.kmp.basic.Scaffold
import top.yukonga.miuix.kmp.basic.ScrollBehavior
import top.yukonga.miuix.kmp.basic.SmallTopAppBar
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextButton
import top.yukonga.miuix.kmp.basic.TopAppBar
import top.yukonga.miuix.kmp.theme.MiuixTheme

/**
 * 时间线（GET /api/sessions?peer= → GET /api/sessions/{id}/messages）：
 * 会话列表（state/时间/summary）→ 点击进入消息回放，inbound 左 / outbound 右气泡。
 *
 * MIUIX 改造：
 * - 会话列表用大标题 TopAppBar + MIUIX Card 列表
 * - 消息回放用小标题 TopAppBar（带返回）+ 左右气泡；
 *   气泡圆角改为 MIUI 风格（同侧下角收小，形成"指向说话人"的方向感）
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

    val scrollBehavior: ScrollBehavior = MiuixScrollBehavior()
    val listState = rememberLazyListState()

    Scaffold(
        topBar = {
            TopAppBar(
                title = "时间线",
                subtitle = if (sessions.isNotEmpty()) "共 ${sessions.size} 个会话" else "",
                scrollBehavior = scrollBehavior,
            )
        },
    ) { innerPadding ->
        when {
            loading && sessions.isEmpty() -> LoadingState()
            error != null -> ErrorState(error ?: "")
            sessions.isEmpty() -> MiuixEmptyState(
                title = "暂无会话",
                subtitle = "开始和微信端对话后，会话会出现在这里",
            )
            else -> LazyColumn(
                state = listState,
                modifier = Modifier.nestedScroll(scrollBehavior.nestedScrollConnection),
                contentPadding = PaddingValues(
                    start = Dimens.PagePadding,
                    end = Dimens.PagePadding,
                    top = innerPadding.calculateTopPadding() + 8.dp,
                    bottom = innerPadding.calculateBottomPadding() + 24.dp,
                ),
                verticalArrangement = Arrangement.spacedBy(Dimens.CardSpacing),
            ) {
                items(sessions, key = { it.id }) { s ->
                    SessionCard(s) { onOpen(s) }
                }
            }
        }
    }
}

@Composable
private fun SessionCard(s: SessionItem, onClick: () -> Unit) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.defaultColors(color = MiuixTheme.colorScheme.surfaceContainer),
        onClick = onClick,
    ) {
        Column(
            Modifier.padding(Dimens.CardPadding),
            verticalArrangement = Arrangement.spacedBy(Dimens.CardInnerSpacing),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                MiuixTag(s.state, sessionStateColor(s.state))
                Spacer(Modifier.padding(horizontal = 3.dp))
                Text(
                    formatTs(s.lastMsgAt),
                    style = MiuixTheme.textStyles.footnote2,
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                    modifier = Modifier.weight(1f),
                )
            }
            Text(
                s.summary ?: "（无摘要）",
                style = MiuixTheme.textStyles.body2,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                color = if (s.summary == null) {
                    MiuixTheme.colorScheme.onSurfaceVariantSummary
                } else {
                    MiuixTheme.colorScheme.onSurface
                },
            )
            Text(
                "开始于 ${formatTs(s.startedAt)}",
                style = MiuixTheme.textStyles.footnote2,
                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
            )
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

    Scaffold(
        topBar = {
            SmallTopAppBar(
                title = "会话回放",
                subtitle = "${formatTs(session.startedAt)} · ${messages.size} 条消息",
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Text("‹", style = MiuixTheme.textStyles.title1)
                    }
                },
                actions = {
                    TextButton(
                        text = "提取",
                        onClick = {
                            MainScope().launch {
                                when (val r = api.triggerExtract(session.id)) {
                                    is goto.app.data.ApiResult.Ok -> extractMsg = "已触发记忆提取"
                                    is goto.app.data.ApiResult.Err -> extractMsg = "提取失败：${r.message}"
                                }
                            }
                        },
                    )
                },
            )
        },
    ) { innerPadding ->
        Column(Modifier.fillMaxSize()) {
            extractMsg?.let {
                Text(
                    it,
                    style = MiuixTheme.textStyles.footnote1,
                    color = MiuixTheme.colorScheme.primary,
                    modifier = Modifier.padding(horizontal = Dimens.PagePadding, vertical = 4.dp),
                )
            }

            when {
                loading -> LoadingState()
                error != null -> ErrorState(error ?: "")
                messages.isEmpty() -> MiuixEmptyState(title = "该会话无消息记录")
                else -> LazyColumn(
                    contentPadding = PaddingValues(
                        start = Dimens.PagePadding,
                        end = Dimens.PagePadding,
                        top = innerPadding.calculateTopPadding() + 8.dp,
                        bottom = innerPadding.calculateBottomPadding() + 24.dp,
                    ),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    items(messages, key = { it.id }) { m -> MessageBubble(m) }
                }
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
        // 同侧上角收小（6dp），形成指向说话人的方向感；其余角 16dp 与卡片圆角一致
        val shape = RoundedCornerShape(
            topStart = if (inbound) 6.dp else 16.dp,
            topEnd = if (inbound) 16.dp else 6.dp,
            bottomStart = 16.dp,
            bottomEnd = 16.dp,
        )
        Box(
            modifier = Modifier
                .widthIn(max = 300.dp)
                .background(
                    color = if (inbound) {
                        MiuixTheme.colorScheme.surfaceContainer
                    } else {
                        MiuixTheme.colorScheme.primary
                    },
                    shape = shape,
                )
                .padding(horizontal = 12.dp, vertical = 10.dp),
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                Text(
                    m.content,
                    style = MiuixTheme.textStyles.body2,
                    color = if (inbound) {
                        MiuixTheme.colorScheme.onSurface
                    } else {
                        MiuixTheme.colorScheme.onPrimary
                    },
                )
                Text(
                    "${if (inbound) "对方" else "我"} · ${formatTs(m.ts)}",
                    style = MiuixTheme.textStyles.footnote2,
                    color = if (inbound) {
                        MiuixTheme.colorScheme.onSurfaceVariantSummary
                    } else {
                        MiuixTheme.colorScheme.onPrimary.copy(alpha = 0.7f)
                    },
                )
            }
        }
    }
}
