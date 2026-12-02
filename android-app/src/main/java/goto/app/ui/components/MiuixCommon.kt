package goto.app.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import goto.app.ui.theme.Dimens
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.CardDefaults
import top.yukonga.miuix.kmp.basic.HorizontalDivider
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.SmallTitle
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme

/**
 * MIUIX 页面级共享组件。
 *
 * 设计原则：**能直接用库组件就不自己造**。
 * 这里只补三件库里没有、而被多个页面重复需要的东西：
 *  1. 分组卡片（MIUI 设置页那种"多行共用一张圆角卡 + 组内细线"的形态）；
 *  2. 分组标题（库的 SmallTitle 已实现，这里只做统一入口保证间距一致）；
 *  3. 空/错状态（库没有 EmptyState，而本 App 每个列表都要它）。
 * 另外补一个 pill 形标签（SmallTag），因为库没有 Chip。
 */

// ==================== 分组卡片 ====================

/**
 * 一个分组：可选标题 + 一张卡片，卡片内多行之间自动加 0.5dp 细线。
 *
 * 为什么用"一张卡片包多行"而不是"每行一张卡片"：
 * MIUI 设置页的层次感来自"一组 = 一张卡"，组内靠细线分隔而非各自独立卡片。
 * 如果每行一张卡片，会出现大量卡片间隙，视觉上碎成一片，跟 MIUI 完全不同。
 *
 * @param title 分组标题。为 null 时不渲染标题行。
 * @param rows 组内各行内容，按顺序渲染，行间自动插入分隔线。
 */
@Composable
fun MiuixGroup(
    modifier: Modifier = Modifier,
    title: String? = null,
    rows: List<@Composable () -> Unit>,
) {
    Column(modifier = modifier.fillMaxWidth()) {
        if (title != null) {
            MiuixSectionHeader(title)
        }
        Card(
            modifier = Modifier.fillMaxWidth(),
            cornerRadius = Shapes_CardCorner,
            colors = CardDefaults.defaultColors(
                color = MiuixTheme.colorScheme.surfaceContainer,
            ),
        ) {
            rows.forEachIndexed { index, row ->
                row()
                // 组内分隔线：最后一行之后不画，否则会贴着卡片底边出现一条悬空的线
                if (index != rows.lastIndex) {
                    MiuixDivider()
                }
            }
        }
    }
}

/**
 * 分组标题。
 *
 * 间距取值见 [Dimens.SectionHeaderSpacing]：标题要"贴着"自己的内容，
 * 才不会让人误以为它属于上一组。
 */
@Composable
fun MiuixSectionHeader(
    text: String,
    modifier: Modifier = Modifier,
    color: Color = MiuixTheme.colorScheme.onBackgroundVariant,
) {
    SmallTitle(
        text = text,
        modifier = modifier,
        textColor = color,
    )
}

/**
 * 0.5dp 极细分隔线。
 *
 * 不用库默认的 0.75dp：MIUI 设置页的组内线更淡更细，
 * 本 App 列表密集，0.5dp + 8% 透明度更接近小米的观感。
 */
@Composable
fun MiuixDivider(modifier: Modifier = Modifier) {
    HorizontalDivider(
        modifier = modifier.padding(horizontal = Dimens.ListItemPadding),
        thickness = Dimens.DividerThickness,
        color = MiuixTheme.colorScheme.onSurface.copy(alpha = Dimens.DividerAlpha),
    )
}

// ==================== 标签 ====================

/**
 * pill 形小标签（记忆类型/状态/置信度）。
 *
 * 为什么用全圆角 CircleShape：MIUI 的标签是胶囊形，
 * 用固定 dp 圆角在标签高度变化时会出现"圆角超过半高"的形变。
 */
@Composable
fun MiuixTag(
    text: String,
    color: Color,
    modifier: Modifier = Modifier,
) {
    Box(
        modifier = modifier
            .background(color.copy(alpha = 0.14f), CircleShape)
            .padding(horizontal = 10.dp, vertical = 3.dp),
    ) {
        Text(
            text = text,
            style = MiuixTheme.textStyles.footnote2,
            color = color,
        )
    }
}

// ==================== 空/错状态 ====================

/**
 * 空态 / 错误态。
 *
 * MIUI 三要素：居中大图标（64dp，20% 透明压住）+ 主文案 + 次文案 + 可选按钮。
 * 图标用低透明度是关键——空态只是提示，不该比真实内容更抢眼。
 */
@Composable
fun MiuixEmptyState(
    title: String,
    modifier: Modifier = Modifier,
    subtitle: String? = null,
    icon: androidx.compose.ui.graphics.vector.ImageVector? = null,
    action: (@Composable () -> Unit)? = null,
) {
    Column(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = Dimens.PagePadding, vertical = 48.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        if (icon != null) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                modifier = Modifier.size(Dimens.EmptyIconSize),
                tint = MiuixTheme.colorScheme.onSurface.copy(alpha = Dimens.EmptyIconAlpha),
            )
            Spacer(Modifier.height(16.dp))
        }
        Text(
            text = title,
            style = MiuixTheme.textStyles.body1,
            color = MiuixTheme.colorScheme.onSurface,
            textAlign = TextAlign.Center,
        )
        if (subtitle != null) {
            Spacer(Modifier.height(6.dp))
            Text(
                text = subtitle,
                style = MiuixTheme.textStyles.footnote1,
                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                textAlign = TextAlign.Center,
            )
        }
        if (action != null) {
            Spacer(Modifier.height(20.dp))
            action()
        }
    }
}

// ==================== 键值行 ====================

/**
 * "标签 —— 值"行，用于状态卡片内部的字段展示。
 *
 * 用 label 在左、value 在右的两端对齐：MIUI 信息卡片的字段都是这种布局，
 * 扫读时视线沿右侧一列就能拿到所有值。
 */
@Composable
fun MiuixLabeledValue(
    label: String,
    value: String,
    modifier: Modifier = Modifier,
    valueColor: Color = MiuixTheme.colorScheme.onSurface,
) {
    Row(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = Dimens.ListItemPadding, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = label,
            style = MiuixTheme.textStyles.body2,
            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
            modifier = Modifier.weight(1f),
        )
        Text(
            text = value,
            style = MiuixTheme.textStyles.body2,
            color = valueColor,
        )
    }
}

/**
 * 承载任意内容的行容器（带 16dp 内边距），用于把自由布局塞进分组卡片。
 */
@Composable
fun MiuixRowContent(
    modifier: Modifier = Modifier,
    content: @Composable ColumnScope.() -> Unit,
) {
    Column(
        modifier = modifier
            .fillMaxWidth()
            .padding(Dimens.CardPadding),
        verticalArrangement = Arrangement.spacedBy(Dimens.CardInnerSpacing),
        content = content,
    )
}

/** 卡片圆角，与 Shapes.CardCornerSmall 保持一致（此处避免循环依赖直接给值）。 */
private val Shapes_CardCorner = 16.dp
