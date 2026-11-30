package goto.app.screens

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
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
import goto.app.data.EntityItem
import goto.app.data.EntityNodeDto
import goto.app.data.NeighborsResponse
import goto.app.ui.ErrorState
import goto.app.ui.LoadingState
import goto.app.ui.SmallTag
import goto.app.ui.dataOrNull
import goto.app.ui.formatTs

/**
 * 实体网络（GET /api/entities?peer=&query= → GET /api/entities/{id}/neighbors）。
 * M3 简化：不做图渲染，列表 → 详情邻接表（neighbors 节点/边映射成"关系 → 对象"行）。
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

    Column(Modifier.fillMaxSize()) {
        ScreenHeader("实体网络")
        OutlinedTextField(
            value = query,
            onValueChange = { query = it },
            label = { Text("按名称搜索") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp),
        )
        when {
            loading && entities.isEmpty() -> LoadingState()
            error != null -> ErrorState(error ?: "")
            entities.isEmpty() -> EmptyHint(if (query.isBlank()) "暂无实体" else "无匹配实体")
            else -> LazyColumn(
                contentPadding = androidx.compose.foundation.layout.PaddingValues(16.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                items(entities, key = { it.id }) { e ->
                    Card(Modifier.fillMaxWidth().clickable { onOpen(e) }) {
                        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text(
                                    e.name,
                                    style = MaterialTheme.typography.titleSmall,
                                    fontWeight = FontWeight.SemiBold,
                                    modifier = Modifier.weight(1f),
                                )
                                SmallTag(e.type, MaterialTheme.colorScheme.primary)
                            }
                            if (e.aliases.isNotEmpty()) {
                                Text(
                                    "别名：${e.aliases.joinToString("、")}",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            e.summary?.let {
                                Text(it, style = MaterialTheme.typography.bodySmall, maxLines = 2, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                        }
                    }
                }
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

    Column(Modifier.fillMaxSize()) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            androidx.compose.material3.IconButton(onClick = onBack) {
                Text("←", style = MaterialTheme.typography.titleLarge)
            }
            Column {
                Text(entity.name, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                Text("类型 ${entity.type}", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }

        when {
            loading -> LoadingState()
            error != null -> ErrorState(error ?: "")
            graph == null -> ErrorState("实体不存在")
            else -> {
                val g = graph!!
                LazyColumn(
                    contentPadding = androidx.compose.foundation.layout.PaddingValues(16.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    item {
                        Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)) {
                            Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                if (entity.aliases.isNotEmpty()) {
                                    Text("别名：${entity.aliases.joinToString("、")}", style = MaterialTheme.typography.bodySmall)
                                }
                                entity.summary?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
                                Text(
                                    "创建于 ${formatTs(entity.createdAt)}",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                    }
                    item {
                        Text(
                            "邻接关系（${g.edges.size}）",
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.SemiBold,
                        )
                    }
                    if (g.edges.isEmpty()) {
                        item { EmptyHintLine("无邻接关系") }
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
    Card(Modifier.fillMaxWidth()) {
        Row(Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(
                    other?.name ?: "（未知实体）",
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.Medium,
                )
                Text(
                    "关系 $relation",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.primary,
                )
                evidenceMemory?.let {
                    Text(
                        "证据记忆 $it",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            other?.let { SmallTag(it.type, MaterialTheme.colorScheme.secondary) }
        }
    }
}

@Composable
private fun EmptyHintLine(text: String) {
    Text(text, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
}
