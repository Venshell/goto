package goto.app.ui.theme

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.graphics.Color
import top.yukonga.miuix.kmp.theme.ColorSchemeMode
import top.yukonga.miuix.kmp.theme.MiuixTheme
import top.yukonga.miuix.kmp.theme.ThemeController

/**
 * goto 管理端主题：MIUIX / HyperOS 视觉语言。
 *
 * ## 为什么移除动态取色（Monet）
 *
 * 原实现用 `dynamicLightColorScheme(context)` 跟随系统壁纸取色。
 * 那会让 MIUI 的品牌色（暖调蓝紫 #3482FF）被系统壁纸色覆盖，
 * 同一个 App 在不同手机上变成完全不同的颜色——这与"统一设计语言"的目标直接冲突。
 * 现在固定使用 MIUIX 的 `lightColorScheme()` / `darkColorScheme()`，
 * 其默认值就是 MIUI 规范：primary #3482FF、亮色面板 #F7F7F7、暗色面板纯黑。
 *
 * ## 为什么还保留 MaterialTheme
 *
 * 迁移期部分小组件（如 horizontalScroll 容器、个别未替换的控件）仍会读
 * `MaterialTheme.colorScheme`。若直接删掉 MaterialTheme，这些地方会在运行时
 * 抛 CompositionLocal 缺失。这里用**同一套 MIUI 颜色**回填一个 Material3
 * ColorScheme，保证两套主题的色彩完全一致，不会出现"某些控件还是旧紫色"。
 *
 * @param darkTheme 是否暗色。由调用方传入以便后续做"跟随系统/强制亮/强制暗"设置项。
 */
@Composable
fun GotoTheme(
    darkTheme: Boolean = androidx.compose.foundation.isSystemInDarkTheme(),
    content: @Composable () -> Unit,
) {
    // 固定色板：ColorSchemeMode.System 表示"按 darkTheme 在亮/暗两套固定色板间切换"，
    // 不进入任何 Monet* 分支。这正是"禁用动态取色、保持品牌一致性"的落点。
    val controller = ThemeController(
        colorSchemeMode = ColorSchemeMode.System,
        lightColors = top.yukonga.miuix.kmp.theme.lightColorScheme(),
        darkColors = top.yukonga.miuix.kmp.theme.darkColorScheme(),
        isDark = darkTheme,
    )

    MiuixTheme(
        controller = controller,
        textStyles = Type.miuiTextStyles(),
    ) {
        // 用 MIUI 色板回填 Material3，供迁移期残留的 M3 组件使用
        val miuixColors = MiuixTheme.colorScheme
        val m3Scheme: ColorScheme = if (darkTheme) {
            darkColorScheme(
                primary = miuixColors.primary,
                onPrimary = miuixColors.onPrimary,
                primaryContainer = miuixColors.primaryContainer,
                onPrimaryContainer = miuixColors.onPrimaryContainer,
                secondary = miuixColors.secondary,
                onSecondary = miuixColors.onSecondary,
                background = miuixColors.background,
                onBackground = miuixColors.onBackground,
                surface = miuixColors.surface,
                onSurface = miuixColors.onSurface,
                surfaceVariant = miuixColors.surfaceVariant,
                onSurfaceVariant = miuixColors.onSurfaceVariantSummary,
                error = miuixColors.error,
                onError = miuixColors.onError,
                errorContainer = miuixColors.errorContainer,
                onErrorContainer = miuixColors.onErrorContainer,
                outline = miuixColors.outline,
            )
        } else {
            lightColorScheme(
                primary = miuixColors.primary,
                onPrimary = miuixColors.onPrimary,
                primaryContainer = miuixColors.primaryContainer,
                onPrimaryContainer = miuixColors.onPrimaryContainer,
                secondary = miuixColors.secondary,
                onSecondary = miuixColors.onSecondary,
                background = miuixColors.background,
                onBackground = miuixColors.onBackground,
                surface = miuixColors.surface,
                onSurface = miuixColors.onSurface,
                surfaceVariant = miuixColors.surfaceVariant,
                onSurfaceVariant = miuixColors.onSurfaceVariantSummary,
                error = miuixColors.error,
                onError = miuixColors.onError,
                errorContainer = miuixColors.errorContainer,
                onErrorContainer = miuixColors.onErrorContainer,
                outline = miuixColors.outline,
            )
        }
        MaterialTheme(colorScheme = m3Scheme) {
            content()
        }
    }
}
