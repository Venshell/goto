package goto.app.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.unit.dp
import goto.app.data.ApiClient
import goto.app.data.ApiResult
import goto.app.data.AppSettings
import goto.app.data.StatusResponse
import goto.app.ui.ErrorState
import goto.app.ui.LoadingState
import goto.app.ui.components.MiuixGroup
import goto.app.ui.components.MiuixLabeledValue
import goto.app.ui.components.MiuixRowContent
import goto.app.ui.components.MiuixTag
import goto.app.ui.theme.Dimens
import top.yukonga.miuix.kmp.basic.Button
import top.yukonga.miuix.kmp.basic.MiuixScrollBehavior
import top.yukonga.miuix.kmp.basic.Scaffold
import top.yukonga.miuix.kmp.basic.ScrollBehavior
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TopAppBar
import top.yukonga.miuix.kmp.theme.MiuixTheme

/**
 * 首页状态总览（GET /api/status）：
 * API version / vector_available / 记忆总数（额外拉一次 memories 列表计数，M1 无 count 端点）。
 *
 * MIUIX 改造：
 * - 大标题式 TopAppBar：标题「首页」以大字号呈现，滚动时收缩为紧凑标题条
 *   （这是 MIUI/HyperOS 最具辨识度的页面骨架特征）。
 * - 内容改为分组卡片：状态信息一组、使用说明一组，组间 24dp。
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

    val scrollBehavior: ScrollBehavior = MiuixScrollBehavior()
    val listState = rememberLazyListState()

    Scaffold(
        topBar = {
            TopAppBar(
                title = "首页",
                subtitle = settings.baseUrl,
                scrollBehavior = scrollBehavior,
            )
        },
    ) { innerPadding ->
        when {
            loading && status == null -> LoadingState()
            error != null -> Column {
                ErrorState(error ?: "")
                Button(
                    onClick = { reload++ },
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = Dimens.PagePadding, vertical = 8.dp),
                ) { Text("重试") }
            }
            else -> LazyColumn(
                state = listState,
                modifier = Modifier.nestedScroll(scrollBehavior.nestedScrollConnection),
                contentPadding = PaddingValues(
                    start = Dimens.PagePadding,
                    end = Dimens.PagePadding,
                    top = innerPadding.calculateTopPadding() + 8.dp,
                    bottom = innerPadding.calculateBottomPadding() + 24.dp,
                ),
                verticalArrangement = Arrangement.spacedBy(Dimens.SectionSpacing),
            ) {
                // ---- 服务状态 ----
                status?.let { st ->
                    item {
                        MiuixGroup(
                            title = "服务状态",
                            rows = listOf(
                                {
                                    // API 版本行：右侧放 pill 标签
                                    androidx.compose.foundation.layout.Row(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .padding(horizontal = Dimens.ListItemPadding, vertical = 10.dp),
                                        verticalAlignment = androidx.compose.ui.Alignment.CenterVertically,
                                    ) {
                                        Text(
                                            "API 版本",
                                            style = MiuixTheme.textStyles.body2,
                                            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                                            modifier = Modifier.weight(1f),
                                        )
                                        MiuixTag(
                                            text = st.version.ifBlank { "-" },
                                            color = MiuixTheme.colorScheme.primary,
                                        )
                                    }
                                },
                                {
                                    MiuixLabeledValue(
                                        "向量检索",
                                        if (st.vectorAvailable) "可用" else "不可用（FTS 兜底）",
                                    )
                                },
                                {
                                    MiuixLabeledValue(
                                        "记忆总数",
                                        if (memoryCount >= 0) "$memoryCount 条" else "加载中…",
                                    )
                                },
                            ),
                        )
                    }
                }

                // ---- 使用说明 ----
                item {
                    MiuixGroup(
                        title = "使用说明",
                        rows = listOf {
                            MiuixRowContent {
                                Text(
                                    "底部导航切换：记忆浏览、会话时间线、实体网络、用户画像、设置。",
                                    style = MiuixTheme.textStyles.footnote1,
                                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                                )
                                Text(
                                    "设置页可切换内嵌模式（127.0.0.1:8718）与远程服务器地址。",
                                    style = MiuixTheme.textStyles.footnote1,
                                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                                )
                            }
                        },
                    )
                }
            }
        }
    }
}
