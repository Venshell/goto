package goto.app.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import goto.app.data.ApiClient
import goto.app.data.MemoryDetailResponse
import goto.app.data.VersionRecordDto
import goto.app.ui.ErrorState
import goto.app.ui.LoadingState
import goto.app.ui.components.MiuixEmptyState
import goto.app.ui.components.MiuixGroup
import goto.app.ui.components.MiuixRowContent
import goto.app.ui.components.MiuixTag
import goto.app.ui.confidenceColor
import goto.app.ui.confidenceLabel
import goto.app.ui.formatTs
import goto.app.ui.kindLabel
import goto.app.ui.theme.Dimens
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.CardDefaults
import top.yukonga.miuix.kmp.basic.IconButton
import top.yukonga.miuix.kmp.basic.Scaffold
import top.yukonga.miuix.kmp.basic.SmallTopAppBar
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme

/**
 * 记忆详情（GET /api/memories/{id}）：
 * 内容/可信度 → 来源列表（excerpt + ts）→ 版本链时间线（version_no + content + change_kind）→ 冲突标注。
 * 冲突标注推断自版本链：存在 conflict_resolved 版本即标记，并列出被 superseded 前的旧内容。
 *
 * MIUIX 改造：
 * - 小标题 TopAppBar（带返回）+ LazyColumn 分组
 * - 顶部内容卡用 pill 标签展示 kind/confidence
 * - 来源/版本链用分组卡片 + 时间线轴（圆点 + 细竖线，线宽 0.5dp 保持 MIUI 的轻盈感）
 */
@Composable
fun MemoryDetailScreen(memoryId: String, api: ApiClient, onBack: () -> Unit) {
    var detail by remember { mutableStateOf<MemoryDetailResponse?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var loading by remember { mutableStateOf(true) }

    LaunchedEffect(memoryId) {
        loading = true
        when (val r = api.memory(memoryId)) {
            is goto.app.data.ApiResult.Ok -> {
                detail = r.data
                error = null
            }
            is goto.app.data.ApiResult.Err -> error = r.message
        }
        loading = false
    }

    Scaffold(
        topBar = {
            SmallTopAppBar(
                title = "记忆详情",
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
            detail == null -> MiuixEmptyState(title = "未找到该记忆")
            else -> DetailBody(
                d = detail!!,
                contentPadding = PaddingValues(
                    start = Dimens.PagePadding,
                    end = Dimens.PagePadding,
                    top = innerPadding.calculateTopPadding() + 8.dp,
                    bottom = innerPadding.calculateBottomPadding() + 24.dp,
                ),
            )
        }
    }
}

@Composable
private fun DetailBody(d: MemoryDetailResponse, contentPadding: PaddingValues) {
    LazyColumn(
        contentPadding = contentPadding,
        verticalArrangement = Arrangement.spacedBy(Dimens.CardSpacing),
    ) {
        // ---- 内容 ----
        item {
            Card(
                modifier = Modifier.fillMaxWidth(),
                colors = CardDefaults.defaultColors(color = MiuixTheme.colorScheme.surfaceContainer),
            ) {
                Column(
                    Modifier.padding(Dimens.CardPadding),
                    verticalArrangement = Arrangement.spacedBy(Dimens.CardInnerSpacing),
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        MiuixTag(kindLabel(d.kind), MiuixTheme.colorScheme.primary)
                        Spacer(Modifier.width(6.dp))
                        MiuixTag(confidenceLabel(d.confidence), confidenceColor(d.confidence))
                    }
                    Text(d.content, style = MiuixTheme.textStyles.body2)
                }
            }
        }

        // ---- 来源 ----
        item {
            MiuixGroup(
                title = "来源（${d.sources.size}）",
                rows = if (d.sources.isEmpty()) {
                    listOf {
                        MiuixRowContent {
                            Text(
                                "无来源记录",
                                style = MiuixTheme.textStyles.footnote1,
                                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                            )
                        }
                    }
                } else {
                    d.sources.map { s ->
                        {
                            Column(
                                Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = Dimens.ListItemPadding, vertical = 10.dp),
                                verticalArrangement = Arrangement.spacedBy(4.dp),
                            ) {
                                Text(s.excerpt, style = MiuixTheme.textStyles.body2, maxLines = 4)
                                Text(
                                    "消息 ${s.messageId} · ${formatTs(s.ts)}",
                                    style = MiuixTheme.textStyles.footnote2,
                                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                                )
                            }
                        }
                    }
                },
            )
        }

        // ---- 版本链 ----
        item {
            Text(
                "版本链（${d.versions.size}）",
                style = MiuixTheme.textStyles.footnote1,
                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                modifier = Modifier.padding(top = 8.dp),
            )
        }
        d.versions.sortedBy { it.versionNo }.forEach { v ->
            item(key = "v${v.versionNo}") {
                VersionTimelineItem(v)
            }
        }

        // ---- 冲突标注 ----
        item {
            ConflictCard(d)
        }
    }
}

@Composable
private fun VersionTimelineItem(v: VersionRecordDto) {
    Row(Modifier.fillMaxWidth()) {
        // 时间线轴：圆点 + 竖线（线宽 0.5dp，MIUI 的线都偏细）
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Box(
                Modifier
                    .width(8.dp)
                    .height(8.dp)
                    .background(
                        color = when (v.changeKind) {
                            "created" -> MiuixTheme.colorScheme.primary
                            "conflict_resolved" -> MiuixTheme.colorScheme.error
                            "retracted" -> MiuixTheme.colorScheme.outline
                            else -> MiuixTheme.colorScheme.secondary
                        },
                        shape = CircleShape,
                    ),
            )
            Box(
                Modifier
                    .width(Dimens.DividerThickness)
                    .height(56.dp)
                    .background(MiuixTheme.colorScheme.onSurface.copy(alpha = 0.12f)),
            )
        }
        Spacer(Modifier.width(10.dp))
        Card(
            modifier = Modifier.weight(1f),
            colors = CardDefaults.defaultColors(color = MiuixTheme.colorScheme.surfaceContainer),
        ) {
            Column(
                Modifier.padding(Dimens.CardPadding),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text("v${v.versionNo}", style = MiuixTheme.textStyles.footnote1)
                    Text(
                        changeKindLabel(v.changeKind),
                        style = MiuixTheme.textStyles.footnote2,
                        color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                    )
                    Text(
                        "· ${formatTs(v.createdAt)}",
                        style = MiuixTheme.textStyles.footnote2,
                        color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                    )
                }
                Text(v.content, style = MiuixTheme.textStyles.body2, maxLines = 5)
                v.changeNote?.let {
                    Text(
                        "备注：$it",
                        style = MiuixTheme.textStyles.footnote2,
                        color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                    )
                }
                Text(
                    "actor ${v.actor}",
                    style = MiuixTheme.textStyles.footnote2,
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                )
            }
        }
    }
}

/** 冲突标注：版本链出现 conflict_resolved 即视为发生过冲突合并。 */
@Composable
private fun ConflictCard(d: MemoryDetailResponse) {
    val conflicts = d.versions.filter { it.changeKind == "conflict_resolved" }
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.defaultColors(
            color = if (conflicts.isEmpty()) {
                MiuixTheme.colorScheme.surfaceContainer
            } else {
                MiuixTheme.colorScheme.errorContainer
            },
        ),
    ) {
        Column(
            Modifier.padding(Dimens.CardPadding),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Text(
                if (conflicts.isEmpty()) "无冲突记录" else "曾发生冲突并已消解（${conflicts.size} 次）",
                style = MiuixTheme.textStyles.body2,
            )
            conflicts.forEach { c ->
                Text(
                    "v${c.versionNo} ${formatTs(c.createdAt)}：${c.changeNote ?: c.content}",
                    style = MiuixTheme.textStyles.footnote1,
                )
            }
        }
    }
}

private fun changeKindLabel(kind: String): String = when (kind) {
    "created" -> "创建"
    "updated" -> "更新"
    "merged" -> "合并"
    "conflict_resolved" -> "冲突消解"
    "retracted" -> "撤回"
    else -> kind
}
