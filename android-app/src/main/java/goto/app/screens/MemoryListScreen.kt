package goto.app.screens

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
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
import goto.app.data.MemoryItem
import goto.app.ui.ErrorState
import goto.app.ui.LoadingState
import goto.app.ui.components.MiuixEmptyState
import goto.app.ui.components.MiuixTag
import goto.app.ui.confidenceColor
import goto.app.ui.confidenceLabel
import goto.app.ui.formatTs
import goto.app.ui.kindChipLabel
import goto.app.ui.kindLabel
import goto.app.ui.statusChipLabel
import goto.app.ui.statusLabel
import goto.app.ui.theme.Dimens
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.CardDefaults
import top.yukonga.miuix.kmp.basic.MiuixScrollBehavior
import top.yukonga.miuix.kmp.basic.Scaffold
import top.yukonga.miuix.kmp.basic.ScrollBehavior
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextField
import top.yukonga.miuix.kmp.basic.TopAppBar
import top.yukonga.miuix.kmp.theme.MiuixTheme

/**
 * 记忆浏览（GET /api/memories?peer=&status=&kind=）：
 * 搜索框（客户端过滤 content/tags）+ kind/status 过滤 chips + LazyColumn 记忆卡。
 *
 * MIUIX 改造：
 * - 大标题 TopAppBar + 搜索框（MIUIX TextField，圆角 16dp）
 * - 过滤器从 Material FilterChip 换成 MIUI pill 标签（选中填充主色、未选中淡灰底）
 * - 记忆卡换成 MIUIX Card（方圆形 16dp 圆角、无阴影），元数据行用等宽数字（tnum）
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

    val scrollBehavior: ScrollBehavior = MiuixScrollBehavior()
    val listState = rememberLazyListState()

    Scaffold(
        topBar = {
            TopAppBar(
                title = "记忆",
                subtitle = if (all.isNotEmpty()) "共 ${all.size} 条" else "",
                scrollBehavior = scrollBehavior,
            )
        },
    ) { innerPadding ->
        Column(Modifier.fillMaxWidth()) {
            // ---- 搜索 + 过滤区（跟随顶栏一起滚动时会被顶栏覆盖，故放在 TopAppBar 之外的固定区）----
            Column(Modifier.padding(horizontal = Dimens.PagePadding)) {
                TextField(
                    value = query,
                    onValueChange = { query = it },
                    label = "搜索内容 / 标签",
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                Spacer(Modifier.height(10.dp))
                Row(
                    Modifier.horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    kinds.forEach { k ->
                        FilterPill(
                            text = if (k.isBlank()) "全部类型" else kindChipLabel(k),
                            selected = kind == k,
                            onClick = { kind = k },
                        )
                    }
                }
                Spacer(Modifier.height(8.dp))
                Row(
                    Modifier.horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    statuses.forEach { s ->
                        FilterPill(
                            text = if (s.isBlank()) "全部状态" else statusChipLabel(s),
                            selected = status == s,
                            onClick = { status = s },
                        )
                    }
                }
            }

            when {
                loading && all.isEmpty() -> LoadingState()
                error != null -> ErrorState(error ?: "")
                filtered.isEmpty() -> MiuixEmptyState(
                    title = if (query.isBlank()) "还没有记忆" else "没有匹配的记忆",
                    subtitle = if (query.isBlank()) "对话后记忆会自动沉淀到这里" else "换个关键词或筛选条件试试",
                )
                else -> LazyColumn(
                    state = listState,
                    modifier = Modifier.nestedScroll(scrollBehavior.nestedScrollConnection),
                    contentPadding = PaddingValues(
                        start = Dimens.PagePadding,
                        end = Dimens.PagePadding,
                        top = 12.dp,
                        bottom = 24.dp,
                    ),
                    verticalArrangement = Arrangement.spacedBy(Dimens.CardSpacing),
                ) {
                    items(filtered, key = { it.id }) { m -> MemoryCard(m) { onOpenMemory(m.id) } }
                }
            }
        }
    }
}

/** MIUI pill 筛选标签：选中填充主色实底，未选中淡灰底。 */
@Composable
private fun FilterPill(text: String, selected: Boolean, onClick: () -> Unit) {
    val container = if (selected) {
        MiuixTheme.colorScheme.primary
    } else {
        MiuixTheme.colorScheme.onSurface.copy(alpha = 0.06f)
    }
    val content = if (selected) {
        MiuixTheme.colorScheme.onPrimary
    } else {
        MiuixTheme.colorScheme.onSurfaceVariantSummary
    }
    Card(
        cornerRadius = 999.dp,
        colors = CardDefaults.defaultColors(color = container, contentColor = content),
        onClick = onClick,
    ) {
        Text(
            text = text,
            style = MiuixTheme.textStyles.footnote1,
            color = content,
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 7.dp),
        )
    }
}

@Composable
private fun MemoryCard(m: MemoryItem, onClick: () -> Unit) {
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
                Text(
                    kindLabel(m.kind),
                    style = MiuixTheme.textStyles.body1,
                    modifier = Modifier.weight(1f),
                )
                MiuixTag(confidenceLabel(m.confidence), confidenceColor(m.confidence))
                Spacer(Modifier.padding(horizontal = 3.dp))
                MiuixTag(statusLabel(m.status), MiuixTheme.colorScheme.onSurfaceVariantSummary)
            }
            Text(
                m.content,
                style = MiuixTheme.textStyles.body2,
                maxLines = 3,
                overflow = TextOverflow.Ellipsis,
            )
            if (m.tags.isNotEmpty()) {
                Text(
                    m.tags.joinToString(" · "),
                    style = MiuixTheme.textStyles.footnote2,
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Row(
                horizontalArrangement = Arrangement.SpaceBetween,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(
                    formatTs(m.updatedAt),
                    style = MiuixTheme.textStyles.footnote2,
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                )
                Text(
                    "重要度 %.2f".format(m.importance),
                    style = MiuixTheme.textStyles.footnote2,
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                )
            }
        }
    }
}
