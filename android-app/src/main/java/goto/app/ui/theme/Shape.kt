package goto.app.ui.theme

import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.unit.dp

/**
 * MIUIX 圆角规格。
 *
 * 为什么不用 Material 的 Shapes 体系：
 * Material3 的 Shape 是"全局小/中/大"三档语义，而 MIUI 的圆角是**按组件类型**定的——
 * 卡片比按钮大、Chip 是全圆、图标方块介于两者之间。
 * 用 Material 的三档去套会丢掉这层区分，所以这里按组件语义直接给值。
 *
 * 注意：MIUIX 的 Card/Button/TextField 都接收 `cornerRadius: Dp` 参数，
 * 优先传库参数（还能拿到方圆形 squircle 效果），不要把 shape 硬贴到 Modifier 上。
 * 本文件只用于库组件覆盖不到的地方（如自绘标签、图片裁剪）。
 */
object Shapes {

    /**
     * 大卡片圆角 20dp。
     * material 默认 12dp 在 MIUI 里会显得"硬"。20dp 是 HyperOS 大卡片的标准值，
     * 让卡片边缘明显内收，配合 16dp 内边距形成柔和的容器感。
     */
    val CardCorner = 20.dp

    /**
     * 常规卡片/弹层圆角 16dp。
     * MIUIX 的 CardDefaults.CornerRadius 也是 16dp，此处保持一致，
     * 供需要显式指定时引用。
     */
    val CardCornerSmall = 16.dp

    /**
     * 按钮/输入框圆角 16dp。
     * 与 MIUIX ButtonDefaults.CornerRadius 对齐（Material 默认是 20dp 全圆角，
     * MIUI 的按钮更"方"一些，16dp 更接近）。
     */
    val ButtonCorner = 16.dp

    /**
     * Chip 全圆角。
     * MIUI 的标签/筛选片是标准胶囊形，用 CircleShape 而非大数值圆角，
     * 这样无论 chip 多高都不会出现"圆角超过半高"导致的形变。
     */
    val ChipShape = CircleShape

    /** 小标签（置信度/状态）圆角 6dp——小尺寸元素配小圆角，避免看起来像按钮。 */
    val TagShape = RoundedCornerShape(6.dp)

    /** 图标方块圆角 10dp（与 Dimens.ListItemIconCorner 一致）。 */
    val IconCorner = RoundedCornerShape(10.dp)
}
