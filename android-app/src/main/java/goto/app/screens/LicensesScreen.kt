package goto.app.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import goto.app.ui.components.MiuixGroup
import goto.app.ui.components.MiuixRowContent
import goto.app.ui.theme.Dimens
import top.yukonga.miuix.kmp.basic.IconButton
import top.yukonga.miuix.kmp.basic.Scaffold
import top.yukonga.miuix.kmp.basic.SmallTopAppBar
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme

/**
 * 开源许可页（Apache-2.0 合规义务的履行位置）。
 *
 * 为什么必须存在：MIUIX、Ktor、Compose 等组件以 Apache-2.0 授权，条款要求
 * 「随分发一并提供许可证副本与版权声明」。APK 分发属于分发行为，故须在应用内
 * 提供可查阅的声明。此处列出主要依赖；完整清单见仓库 LICENSING.md。
 *
 * MIUIX 改造：改为分组列表形态（本项目 / 第三方组件），每条一行、组内细线分隔。
 */
@Composable
fun LicensesScreen() {
    val thirdParty = listOf(
        Triple("Kotlin / kotlinx-coroutines / kotlinx-serialization", "Apache-2.0", "JetBrains s.r.o."),
        Triple("Ktor", "Apache-2.0", "JetBrains s.r.o."),
        Triple("SQLDelight", "Apache-2.0", "Cash App"),
        Triple("SQLite（含 FTS5）", "Public Domain", "SQLite Consortium"),
        Triple("AndroidX / Jetpack Compose", "Apache-2.0", "The Android Open Source Project"),
        Triple("MIUIX (compose-miuix-ui/miuix)", "Apache-2.0", "compose-miuix-ui contributors"),
        Triple("ZXing", "Apache-2.0", "ZXing authors"),
        Triple("Kermit", "Apache-2.0", "Touchlab"),
        Triple("sqlite-vec（桌面端可选）", "Apache-2.0 / MIT", "Alex Garcia"),
    )

    Scaffold(
        topBar = {
            SmallTopAppBar(
                title = "开源许可",
                navigationIcon = {
                    IconButton(onClick = { }) {
                        Text("", style = MiuixTheme.textStyles.title1)
                    }
                },
            )
        },
    ) { innerPadding ->
        LazyColumn(
            contentPadding = PaddingValues(
                start = Dimens.PagePadding,
                end = Dimens.PagePadding,
                top = innerPadding.calculateTopPadding() + 8.dp,
                bottom = innerPadding.calculateBottomPadding() + 24.dp,
            ),
            verticalArrangement = Arrangement.spacedBy(Dimens.SectionSpacing),
        ) {
            item {
                MiuixGroup(
                    title = "说明",
                    rows = listOf {
                        MiuixRowContent {
                            Text(
                                "goto 本体以 AGPL-3.0 授权（另提供商业授权）。以下第三方组件各自保留原许可证，" +
                                    "其授权不因本项目的许可证而改变。",
                                style = MiuixTheme.textStyles.footnote1,
                                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                            )
                        }
                    },
                )
            }

            item {
                MiuixGroup(
                    title = "本项目",
                    rows = listOf {
                        LicenseRow(
                            name = "goto",
                            license = "AGPL-3.0（双授权）",
                            note = "Copyright (C) goto contributors。完整条款随仓库 LICENSE 文件提供；" +
                                "源码：本应用对应的完整源代码可与分发者索取。",
                        )
                    },
                )
            }

            item {
                MiuixGroup(
                    title = "第三方组件",
                    rows = thirdParty.map { (name, license, note) ->
                        { LicenseRow(name = name, license = license, note = note) }
                    },
                )
            }

            item {
                MiuixGroup(
                    rows = listOf {
                        MiuixRowContent {
                            Text(
                                "Apache License 2.0 全文：https://www.apache.org/licenses/LICENSE-2.0",
                                style = MiuixTheme.textStyles.footnote2,
                                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                            )
                            Text(
                                "本列表为主要依赖；完整清单与各组件版本见仓库 LICENSING.md。",
                                style = MiuixTheme.textStyles.footnote2,
                                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                            )
                        }
                    },
                )
            }
        }
    }
}

/** 单条许可：名称 + 许可证（主色）+ 权利方/说明。 */
@Composable
private fun LicenseRow(name: String, license: String, note: String? = null) {
    Column(
        Modifier
            .fillMaxWidth()
            .padding(horizontal = Dimens.ListItemPadding, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(3.dp),
    ) {
        Text(name, style = MiuixTheme.textStyles.body2)
        Text(
            license,
            style = MiuixTheme.textStyles.footnote2,
            color = MiuixTheme.colorScheme.primary,
        )
        note?.let {
            Text(
                it,
                style = MiuixTheme.textStyles.footnote2,
                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
            )
        }
    }
}
