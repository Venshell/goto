package goto.app.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Warning
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import goto.app.data.ApiResult
import goto.app.ui.components.MiuixEmptyState
import goto.app.ui.components.MiuixLabeledValue
import goto.app.ui.components.MiuixRowContent
import goto.app.ui.components.MiuixTag
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.CardDefaults
import top.yukonga.miuix.kmp.basic.CircularProgressIndicator
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

// ==================== 共享小组件（MIUIX 版） ====================
//
// 本文件保留原有函数签名（ErrorState/LoadingState/InfoCard/LabeledValue/SmallTag 等），
// 只把内部实现从 Material3 换成 MIUIX，这样各屏调用点不需要改参数即可获得新视觉。

/** epoch 毫秒 → "MM-dd HH:mm"。 */
fun formatTs(ts: Long): String =
    if (ts <= 0) "-" else SimpleDateFormat("MM-dd HH:mm", Locale.getDefault()).format(Date(ts))

/**
 * API 错误页：统一样式的错误/空状态。
 *
 * 视觉：居中大图标（20% 透明）+ 主文案"加载失败" + 具体错误信息。
 * 原来是一行红字，改成 MIUI 空态形态后更醒目也更有层次。
 */
@Composable
fun ErrorState(message: String, modifier: Modifier = Modifier) {
    Box(modifier = modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        MiuixEmptyState(
            title = "加载失败",
            subtitle = message,
            icon = androidx.compose.material.icons.Icons.Filled.Warning,
        )
    }
}

/** 加载中占位。 */
@Composable
fun LoadingState(modifier: Modifier = Modifier) {
    Box(modifier = modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        CircularProgressIndicator()
    }
}

/**
 * ApiResult 辅助：成功取值、失败取 null（屏内自行转错误态）。
 */
fun <T> ApiResult<T>.dataOrNull(): T? = (this as? ApiResult.Ok)?.data

/**
 * confidence 标色：user_stated（确定）/ synthesized（综合）/ inferred（推断）。
 *
 * 取值沿用原有语义色，但提亮一档以适配 MIUI 的浅灰底色与 pill 标签形态。
 */
fun confidenceColor(confidence: String): Color = when (confidence) {
    "user_stated" -> Color(0xFF2E9E45) // 绿：用户亲述
    "synthesized" -> Color(0xFF3482FF) // 蓝：跨源综合（对齐 MIUI 主色）
    else -> Color(0xFFF08A24)          // 橙：合理推断
}

/** kind 显示名。 */
fun kindLabel(kind: String): String = when (kind) {
    "episodic" -> "情节"
    "semantic" -> "语义"
    "procedural" -> "程序"
    "user_model" -> "画像"
    else -> kind
}

/** FilterChip 用 kind 短标签。 */
fun kindChipLabel(kind: String): String = when (kind) {
    "episodic" -> "情节"
    "semantic" -> "语义"
    "procedural" -> "程序"
    "user_model" -> "画像"
    else -> kind
}

/** FilterChip 用 status 短标签。 */
fun statusChipLabel(status: String): String = when (status) {
    "active" -> "生效"
    "superseded" -> "已取代"
    "archived" -> "已归档"
    "deleted" -> "已删除"
    else -> status
}

/** confidence 显示名（user_stated/synthesized/inferred）。 */
fun confidenceLabel(confidence: String): String = when (confidence) {
    "user_stated" -> "亲述"
    "synthesized" -> "综合"
    "inferred" -> "推断"
    else -> confidence
}

/** status 显示名。 */
fun statusLabel(status: String): String = when (status) {
    "active" -> "生效"
    "superseded" -> "已取代"
    "archived" -> "已归档"
    "deleted" -> "已删除"
    else -> status
}

/**
 * 小标签（记忆卡片右上角 kind/status 等）。
 *
 * 改为 MIUI pill 形：全圆角 + 14% 同色底，比原来的 6dp 圆角方块更像小米的标签。
 */
@Composable
fun SmallTag(text: String, color: Color, modifier: Modifier = Modifier) {
    MiuixTag(text = text, color = color, modifier = modifier)
}

/** 会话状态点色。 */
fun sessionStateColor(state: String): Color = when (state) {
    "active" -> Color(0xFF2E9E45)
    "warm" -> Color(0xFFF08A24)
    else -> Color(0xFF8C93B0)
}

/**
 * 通用信息卡片。
 *
 * 原来用 surfaceVariant 的 Material Card，现在改用 MIUIX Card（方圆形圆角 + 无阴影），
 * 靠 background(#F7F7F7) 与 surfaceContainer(#FFFFFF) 的层次差异浮起卡片。
 */
@Composable
fun InfoCard(modifier: Modifier = Modifier, content: @Composable ColumnScope.() -> Unit) {
    Card(
        modifier = modifier.fillMaxWidth(),
        colors = CardDefaults.defaultColors(
            color = MiuixTheme.colorScheme.surfaceContainer,
        ),
    ) {
        MiuixRowContent(content = content)
    }
}

/**
 * 标签 + 值行。
 *
 * 改为调用 MIUIX 版实现，左标签右值两端对齐。
 */
@Composable
fun LabeledValue(label: String, value: String, modifier: Modifier = Modifier) {
    MiuixLabeledValue(label = label, value = value, modifier = modifier)
}
