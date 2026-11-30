package goto.app.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import goto.app.data.ApiResult
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

// ==================== 共享小组件（M3-B 简洁务实：Card/Chip/Text 足够） ====================

/** epoch 毫秒 → "MM-dd HH:mm"。 */
fun formatTs(ts: Long): String =
    if (ts <= 0) "-" else SimpleDateFormat("MM-dd HH:mm", Locale.getDefault()).format(Date(ts))

/**
 * API 错误页：统一空态/错误展示。
 */
@Composable
fun ErrorState(message: String, modifier: Modifier = Modifier) {
    Box(modifier = modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        Text(
            "加载失败：$message",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.error,
            modifier = Modifier.padding(24.dp),
        )
    }
}

/** 加载中占位。 */
@Composable
fun LoadingState(modifier: Modifier = Modifier) {
    Box(modifier = modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        androidx.compose.material3.CircularProgressIndicator()
    }
}

/**
 * ApiResult 辅助：成功取值、失败取 null（屏内自行转错误态）。
 */
fun <T> ApiResult<T>.dataOrNull(): T? = (this as? ApiResult.Ok)?.data

/**
 * confidence 标色：user_stated（确定）/ synthesized（综合）/ inferred（推断）。
 */
fun confidenceColor(confidence: String): Color = when (confidence) {
    "user_stated" -> Color(0xFF2E7D32) // 绿：用户亲述
    "synthesized" -> Color(0xFF1565C0) // 蓝：跨源综合
    else -> Color(0xFFEF6C00)          // 橙：合理推断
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

/** 小标签（记忆卡片右上角 kind/status 等）。 */
@Composable
fun SmallTag(text: String, color: Color, modifier: Modifier = Modifier) {
    Box(
        modifier = modifier
            .background(color.copy(alpha = 0.14f), RoundedCornerShape(6.dp))
            .padding(horizontal = 8.dp, vertical = 3.dp),
    ) {
        Text(text, style = MaterialTheme.typography.labelSmall, color = color)
    }
}

/** 会话状态点色。 */
fun sessionStateColor(state: String): Color = when (state) {
    "active" -> Color(0xFF2E7D32)
    "warm" -> Color(0xFFEF6C00)
    else -> Color(0xFF757575)
}

/** 通用信息行卡片。 */
@Composable
fun InfoCard(modifier: Modifier = Modifier, content: @Composable ColumnScope.() -> Unit) {
    Card(
        modifier = modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant),
    ) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp), content = content)
    }
}

/** 标签 + 值行。 */
@Composable
fun LabeledValue(label: String, value: String, modifier: Modifier = Modifier) {
    Row(modifier = modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(
            label,
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.weight(1f),
        )
        Text(value, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium)
    }
}
