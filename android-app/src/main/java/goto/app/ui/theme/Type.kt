package goto.app.ui.theme

import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp
import top.yukonga.miuix.kmp.theme.TextStyles
import top.yukonga.miuix.kmp.theme.defaultTextStyles

/**
 * MIUIX 排版规格。
 *
 * 设计取向：MIUI 正文比 Material 偏大偏松（正文 15–17sp、行高约 1.4 倍）。
 * 因为中文在同等字号下的视觉重量高于拉丁字母，Material 的 14sp 在中文长段落里
 * 会显得偏小。
 *
 * 本文件的做法：**在 MIUIX 库默认 TextStyles 基础上做加法**，
 * 只覆盖需要"本 App 特化"的两处：
 *  1. 数字使用等宽（tnum）——时间戳/计数在列表里若不固定宽度会左右抖动；
 *  2. 标题再加粗——本 App 的标题承担分组语义，需要更强的层级。
 * 其余字号/行高沿用库默认值：库的取值本身就是 MIUI 规范（body1 17sp / body2 14sp 等），
 * 硬改只会偏离设计语言。
 */
object Type {

    /**
     * 等宽数字特性设置。
     *
     * 为什么必须显式声明：
     * 系统默认的比例数字（proportional numerals）里 "1" 比 "8" 窄，
     * 时间 "12-03 09:41" 这类内容在刷新时（分钟变化、计数变化）整行会左右微跳。
     * tnum 让所有数字占同一宽度，列表滚动和实时计数时视觉才稳定。
     */
    private const val TABULAR_NUMBERS = "tnum"

    /** 给任意 TextStyle 叠加等宽数字。 */
    fun TextStyle.withTabularNumbers(): TextStyle = copy(fontFeatureSettings = TABULAR_NUMBERS)

    /**
     * 应用本 App 的排版微调，返回可交给 MiuixTheme 的 TextStyles。
     *
     * 覆盖说明：
     * - main/body/paragraph/footnote：全部加 tnum，覆盖本 App 所有含数字的正文与标签；
     * - headline/title：加粗一档，强化 MIUI 的"标题明显重于正文"层级；
     * - button/subtitle：保持库默认。
     */
    fun miuiTextStyles(): TextStyles {
        val base = defaultTextStyles()
        return base.copy(
            main = base.main.withTabularNumbers(),
            paragraph = base.paragraph.withTabularNumbers(),
            body1 = base.body1.withTabularNumbers(),
            body2 = base.body2.withTabularNumbers(),
            footnote1 = base.footnote1.withTabularNumbers(),
            footnote2 = base.footnote2.withTabularNumbers(),
            // 标题加粗：MIUI 的标题不是"大一点"，而是"明显更重"
            headline1 = base.headline1.copy(fontWeight = FontWeight.Bold).withTabularNumbers(),
            headline2 = base.headline2.copy(fontWeight = FontWeight.Bold).withTabularNumbers(),
            title1 = base.title1.copy(fontWeight = FontWeight.SemiBold).withTabularNumbers(),
            title2 = base.title2.copy(fontWeight = FontWeight.SemiBold).withTabularNumbers(),
            title3 = base.title3.copy(fontWeight = FontWeight.SemiBold).withTabularNumbers(),
            title4 = base.title4.withTabularNumbers(),
        )
    }

    /**
     * 正文行高 1.4 倍。
     *
     * 为什么是 1.4 而不是 Material 常用的 1.5：
     * 本 App 的正文多为两到三行的短句（记忆内容、摘要），1.5 倍会让卡片显著变高、
     * 一屏可见条数明显减少；1.4 倍在中文下已足够透气，且更贴合 MIUI 的紧凑列表观感。
     */
    const val BodyLineHeightRatio = 1.4f

    /** 正文 15sp（MIUI 中文正文基准，比 Material 默认 14sp 大一档）。 */
    val BodySize = 15.sp

    /** 辅助文字 12sp（MIUI 脚注档，用于时间戳/次要元数据）。 */
    val CaptionSize = 12.sp

    /** 辅助文字 13sp（用于需要比脚注更清晰的次级信息）。 */
    val SubtitleSize = 13.sp

    /** 正文带 1.4 倍行高的便捷样式（用于需要显式指定正文的场景）。 */
    val BodyWithLineHeight: TextStyle = TextStyle(
        fontSize = BodySize,
        lineHeight = (BodySize.value * BodyLineHeightRatio).sp,
    )
}
