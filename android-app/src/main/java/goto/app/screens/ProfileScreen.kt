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
import goto.app.data.AppSettings
import goto.app.data.ProfileResponse
import goto.app.ui.ErrorState
import goto.app.ui.LoadingState
import goto.app.ui.components.MiuixEmptyState
import goto.app.ui.components.MiuixGroup
import goto.app.ui.components.MiuixRowContent
import goto.app.ui.theme.Dimens
import top.yukonga.miuix.kmp.basic.MiuixScrollBehavior
import top.yukonga.miuix.kmp.basic.Scaffold
import top.yukonga.miuix.kmp.basic.ScrollBehavior
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TopAppBar
import top.yukonga.miuix.kmp.theme.MiuixTheme

/**
 * 用户画像（GET /api/user/profile?peer=）：stated_facts / inferences 两个 section。
 *
 * MIUIX 改造：
 * - 大标题 TopAppBar
 * - 两组信息用「分组卡片」呈现：亲述事实一组（主色标签强调）、推断一组
 * - 每条事实一行，组内 0.5dp 细线分隔（MIUI 设置页的分组列表语言）
 */
@Composable
fun ProfileScreen(settings: AppSettings, api: ApiClient) {
    var profile by remember { mutableStateOf<ProfileResponse?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var loading by remember { mutableStateOf(true) }
    var reload by remember { mutableStateOf(0) }

    LaunchedEffect(reload, settings.baseUrl) {
        loading = true
        when (val r = api.userProfile(settings.peer)) {
            is goto.app.data.ApiResult.Ok -> {
                profile = r.data
                error = null
            }
            is goto.app.data.ApiResult.Err -> error = r.message
        }
        loading = false
    }

    val scrollBehavior: ScrollBehavior = MiuixScrollBehavior()
    val listState = rememberLazyListState()

    Scaffold(
        topBar = { TopAppBar(title = "画像", scrollBehavior = scrollBehavior) },
    ) { innerPadding ->
        when {
            loading && profile == null -> LoadingState()
            error != null -> ErrorState(error ?: "")
            profile == null -> MiuixEmptyState(title = "无画像数据")
            else -> {
                val p = profile!!
                LazyColumn(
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
                    item {
                        FactGroup(
                            title = "确定事实（亲述）",
                            facts = p.statedFacts,
                            emphasized = true,
                        )
                    }
                    item {
                        FactGroup(
                            title = "合理推断",
                            facts = p.inferences,
                            emphasized = false,
                        )
                    }
                }
            }
        }
    }
}

/**
 * 一族事实的分组卡片。
 *
 * 为什么亲述用主色标签而非主色卡片底：
 * 整卡铺主色会让页面变成两块大色块；MIUI 的做法是用小面积强调色（标签/文字）
 * 表达"这条更可信"，其余保持中性，信息密度才能维持。
 */
@Composable
private fun FactGroup(title: String, facts: List<String>, emphasized: Boolean) {
    val accent = if (emphasized) {
        MiuixTheme.colorScheme.primary
    } else {
        MiuixTheme.colorScheme.onSurfaceVariantSummary
    }
    MiuixGroup(
        title = "$title（${facts.size}）",
        rows = if (facts.isEmpty()) {
            listOf {
                MiuixRowContent {
                    Text(
                        "暂无",
                        style = MiuixTheme.textStyles.footnote1,
                        color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                    )
                }
            }
        } else {
            facts.map { fact ->
                {
                    Column(
                        Modifier
                            .fillMaxWidth()
                            .padding(horizontal = Dimens.ListItemPadding, vertical = 12.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        Text(
                            fact,
                            style = MiuixTheme.textStyles.body2,
                            color = MiuixTheme.colorScheme.onSurface,
                        )
                        if (emphasized) {
                            Text(
                                "用户亲述 · 高可信",
                                style = MiuixTheme.textStyles.footnote2,
                                color = accent,
                            )
                        }
                    }
                }
            }
        },
    )
}
