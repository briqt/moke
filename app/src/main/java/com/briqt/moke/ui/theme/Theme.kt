package com.briqt.moke.ui.theme

import android.os.Build
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.LocalTextSelectionColors
import androidx.compose.foundation.text.selection.TextSelectionColors
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextFieldDefaults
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
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

// 全量映射 M3 角色：凡组件会用到的 container/tertiary/surfaceContainer* 都显式给值，
// 否则未定义角色会回退到 Material3 默认紫。
// 主色 = 正文墨色：按钮、开关、单选、滑块、进度条都是墨，靠字重与填充区分层次，不靠色相。
private val InkScheme = darkColorScheme(
    primary = InkText,
    onPrimary = InkBg,
    primaryContainer = InkLifted,
    onPrimaryContainer = InkText,
    inversePrimary = InkControl,

    secondary = InkText,
    onSecondary = InkBg,
    secondaryContainer = InkLifted,
    onSecondaryContainer = InkText,

    tertiary = InkText,
    onTertiary = InkBg,
    tertiaryContainer = InkControl,
    onTertiaryContainer = InkText,

    background = InkBg,
    onBackground = InkText,
    surface = InkSurface,
    onSurface = InkText,
    surfaceVariant = InkControl,
    onSurfaceVariant = InkMuted,
    // 不取主色：M3 会按层级把 surfaceTint 叠到表面上，墨色叠上去只会把表面染灰；浮层靠下方 surfaceContainer* 明度递增分层。
    surfaceTint = InkSurface,

    surfaceContainerLowest = InkBg,
    surfaceContainerLow = InkSurfaceLow,
    surfaceContainer = InkMenu,
    surfaceContainerHigh = InkDialog,
    surfaceContainerHighest = InkControl,
    surfaceBright = InkLifted,
    surfaceDim = InkBg,

    inverseSurface = InkText,
    inverseOnSurface = InkBg,

    error = InkDanger,
    onError = InkOnDanger,
    errorContainer = InkDangerContainer,
    onErrorContainer = InkOnDangerContainer,

    outline = InkOutline,
    outlineVariant = InkHairline,
    scrim = Color(0xFF000000),
)

private val PaperScheme = lightColorScheme(
    primary = PaperText,
    onPrimary = PaperDialog,
    primaryContainer = PaperLifted,
    onPrimaryContainer = PaperText,
    inversePrimary = PaperControl,

    secondary = PaperText,
    onSecondary = PaperDialog,
    secondaryContainer = PaperLifted,
    onSecondaryContainer = PaperText,

    tertiary = PaperText,
    onTertiary = PaperDialog,
    tertiaryContainer = PaperControl,
    onTertiaryContainer = PaperText,

    background = PaperBg,
    onBackground = PaperText,
    surface = PaperSurface,
    onSurface = PaperText,
    surfaceVariant = PaperControl,
    onSurfaceVariant = PaperMuted,
    surfaceTint = PaperSurface,

    surfaceContainerLowest = PaperBg,
    surfaceContainerLow = PaperSurfaceLow,
    surfaceContainer = PaperDialog,
    surfaceContainerHigh = PaperDialog,
    surfaceContainerHighest = PaperControl,
    surfaceBright = PaperDialog,
    surfaceDim = PaperLifted,

    inverseSurface = PaperText,
    inverseOnSurface = PaperDialog,

    error = PaperDanger,
    onError = PaperOnDanger,
    errorContainer = PaperDangerContainer,
    onErrorContainer = PaperOnDangerContainer,

    outline = PaperOutline,
    outlineVariant = PaperHairline,
    scrim = Color(0xFF000000),
)

/**
 * M3 之外的品牌色。三种彩色各管一件事，互不借用：
 * - [seal] 朱砂：只做光标（输入框）和 [sealFill] 的实心小印（角标、未读提示）。不做文字、按钮、选中态。
 * - [ok] 状态绿：只表示状态（延迟良好、在线、成功）。
 * - 危险用 M3 的 error（胭脂），只用于危险操作的文字和报错。
 */
@Immutable
data class MokeExtraColors(
    val seal: Color,
    val sealFill: Color,
    val onSealFill: Color,
    val ok: Color,
)

private val InkExtra = MokeExtraColors(seal = InkSeal, sealFill = SealFill, onSealFill = OnSealFill, ok = InkOk)
private val PaperExtra = MokeExtraColors(seal = PaperSeal, sealFill = SealFill, onSealFill = OnSealFill, ok = PaperOk)

private val LocalMokeColors = staticCompositionLocalOf { InkExtra }

/** 品牌扩展色：`MaterialTheme.extra.ok` 等。 */
val MaterialTheme.extra: MokeExtraColors
    @Composable get() = LocalMokeColors.current

/**
 * 圆角阶梯与一级分段卡片（16dp）保持同族同心：
 * - extraSmall (12dp)：OutlinedTextField、DropdownMenu、ExposedDropdownMenu、Snackbar 等控件与浮层菜单；
 * - small (8dp)：小型芯片与菜单内选中块；
 * - medium (12dp) / large (16dp)：中等容器与分段卡片；
 * - extraLarge (24dp)：AlertDialog 与 ModalBottomSheet 顶部圆角。
 */
private val MokeMaterialShapes = Shapes(
    extraSmall = RoundedCornerShape(12.dp),
    small = RoundedCornerShape(8.dp),
    medium = RoundedCornerShape(12.dp),
    large = RoundedCornerShape(16.dp),
    extraLarge = RoundedCornerShape(24.dp),
)

/**
 * 字阶：标题用半粗，说明字常规，labelLarge 保持 M3 标准 Medium（避免全局菜单项与芯片被动变半粗）；
 * 字距比 M3 默认收紧（默认值按拉丁字母定，中文会显得松散）。
 */
private val MokeTypography: Typography = Typography().let { t ->
    t.copy(
        headlineSmall = t.headlineSmall.copy(fontSize = 20.sp, lineHeight = 28.sp, fontWeight = FontWeight.SemiBold),
        titleLarge = t.titleLarge.copy(fontSize = 20.sp, lineHeight = 28.sp, fontWeight = FontWeight.SemiBold),
        titleMedium = t.titleMedium.copy(fontWeight = FontWeight.SemiBold, letterSpacing = 0.1.sp),
        titleSmall = t.titleSmall.copy(fontWeight = FontWeight.SemiBold, letterSpacing = 0.1.sp),
        bodyLarge = t.bodyLarge.copy(letterSpacing = 0.15.sp),
        bodyMedium = t.bodyMedium.copy(letterSpacing = 0.1.sp),
        bodySmall = t.bodySmall.copy(letterSpacing = 0.2.sp),
        labelLarge = t.labelLarge.copy(letterSpacing = 0.1.sp),
        labelMedium = t.labelMedium.copy(letterSpacing = 0.2.sp),
        labelSmall = t.labelSmall.copy(letterSpacing = 0.2.sp),
    )
}

@Composable
fun mokeFieldBorderColor(): Color = MaterialTheme.colorScheme.outline.copy(alpha = 0.42f)

/**
 * 输入框统一配色：保持 OutlinedTextField 官方透明内底以完美贴合浮动标签切线（在页面、弹窗与抽屉上均无色块补丁），
 * 常态使用柔和细描边、聚焦时显正文墨色描边，光标与选区手柄为朱砂印色。
 */
@Composable
fun mokeTextFieldColors(): TextFieldColors {
    val restingBorder = mokeFieldBorderColor()
    return OutlinedTextFieldDefaults.colors(
        focusedBorderColor = MaterialTheme.colorScheme.onSurface,
        unfocusedBorderColor = restingBorder,
        disabledBorderColor = restingBorder.copy(alpha = 0.5f),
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
    uncheckedTrackColor = MaterialTheme.colorScheme.surfaceContainerHighest,
    uncheckedBorderColor = Color.Transparent,
    disabledCheckedBorderColor = Color.Transparent,
    disabledUncheckedBorderColor = Color.Transparent,
)

/** 弹出菜单统一微护边：深浅色下均以 1dp 细线勾勒浮层边界，不靠浓重阴影切分层次。 */
@Composable
fun mokeMenuBorder(): BorderStroke = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)

/**
 * 应用主题。[darkTheme] 由调用方按「跟随系统 / 浅色 / 深色」解析后传入；
 * [dynamicColor] 为真且系统支持（Android 12+）时中性色取自壁纸，朱砂与状态绿不变。
 */
@Composable
fun MokeTheme(
    darkTheme: Boolean = true,
    dynamicColor: Boolean = false,
    content: @Composable () -> Unit,
) {
    val context = LocalContext.current
    val scheme = when {
        dynamicColor && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S ->
            if (darkTheme) dynamicDarkColorScheme(context) else dynamicLightColorScheme(context)
        darkTheme -> InkScheme
        else -> PaperScheme
    }
    val extra = if (darkTheme) InkExtra else PaperExtra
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
