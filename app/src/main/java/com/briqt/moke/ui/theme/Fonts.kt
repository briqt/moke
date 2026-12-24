package com.briqt.moke.ui.theme

import android.content.Context
import android.graphics.Typeface
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.core.content.res.ResourcesCompat
import com.briqt.moke.R

/**
 * 终端字体（JetBrains Mono, OFL；没有的中文由系统字体补上）。只用在终端里，以及装着代码的框里：编辑器、代码预览、
 * 私钥、发往终端的文本。界面自己的文字一律用系统默认字体，地址、路径、时间、数字和按键上的字也是。
 */
val MokeMono: FontFamily = FontFamily(Font(R.font.jetbrains_mono))

/** 供 TerminalView（Android View 层）使用的等宽 Typeface。加载失败回退系统 MONOSPACE。 */
fun mokeMonoTypeface(context: Context): Typeface =
    ResourcesCompat.getFont(context, R.font.jetbrains_mono) ?: Typeface.MONOSPACE
