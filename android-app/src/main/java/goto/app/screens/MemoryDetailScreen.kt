package goto.app.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.HorizontalDivider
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
import goto.app.data.MemoryDetailResponse
import goto.app.data.VersionRecordDto
import goto.app.ui.ErrorState
import goto.app.ui.LoadingState
import goto.app.ui.SmallTag
import goto.app.ui.confidenceColor
import goto.app.ui.confidenceLabel
import goto.app.ui.dataOrNull
import goto.app.ui.formatTs
import goto.app.ui.kindLabel

/**
 * 记忆详情（GET /api/memories/{id}）：
 * 内容/可信度 → 来源列表（excerpt + ts）→ 版本链时间线（version_no + content + change_kind）→ 冲突标注。
 * 冲突标注推断自版本链：存在 conflict_resolved 版本即标记，并列出被 superseded 前的旧内容。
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

    Column(Modifier.fillMaxSize()) {
        DetailTopBar("记忆详情") { onBack() }
        when {
            loading -> LoadingState()
            error != null -> ErrorState(error ?: "")
            detail == null -> ErrorState("未找到该记忆")
            else -> DetailBody(detail!!, api)
        }
    }
}

@Composable
private fun DetailTopBar(title: String, onBack: () -> Unit) {
    Row(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        androidx.compose.material3.IconButton(onClick = onBack) {
            Text("←", style = MaterialTheme.typography.titleLarge)
        }
        Text(title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
    }
}

@Composable
private fun DetailBody(d: MemoryDetailResponse, api: ApiClient) {
    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        // ---- 内容 ----
        Card {
            Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    SmallTag(kindLabel(d.kind), MaterialTheme.colorScheme.primary)
                    Spacer(Modifier.width(8.dp))
                    SmallTag(confidenceLabel(d.confidence), confidenceColor(d.confidence))
                }
                Text(d.content, style = MaterialTheme.typography.bodyMedium)
            }
        }

        // ---- 来源 ----
        Text("来源（${d.sources.size}）", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
        if (d.sources.isEmpty()) {
            HintLine("无来源记录")
        } else {
            d.sources.forEach { s ->
                Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)) {
                    Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(s.excerpt, style = MaterialTheme.typography.bodySmall, maxLines = 4)
                        Text(
                            "消息 ${s.messageId} · ${formatTs(s.ts)}",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
        }

        HorizontalDivider()

        // ---- 版本链时间线 ----
        Text("版本链（${d.versions.size}）", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
        d.versions.sortedBy { it.versionNo }.forEach { v -> VersionTimelineItem(v) }

        HorizontalDivider()

        // ---- 冲突标注 ----
        ConflictSection(d)
    }
}

@Composable
private fun VersionTimelineItem(v: VersionRecordDto) {
    Row(Modifier.fillMaxWidth()) {
        // 时间线轴：圆点 + 竖线（简单绘制，不做动画）
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Box(
                Modifier
                    .width(10.dp)
                    .height(10.dp)
                    .background(
                        color = when (v.changeKind) {
                            "created" -> MaterialTheme.colorScheme.primary
                            "conflict_resolved" -> MaterialTheme.colorScheme.error
                            "retracted" -> MaterialTheme.colorScheme.outline
                            else -> MaterialTheme.colorScheme.secondary
                        },
                        shape = CircleShape,
                    ),
            )
            Box(
                Modifier
                    .width(2.dp)
                    .height(56.dp)
                    .background(MaterialTheme.colorScheme.outlineVariant),
            )
        }
        Spacer(Modifier.width(10.dp))
        Column(Modifier.weight(1f)) {
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                Text("v${v.versionNo}", style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.Bold)
                Text(changeKindLabel(v.changeKind), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Text("· ${formatTs(v.createdAt)}", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            Text(v.content, style = MaterialTheme.typography.bodySmall, maxLines = 5)
            v.changeNote?.let {
                Text(
                    "备注：$it",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Text(
                "actor ${v.actor}",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

/** 冲突标注：版本链出现 conflict_resolved 即视为发生过冲突合并。 */
@Composable
private fun ConflictSection(d: MemoryDetailResponse) {
    val conflicts = d.versions.filter { it.changeKind == "conflict_resolved" }
    Card(
        colors = CardDefaults.cardColors(
            containerColor = if (conflicts.isEmpty()) MaterialTheme.colorScheme.surfaceVariant else MaterialTheme.colorScheme.errorContainer,
        ),
    ) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(
                if (conflicts.isEmpty()) "无冲突记录" else "⚠ 曾发生冲突并已消解（${conflicts.size} 次）",
                style = MaterialTheme.typography.titleSmall,
            )
            conflicts.forEach { c ->
                Text(
                    "v${c.versionNo} ${formatTs(c.createdAt)}：${c.changeNote ?: c.content}",
                    style = MaterialTheme.typography.bodySmall,
                )
            }
        }
    }
}

@Composable
private fun HintLine(text: String) {
    Text(text, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
}

private fun changeKindLabel(kind: String): String = when (kind) {
    "created" -> "创建"
    "updated" -> "更新"
    "merged" -> "合并"
    "conflict_resolved" -> "冲突消解"
    "retracted" -> "撤回"
    else -> kind
}
