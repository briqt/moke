package com.briqt.moke.ui.theme

import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/**
 * This height, or as much more as one line in each of [lines] and [around] need at the system's font size.
 * Small text grows more than large text there, and a line keeps its proportion to the size of its text.
 */
@Composable
internal fun Dp.fitting(vararg lines: TextStyle, around: Dp): Dp = with(LocalDensity.current) {
    maxOf(this@fitting, lines.fold(around) { sum, it -> sum + it.fontSize.toDp() * (it.lineHeight.value / it.fontSize.value) })
}

/** 墨客杂项设计常量（非颜色 / 非形状）。集中放置，避免同一数值在多页各写一遍。 */
object MokeDimens {
    /** 终端顶栏高度：标题只有一行小字，系统字号放到最大（2 倍）也放得下，不占终端的地方。 */
    val terminalTopBarHeight = 48.dp

    /** 各页 TopAppBar 的统一高度：平时与终端顶栏一致，大字号下标题放不下时才长高。 */
    val topBarHeight: Dp @Composable get() = terminalTopBarHeight.fitting(MaterialTheme.typography.titleMedium, around = 4.dp)


    /** 徽标 / 能力标签底色透明度：在强调色上叠一层淡背景（统一原 0.15/0.16 两种取值）。 */
    const val badgeAlpha = 0.16f

    /** 非终端阅读/表单页面在大屏下的最大内容宽度。 */
    val contentMaxWidth = 700.dp

    /** 终端页底部附加快捷键与浮层控制栏在宽屏下的最大宽度。 */
    val terminalControlsMaxWidth = 680.dp
}
