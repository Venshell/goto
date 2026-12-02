package goto.app.ui.theme

import androidx.compose.ui.unit.dp

/**
 * MIUIX / HyperOS 间距与尺寸常量。
 *
 * 为什么单独抽一份常量而不是就地写数字：
 * MIUI 的观感很大程度来自"节奏统一"——同一个 App 里所有页面左右边距一致、
 * 所有分组间距一致，用户滑动时不会觉得某页突然变挤或变松。
 * 把数值集中在此，任何页面都取同一个来源，避免各屏各写一套导致节奏散掉。
 */
object Dimens {

    // ---------- 页面级 ----------

    /**
     * 页面左右安全边距 16dp。
     * MIUI 系统设置页的列表容器左右就是 16dp，这是 MIUI 与 Material 少见的"相同值"，
     * 但 MIUI 靠更大的卡片内边距把视觉重心往里收，所以最终观感更松。
     */
    val PagePadding = 16.dp

    /**
     * 分组之间 24dp。
     * 比卡片间距明显大一档，用来表达"这里换了一个话题"。
     * 若与卡片间距同值，分组标题会失去分隔语义，整页糊成一片。
     */
    val SectionSpacing = 24.dp

    /**
     * 分组标题与它下属内容之间 8dp。
     * 只比行内间距大一档——标题必须"贴着"自己的内容，才不会让人误以为它属于上一组。
     */
    val SectionHeaderSpacing = 8.dp

    /**
     * 卡片之间 12dp。
     * 小于分组间距、大于行内间距，形成三级层次：行内 < 卡片 < 分组。
     */
    val CardSpacing = 12.dp

    // ---------- 卡片级 ----------

    /**
     * 卡片内边距 16dp。
     * MIUI 大卡片常用 16–20dp；这里取 16dp 以容纳本 App 密集的信息行
     * （标签 + 正文 + 元数据三行），取 20dp 会让单张记忆卡过高、一屏看不到几条。
     */
    val CardPadding = 16.dp

    /** 卡片内元素纵向间距 8dp（MIUI 卡片内部行距偏松）。 */
    val CardInnerSpacing = 8.dp

    // ---------- 列表项级 ----------

    /**
     * 列表项高度 56dp。
     * MIUI 设置项的标准高度区间是 56–64dp；56dp 是其中最适合"一屏多行"的一档。
     */
    val ListItemHeight = 56.dp

    /** 列表项左右内边距 16dp，与页面边距对齐，保证文字左缘成一条线。 */
    val ListItemPadding = 16.dp

    /** 列表项左侧图标/头像方块 40dp（MIUI 列表项标配尺寸）。 */
    val ListItemIconSize = 40.dp

    /**
     * 图标方块圆角 10dp。
     * 40dp 方块配 10dp 圆角 ≈ 四分之一，接近 HyperOS 图标的"连续曲率方圆形"观感，
     * 比正圆更克制，又比直角更柔和。
     */
    val ListItemIconCorner = 10.dp

    // ---------- 空态/错误态 ----------

    /**
     * 空态大图标 64dp。
     * MIUI 空态用明显大于正文的图标建立视觉焦点，再用低透明度（0.2）压住，
     * 避免空态喧宾夺主——它只是提示，不是内容。
     */
    val EmptyIconSize = 64.dp

    /** 空态图标透明度 0.2（与 MIUI 空态一致，弱化但不消失）。 */
    const val EmptyIconAlpha = 0.2f

    // ---------- 分隔线 ----------

    /**
     * 分隔线 0.5dp。
     * MIUI 用极细线做"暗示性分隔"，而不是 Material 那种一眼可见的实线。
     * 0.5dp 在高密度屏上渲染为 1–2 物理像素，刚好可辨又不抢视线。
     * 注意：MIUIX 库默认 DividerDefaults.Thickness 是 0.75dp，
     * 本 App 的分组列表更密集，用 0.5dp 更接近 MIUI 设置页的观感。
     */
    val DividerThickness = 0.5.dp

    /** 分隔线透明度 0.08（配合 onSurface 使用，比库默认的实色更淡）。 */
    const val DividerAlpha = 0.08f
}
