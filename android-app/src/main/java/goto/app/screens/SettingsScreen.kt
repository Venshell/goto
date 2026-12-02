package goto.app.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import goto.app.data.ApiClient
import goto.app.data.ApiResult
import goto.app.data.AppSettings
import goto.app.data.Prefs
import goto.app.ui.IlinkLoginCard
import goto.app.ui.ModelConfigCard
import goto.app.ui.components.MiuixDivider
import goto.app.ui.components.MiuixGroup
import goto.app.ui.theme.Dimens
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.launch
import top.yukonga.miuix.kmp.basic.Button
import top.yukonga.miuix.kmp.basic.MiuixScrollBehavior
import top.yukonga.miuix.kmp.basic.Scaffold
import top.yukonga.miuix.kmp.basic.ScrollBehavior
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextButton
import top.yukonga.miuix.kmp.basic.TextField
import top.yukonga.miuix.kmp.preference.ArrowPreference
import top.yukonga.miuix.kmp.theme.MiuixTheme

/**
 * 设置页（MIUI 风格分组列表）。
 *
 * 形态改造要点：
 * - 原来是「一堆 Material3 输入框竖着堆」，现在是 MIUI 设置页的**分组卡片列表**：
 *   每组一张圆角卡，组内多行用 0.5dp 细线分隔，组与组之间 24dp。
 * - BaseUrl / peer 不再常驻两个大输入框，改为 ArrowPreference 列表项，
 *   点击后在该分组内展开输入区（arrow 仍是 arrow，行为上仍可编辑，但首屏干净）。
 * - 「保存 / 测试连接」放在输入展开区内部，动词跟着它作用的对象走。
 */
@Composable
fun SettingsScreen(
    settings: AppSettings,
    api: ApiClient,
    onSettingsSaved: (AppSettings) -> Unit,
    onOpenLicenses: () -> Unit = {},
) {
    val context = LocalContext.current
    var baseUrl by remember(settings.baseUrl) { mutableStateOf(settings.baseUrl) }
    var peer by remember(settings.peer) { mutableStateOf(settings.peer) }
    var testResult by remember { mutableStateOf<String?>(null) }
    var testing by remember { mutableStateOf(false) }
    var savedMsg by remember { mutableStateOf<String?>(null) }

    // 点击展开的编辑区：null / "baseUrl" / "peer"
    var editing by remember { mutableStateOf<String?>(null) }

    val scrollBehavior: ScrollBehavior = MiuixScrollBehavior()
    val listState = rememberLazyListState()

    Scaffold(
        topBar = {
            top.yukonga.miuix.kmp.basic.TopAppBar(
                title = "设置",
                scrollBehavior = scrollBehavior,
            )
        },
    ) { innerPadding ->
        LazyColumn(
            state = listState,
            modifier = Modifier.nestedScroll(scrollBehavior.nestedScrollConnection),
            contentPadding = androidx.compose.foundation.layout.PaddingValues(
                start = Dimens.PagePadding,
                end = Dimens.PagePadding,
                top = innerPadding.calculateTopPadding() + 8.dp,
                bottom = innerPadding.calculateBottomPadding() + 24.dp,
            ),
            verticalArrangement = Arrangement.spacedBy(Dimens.SectionSpacing),
        ) {
            // ---- 微信接入（iLink）：卡片形态由组件自身提供 ----
            item { IlinkLoginCard() }

            // ---- 模型服务：手机端跑记忆引擎时的 LLM/Embedding 配置 ----
            item {
                ModelConfigCard(
                    llm = settings.llm,
                    embedding = settings.embedding,
                    vectorDim = settings.vectorDim,
                    onChange = { llm, emb, dim ->
                        val updated = settings.copy(llm = llm, embedding = emb, vectorDim = dim)
                        Prefs.save(context, updated.baseUrl, updated.peer, llm, emb, dim)
                        onSettingsSaved(updated)
                    },
                )
            }

            // ---- 连接配置：MIUI 设置项形态 ----
            item {
                MiuixGroup(
                    title = "连接",
                    rows = buildList {
                        // BaseUrl 行
                        add {
                            ArrowPreference(
                                title = "服务器地址",
                                summary = baseUrl.ifBlank { "未设置" },
                                onClick = {
                                    editing = if (editing == "baseUrl") null else "baseUrl"
                                },
                            )
                        }
                        if (editing == "baseUrl") {
                            add {
                                Column(Modifier.padding(Dimens.CardPadding)) {
                                    TextField(
                                        value = baseUrl,
                                        onValueChange = {
                                            baseUrl = it
                                            savedMsg = null
                                        },
                                        label = "BaseUrl",
                                        singleLine = true,
                                        modifier = Modifier.fillMaxWidth(),
                                    )
                                    Text(
                                        "内嵌模式 http://127.0.0.1:8718；远程填局域网地址",
                                        style = MiuixTheme.textStyles.footnote2,
                                        color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                                        modifier = Modifier.padding(top = 6.dp),
                                    )
                                }
                            }
                        }

                        // peer 行
                        add {
                            ArrowPreference(
                                title = "peer 标识",
                                summary = peer.ifBlank { "未设置" },
                                onClick = {
                                    editing = if (editing == "peer") null else "peer"
                                },
                            )
                        }
                        if (editing == "peer") {
                            add {
                                Column(Modifier.padding(Dimens.CardPadding)) {
                                    TextField(
                                        value = peer,
                                        onValueChange = {
                                            peer = it
                                            savedMsg = null
                                        },
                                        label = "peer",
                                        singleLine = true,
                                        modifier = Modifier.fillMaxWidth(),
                                    )
                                    Text(
                                        "列表/画像端点的必填参数（如 iLink 账号 ID）",
                                        style = MiuixTheme.textStyles.footnote2,
                                        color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                                        modifier = Modifier.padding(top = 6.dp),
                                    )
                                }
                            }
                        }

                        // 操作行：保存 + 测试连接
                        add { SettingsActions(baseUrl, peer, api, testing, testResult, savedMsg, onSettingsSaved, context) { t, r, m -> testing = t; testResult = r; savedMsg = m } }
                    },
                )
            }

            // ---- 模式说明 ----
            item {
                MiuixGroup(
                    title = "模式说明",
                    rows = listOf {
                        Column(Modifier.padding(Dimens.CardPadding), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text(
                                "内嵌模式",
                                style = MiuixTheme.textStyles.body1,
                            )
                            Text(
                                "App 前台服务内嵌 goto server，地址 127.0.0.1:8718。需先在上方「模型服务」配置 LLM 端点。",
                                style = MiuixTheme.textStyles.footnote1,
                                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                            )
                            MiuixDivider()
                            Text(
                                "远程模式",
                                style = MiuixTheme.textStyles.body1,
                            )
                            Text(
                                "桌面/服务器运行 goto server，手机连同一局域网访问，只需填对 BaseUrl。",
                                style = MiuixTheme.textStyles.footnote1,
                                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                            )
                        }
                    },
                )
            }

            // ---- 关于：开源许可（履行 Apache-2.0 声明义务）----
            item {
                MiuixGroup(
                    rows = listOf {
                        ArrowPreference(
                            title = "开源许可",
                            summary = "MIUIX / Compose / Ktor 等",
                            onClick = onOpenLicenses,
                        )
                    },
                )
            }
        }
    }
}

/**
 * 保存/测试连接操作行。
 *
 * 为什么单独抽出：这段包含协程与状态回写，内联在 rows 构建里会让设置页主体难以阅读。
 */
@Composable
private fun SettingsActions(
    baseUrl: String,
    peer: String,
    api: ApiClient,
    testing: Boolean,
    testResult: String?,
    savedMsg: String?,
    onSettingsSaved: (AppSettings) -> Unit,
    context: android.content.Context,
    setter: (Boolean, String?, String?) -> Unit,
) {
    Column(Modifier.padding(Dimens.CardPadding), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.fillMaxWidth()) {
            Button(
                onClick = {
                    val normalized = baseUrl.trim().removeSuffix("/")
                    Prefs.save(context, normalized, peer.trim())
                    api.baseUrl = normalized
                    onSettingsSaved(AppSettings(normalized, peer.trim()))
                    setter(testing, null, "已保存")
                },
                modifier = Modifier.weight(1f),
            ) {
                Text("保存")
            }
            TextButton(
                text = if (testing) "测试中…" else "测试连接",
                onClick = {
                    if (testing) return@TextButton
                    setter(true, null, savedMsg)
                    val probe = ApiClient()
                    probe.baseUrl = baseUrl.trim().removeSuffix("/")
                    MainScope().launch {
                        val result = when (val r = probe.status()) {
                            is ApiResult.Ok ->
                                "连接成功：API ${r.data.version}，向量检索${if (r.data.vectorAvailable) "可用" else "不可用"}"
                            is ApiResult.Err -> "连接失败：${r.message}"
                        }
                        probe.close()
                        setter(false, result, savedMsg)
                    }
                },
                enabled = !testing,
            )
        }
        savedMsg?.let {
            Text(it, style = MiuixTheme.textStyles.footnote1, color = MiuixTheme.colorScheme.primary)
        }
        testResult?.let {
            Text(
                it,
                style = MiuixTheme.textStyles.footnote1,
                color = if (it.startsWith("连接成功")) MiuixTheme.colorScheme.primary else MiuixTheme.colorScheme.error,
            )
        }
    }
}
