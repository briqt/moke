package com.briqt.moke.ui.theme

import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.unit.dp

/**
 * 墨客统一圆角档位。此前 3/4/5/6/8/12/20dp 散落在各组件里、相近元素各自为政；
 * 收敛成一套有语义的档位，让同类元素同档。数值本身仍可调，但只改这一处。
 */
object MokeShapes {
    /** 附加键键帽。 */
    val keycap = RoundedCornerShape(4.dp)

    /** 全键盘面板：浮在终端之上的一块面，只圆上边两角（下边贴着常驻附加键行）。 */
    val keyPanel = RoundedCornerShape(topStart = 14.dp, topEnd = 14.dp)

    /** 极小圆角：色块、下拉项裁剪等。 */
    val xs = RoundedCornerShape(4.dp)

    /** 徽标 / 能力标签胶囊（统一原 4/5/6dp 三种）。 */
    val pill = RoundedCornerShape(6.dp)

    /** 可点的轻量面：标题栏下拉胶囊、分组头、弹窗选项行。 */
    val control = RoundedCornerShape(8.dp)

    /** 卡片、分段列表一组的外沿、预览框。 */
    val cardRadius = 12.dp
    val card = RoundedCornerShape(cardRadius)

    /** 按钮、分段选择的外沿。 */
    val button = RoundedCornerShape(10.dp)

    /** 小印（角标、需要处理的方点）：实心方块，圆角很小，与启动图标的印同形。 */
    val seal = RoundedCornerShape(2.dp)

    /** 浮层胶囊（如缩放提示）。 */
    val floating = RoundedCornerShape(20.dp)
}
