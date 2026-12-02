package goto.app.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp

/**
 * 开源许可页（Apache-2.0 合规义务的履行位置）。
 *
 * 为什么必须存在：MIUIX、Ktor、Compose 等组件以 Apache-2.0 授权，条款要求
 * 「随分发一并提供许可证副本与版权声明」。APK 分发属于分发行为，故须在应用内
 * 提供可查阅的声明。此处列出主要依赖；完整清单见仓库 LICENSING.md。
 */
@Composable
fun LicensesScreen() {
    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Text("开源许可", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold)

        Text(
            "goto 本体以 AGPL-3.0 授权（另提供商业授权）。以下第三方组件各自保留原许可证，" +
                "其授权不因本项目的许可证而改变。",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )

        LicenseBlock(
            name = "goto",
            license = "AGPL-3.0（双授权）",
            note = "Copyright (C) goto contributors。完整条款随仓库 LICENSE 文件提供；" +
                "源码：本应用对应的完整源代码可与分发者索取。",
        )

        Text("第三方组件", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Medium)

        LicenseBlock("Kotlin / kotlinx-coroutines / kotlinx-serialization", "Apache-2.0", "JetBrains s.r.o.")
        LicenseBlock("Ktor", "Apache-2.0", "JetBrains s.r.o.")
        LicenseBlock("SQLDelight", "Apache-2.0", "Cash App")
        LicenseBlock("SQLite（含 FTS5）", "Public Domain", "SQLite Consortium")
        LicenseBlock("AndroidX / Jetpack Compose", "Apache-2.0", "The Android Open Source Project")
        LicenseBlock("MIUIX (compose-miuix-ui/miuix)", "Apache-2.0", "compose-miuix-ui contributors")
        LicenseBlock("ZXing", "Apache-2.0", "ZXing authors")
        LicenseBlock("Kermit", "Apache-2.0", "Touchlab")
        LicenseBlock("sqlite-vec（桌面端可选）", "Apache-2.0 / MIT", "Alex Garcia")

        Text(
            "Apache License 2.0 全文：https://www.apache.org/licenses/LICENSE-2.0",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Text(
            "本列表为主要依赖；完整清单与各组件版本见仓库 LICENSING.md。",
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun LicenseBlock(name: String, license: String, note: String? = null) {
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text(name, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium)
        Text(
            license,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.primary,
        )
        note?.let {
            Text(
                it,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}
