package goto.app.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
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
import goto.app.data.EntityItem
import goto.app.data.EntityNodeDto
import goto.app.data.NeighborsResponse
import goto.app.ui.ErrorState
import goto.app.ui.LoadingState
import goto.app.ui.components.MiuixEmptyState
import goto.app.ui.components.MiuixTag
import goto.app.ui.formatTs
import goto.app.ui.theme.Dimens
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.CardDefaults
import top.yukonga.miuix.kmp.basic.IconButton
import top.yukonga.miuix.kmp.basic.MiuixScrollBehavior
import top.yukonga.miuix.kmp.basic.Scaffold
import top.yukonga.miuix.kmp.basic.ScrollBehavior
import top.yukonga.miuix.kmp.basic.SmallTopAppBar
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextField
import top.yukonga.miuix.kmp.basic.TopAppBar
import top.yukonga.miuix.kmp.theme.MiuixTheme

/**
 * 实体网络（GET /api/entities?peer=&query= → GET /api/entities/{id}/neighbors）。
 * M3 简化：不做图渲染，列表 → 详情邻接表（neighbors 节点/边映射成"关系 → 对象"行）。
 *
 * MIUIX 改造：
 * - 列表页大标题 TopAppBar + 搜索框 + MIUIX Card 列表
 * - 详情用小标题 TopAppBar（带返回），邻接关系用分组卡片
 */
@Composable
fun EntityGraphScreen(settings: AppSettings, api: ApiClient) {
    var selectedEntity by remember { mutableStateOf<EntityItem?>(null) }
    val current = selectedEntity
    if (current == null) {
        EntityListScreen(settings, api, onOpen = { selectedEntity = it })
    } else {
        EntityDetailScreen(api, entity = current, onBack = { selectedEntity = null })
    }
}

// ==================== 实体列表 ====================

@Composable
private fun EntityListScreen(settings: AppSettings, api: ApiClient, onOpen: (EntityItem) -> Unit) {
    var entities by remember { mutableStateOf<List<EntityItem>>(emptyList()) }
    var query by remember { mutableStateOf("") }
    var error by remember { mutableStateOf<String?>(null) }
    var loading by remember { mutableStateOf(true) }
    var reload by remember { mutableStateOf(0) }

    // 输入防抖：停 400ms 后再查（服务端 query 参数搜索）
    LaunchedEffect(query, settings.baseUrl) {
        kotlinx.coroutines.delay(400)
        loading = true
        when (val r = api.entities(settings.peer, query = query.ifBlank { null })) {
            is goto.app.data.ApiResult.Ok -> {
                entities = r.data.entities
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
                title = "实体",
                subtitle = if (entities.isNotEmpty()) "共 ${entities.size} 个实体" else "",
                scrollBehavior = scrollBehavior,
            )
        },
    ) { innerPadding ->
        Column(Modifier.fillMaxWidth()) {
            TextField(
                value = query,
                onValueChange = { query = it },
                label = "按名称搜索",
                singleLine = true,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = Dimens.PagePadding),
            )

            when {
                loading && entities.isEmpty() -> LoadingState()
                error != null -> ErrorState(error ?: "")
                entities.isEmpty() -> MiuixEmptyState(
                    title = if (query.isBlank()) "暂无实体" else "无匹配实体",
                    subtitle = if (query.isBlank()) "对话中提到的名称会沉淀为实体" else "换个名称试试",
                )
                else -> LazyColumn(
                    state = listState,
                    modifier = Modifier.nestedScroll(scrollBehavior.nestedScrollConnection),
                    contentPadding = PaddingValues(
                        start = Dimens.PagePadding,
                        end = Dimens.PagePadding,
                        top = 12.dp,
                        bottom = innerPadding.calculateBottomPadding() + 24.dp,
                    ),
                    verticalArrangement = Arrangement.spacedBy(Dimens.CardSpacing),
                ) {
                    items(entities, key = { it.id }) { e ->
                        EntityCard(e) { onOpen(e) }
                    }
                }
            }
        }
    }
}

@Composable
private fun EntityCard(e: EntityItem, onClick: () -> Unit) {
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
                    e.name,
                    style = MiuixTheme.textStyles.body1,
                    modifier = Modifier.weight(1f),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                MiuixTag(e.type, MiuixTheme.colorScheme.primary)
            }
            if (e.aliases.isNotEmpty()) {
                Text(
                    e.aliases.joinToString(" · "),
                    style = MiuixTheme.textStyles.footnote2,
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            e.summary?.let {
                Text(
                    it,
                    style = MiuixTheme.textStyles.footnote1,
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

// ==================== 实体详情（邻接表） ====================

@Composable
private fun EntityDetailScreen(api: ApiClient, entity: EntityItem, onBack: () -> Unit) {
    var graph by remember { mutableStateOf<NeighborsResponse?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var loading by remember { mutableStateOf(true) }

    LaunchedEffect(entity.id) {
        loading = true
        when (val r = api.entityNeighbors(entity.id)) {
            is goto.app.data.ApiResult.Ok -> {
                graph = r.data
                error = null
            }
            is goto.app.data.ApiResult.Err -> error = r.message
        }
        loading = false
    }

    Scaffold(
        topBar = {
            SmallTopAppBar(
                title = entity.name,
                subtitle = "类型 ${entity.type}",
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Text("‹", style = MiuixTheme.textStyles.title1)
                    }
                },
            )
        },
    ) { innerPadding ->
        when {
            loading -> LoadingState()
            error != null -> ErrorState(error ?: "")
            graph == null -> MiuixEmptyState(title = "实体不存在")
            else -> {
                val g = graph!!
                LazyColumn(
                    contentPadding = PaddingValues(
                        start = Dimens.PagePadding,
                        end = Dimens.PagePadding,
                        top = innerPadding.calculateTopPadding() + 8.dp,
                        bottom = innerPadding.calculateBottomPadding() + 24.dp,
                    ),
                    verticalArrangement = Arrangement.spacedBy(Dimens.CardSpacing),
                ) {
                    // 实体自身信息
                    item {
                        Card(
                            modifier = Modifier.fillMaxWidth(),
                            colors = CardDefaults.defaultColors(color = MiuixTheme.colorScheme.surfaceContainer),
                        ) {
                            Column(
                                Modifier.padding(Dimens.CardPadding),
                                verticalArrangement = Arrangement.spacedBy(Dimens.CardInnerSpacing),
                            ) {
                                if (entity.aliases.isNotEmpty()) {
                                    Text(
                                        "别名：${entity.aliases.joinToString("、")}",
                                        style = MiuixTheme.textStyles.footnote1,
                                    )
                                }
                                entity.summary?.let { Text(it, style = MiuixTheme.textStyles.body2) }
                                Text(
                                    "创建于 ${formatTs(entity.createdAt)}",
                                    style = MiuixTheme.textStyles.footnote2,
                                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                                )
                            }
                        }
                    }

                    item {
                        Text(
                            "邻接关系（${g.edges.size}）",
                            style = MiuixTheme.textStyles.footnote1,
                            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                            modifier = Modifier.padding(top = 8.dp),
                        )
                    }

                    if (g.edges.isEmpty()) {
                        item {
                            MiuixEmptyState(title = "无邻接关系", subtitle = "该实体还没有与其他实体建立关联")
                        }
                    } else {
                        val base = g.nodes.associateBy { it.id }
                        val nodeById = g.center?.let { base + (it.id to it) } ?: base
                        items(g.edges, key = { "${it.from}-${it.to}-${it.relation}" }) { edge ->
                            val other = when {
                                edge.from == entity.id -> nodeById[edge.to]
                                edge.to == entity.id -> nodeById[edge.from]
                                else -> null
                            }
                            NeighborRow(edge.relation, other, edge.evidenceMemory)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun NeighborRow(relation: String, other: EntityNodeDto?, evidenceMemory: String?) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.defaultColors(color = MiuixTheme.colorScheme.surfaceContainer),
    ) {
        Row(
            Modifier.padding(Dimens.CardPadding),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(
                Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(3.dp),
            ) {
                Text(
                    other?.name ?: "（未知实体）",
                    style = MiuixTheme.textStyles.body2,
                )
                Text(
                    "关系 $relation",
                    style = MiuixTheme.textStyles.footnote2,
                    color = MiuixTheme.colorScheme.primary,
                )
                evidenceMemory?.let {
                    Text(
                        "证据记忆 $it",
                        style = MiuixTheme.textStyles.footnote2,
                        color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            other?.let { MiuixTag(it.type, MiuixTheme.colorScheme.primary) }
        }
    }
}
