package com.briqt.moke.ui.theme

import android.os.Build
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.LocalTextSelectionColors
import androidx.compose.foundation.text.selection.TextSelectionColors
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.material3.Shapes
import androidx.compose.material3.SwitchColors
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.TextFieldColors
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/** Every role a component may ask for is given, or it would fall back to Material's own violet. */
private fun scheme(c: Palette, dark: Boolean): ColorScheme {
    val on = if (dark) c.page else c.dialog
    val base = if (dark) darkColorScheme() else lightColorScheme()
    return base.copy(
        primary = c.text, onPrimary = on, primaryContainer = c.lifted, onPrimaryContainer = c.text, inversePrimary = c.control,
        secondary = c.text, onSecondary = on, secondaryContainer = c.lifted, onSecondaryContainer = c.text,
        tertiary = c.text, onTertiary = on, tertiaryContainer = c.control, onTertiaryContainer = c.text,
        background = c.page, onBackground = c.text, surface = c.pane, onSurface = c.text,
        surfaceVariant = c.control, onSurfaceVariant = c.muted,
        // 不取主色：M3 会按层级把 surfaceTint 叠到表面上，墨色叠上去只会把表面染灰。
        surfaceTint = c.pane,
        surfaceContainerLowest = c.page, surfaceContainerLow = c.sheet, surfaceContainer = c.menu,
        surfaceContainerHigh = c.dialog, surfaceContainerHighest = c.control,
        surfaceBright = if (dark) c.lifted else c.dialog, surfaceDim = if (dark) c.page else c.lifted,
        inverseSurface = c.text, inverseOnSurface = on,
        error = if (dark) InkDanger else PaperDanger, onError = if (dark) InkOnDanger else PaperOnDanger,
        errorContainer = if (dark) InkDangerContainer else PaperDangerContainer,
        onErrorContainer = if (dark) InkOnDangerContainer else PaperOnDangerContainer,
        outline = c.outline, outlineVariant = c.hairline, scrim = if (dark) Color(0x70000000) else Color(0x3314161A),
    )
}

/**
 * M3 之外的品牌色。三种彩色各管一件事，互不借用：
 * - [seal] 朱砂：只做光标（输入框）和「有会话需要处理」的方点；角标上有字，用 [sealFill]。不做文字、按钮、选中态。
 * - [ok] 状态绿：只表示状态（延迟良好、在线、成功）。
 * - 危险用 M3 的 error（胭脂），只用于危险操作的文字和报错。
 */
@Immutable
data class MokeExtraColors(
    val seal: Color,
    val sealFill: Color,
    val onSealFill: Color,
    val ok: Color,
    /** Under the list and the side of a wide window. */
    val ground: Color,
    /** Under a row that lies on the page. */
    val row: Color,
    /** Under a field there, which has to be seen as a place to fill. */
    val field: Color,
)

/** On a dark page a row is only just lighter than what it lies on, or a list becomes a stack of grey blocks. */
private fun extras(dark: Boolean, scheme: ColorScheme) =
    if (dark) MokeExtraColors(InkSeal, SealFill, OnSealFill, InkOk, ground = scheme.surface,
        row = scheme.onSurface.copy(alpha = .045f), field = scheme.onSurface.copy(alpha = .07f))
    else MokeExtraColors(PaperSeal, SealFill, OnSealFill, PaperOk, ground = scheme.background,
        row = scheme.surfaceContainerLow, field = scheme.surfaceContainerLow)

private val LocalMokeColors = staticCompositionLocalOf { extras(true, scheme(Tone.INK.dark, true)) }

/** 品牌扩展色：`MaterialTheme.extra.ok` 等。 */
val MaterialTheme.extra: MokeExtraColors
    @Composable get() = LocalMokeColors.current

/** Four steps: 4 for a label, 8 for keys, 12 for rows, fields and menus, 20 for what lies over the page. */
private val MokeMaterialShapes = Shapes(
    extraSmall = RoundedCornerShape(12.dp),
    small = RoundedCornerShape(8.dp),
    medium = RoundedCornerShape(12.dp),
    large = RoundedCornerShape(12.dp),
    extraLarge = RoundedCornerShape(20.dp),
)

/**
 * The five sizes of Material: 16, 14, 12 and 11 as they are, and 18 in place of 22 for the title of a page, which has little
 * to say in a tool. What a row, a field or a dialog is called is 16; what explains it, the name of a group, a button and an
 * entry of a menu are 14. Nothing sets a size of its own but the keys and the terminal. Letters stand closer than by
 * default, which is set for Latin and too loose for Chinese.
 */
private val MokeTypography: Typography = Typography().let { t ->
    fun TextStyle.set(size: Int, line: Int, weight: FontWeight = FontWeight.Normal) =
        copy(fontSize = size.sp, lineHeight = line.sp, fontWeight = weight, letterSpacing = 0.1.sp)
    t.copy(
        headlineSmall = t.headlineSmall.set(18, 24, FontWeight.SemiBold),
        titleLarge = t.titleLarge.set(18, 24, FontWeight.SemiBold),
        titleMedium = t.titleMedium.set(16, 24, FontWeight.SemiBold),
        titleSmall = t.titleSmall.set(14, 20, FontWeight.Medium),
        bodyLarge = t.bodyLarge.set(16, 24),
        bodyMedium = t.bodyMedium.set(14, 20),
        bodySmall = t.bodySmall.set(12, 17),
        labelLarge = t.labelLarge.set(14, 20, FontWeight.Medium),
        labelMedium = t.labelMedium.set(12, 16, FontWeight.Medium),
        labelSmall = t.labelSmall.set(11, 15, FontWeight.Medium),
    )
}

/** Whether what is shown lies on a dialog or a sheet, where a field needs a ground of its own to be seen. */
val LocalRaised = staticCompositionLocalOf { false }

/** Under a field and what else can be picked. On a dialog or a sheet it is worked out from that. */
val MaterialTheme.fieldGround: Color
    @Composable get() = if (LocalRaised.current) colorScheme.onSurface.copy(alpha = .06f) else extra.field

/** The same, for the one that is picked. */
val MaterialTheme.pickedGround: Color
    @Composable get() = if (LocalRaised.current) colorScheme.onSurface.copy(alpha = .16f) else colorScheme.secondaryContainer

/** 输入框：填充、不描边，比列表行亮一档；光标与选区手柄为朱砂印色。 */
@Composable
fun mokeTextFieldColors(): TextFieldColors {
    val ground = MaterialTheme.fieldGround
    return TextFieldDefaults.colors(
        focusedContainerColor = ground,
        unfocusedContainerColor = ground,
        disabledContainerColor = ground,
        errorContainerColor = ground,
        focusedIndicatorColor = Color.Transparent,
        unfocusedIndicatorColor = Color.Transparent,
        disabledIndicatorColor = Color.Transparent,
        errorIndicatorColor = Color.Transparent,
        focusedLabelColor = MaterialTheme.colorScheme.onSurfaceVariant,
        cursorColor = MaterialTheme.extra.seal,
        selectionColors = TextSelectionColors(
            handleColor = MaterialTheme.extra.seal,
            backgroundColor = MaterialTheme.extra.seal.copy(alpha = 0.3f),
        ),
    )
}

/** 无描边色阶开关：隐藏未开启态的 2dp 粗描边，靠轨道与滑钮墨色阶梯表达开合，融入无描边分段卡片。 */
@Composable
fun mokeSwitchColors(): SwitchColors = SwitchDefaults.colors(
    checkedThumbColor = MaterialTheme.colorScheme.onPrimary,
    checkedTrackColor = MaterialTheme.colorScheme.primary,
    checkedBorderColor = Color.Transparent,
    uncheckedThumbColor = MaterialTheme.colorScheme.onSurfaceVariant,
    uncheckedTrackColor = MaterialTheme.colorScheme.secondaryContainer,
    uncheckedBorderColor = Color.Transparent,
    disabledCheckedBorderColor = Color.Transparent,
    disabledUncheckedBorderColor = Color.Transparent,
)

/** 弹出菜单统一微护边：深浅色下均以 1dp 细线勾勒浮层边界，不靠浓重阴影切分层次。 */
@Composable
fun mokeMenuBorder(): BorderStroke = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)

/** Whether [Tone.WALLPAPER] can be had. */
val hasWallpaperColors: Boolean get() = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S

/** [darkTheme] is worked out by the caller; [tone] is the id of a [Tone], or [Tone.WALLPAPER]. */
@Composable
fun MokeTheme(
    darkTheme: Boolean = true,
    tone: String = Tone.INK.id,
    content: @Composable () -> Unit,
) {
    val context = LocalContext.current
    val dynamic = tone == Tone.WALLPAPER && hasWallpaperColors
    val palette = Tone.of(tone).let { if (darkTheme) it.dark else it.light }
    val scheme = remember(darkTheme, tone, context, LocalConfiguration.current) {
        if (dynamic) (if (darkTheme) dynamicDarkColorScheme(context) else dynamicLightColorScheme(context)).let {
            // A chosen row is filled like in the other tones, and the page is the lowest level.
            it.copy(scrim = if (darkTheme) Color(0x70000000) else Color(0x3314161A), surface = it.surfaceContainerLow, background = it.surface, primary = it.onSurface, onPrimary = it.surface)
        } else scheme(palette, darkTheme)
    }
    val extra = extras(darkTheme, scheme)
    MaterialTheme(
        colorScheme = scheme,
        shapes = MokeMaterialShapes,
        typography = MokeTypography,
    ) {
        CompositionLocalProvider(
            LocalMokeColors provides extra,
            LocalTextSelectionColors provides TextSelectionColors(
                handleColor = extra.seal,
                backgroundColor = extra.seal.copy(alpha = 0.3f),
            ),
            content = content,
        )
    }
}
