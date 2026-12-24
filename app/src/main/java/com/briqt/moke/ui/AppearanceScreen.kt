package com.briqt.moke.ui

import android.graphics.Typeface
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.briqt.moke.R
import com.briqt.moke.terminal.FontInstallState
import com.briqt.moke.terminal.HostTerminalSession
import com.briqt.moke.terminal.PreviewTransport
import com.briqt.moke.terminal.TermColorScheme
import com.briqt.moke.terminal.TerminalController
import com.briqt.moke.terminal.TerminalGlyphs
import com.briqt.moke.terminal.TerminalThemes
import com.briqt.moke.ui.theme.MokeDimens
import com.briqt.moke.ui.theme.MokeIcons
import com.briqt.moke.ui.theme.MokeShapes
import com.briqt.moke.ui.theme.Tone
import com.briqt.moke.ui.theme.hasWallpaperColors
import com.termux.view.TerminalView
import kotlinx.coroutines.launch

private fun hex(s: String): Color = Color(android.graphics.Color.parseColor(s))

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AppearanceScreen(
    themeMode: com.briqt.moke.data.ThemeMode,
    /** A [Tone]'s id, or [Tone.WALLPAPER]. */
    tone: String,
    onThemeMode: (com.briqt.moke.data.ThemeMode) -> Unit,
    onTone: (String) -> Unit,
    schemeId: String,
    lightSchemeId: String,
    schemeFollowsTheme: Boolean,
    /** 当前实际生效的配色（联动开启时可能是 [lightSchemeId]）——预览与终端都用它。 */
    effectiveSchemeId: String,
    primaryFontId: String,
    fallbackFontId: String,
    fonts: List<com.briqt.moke.terminal.FontSpec>,
    fontStates: Map<String, FontInstallState>,
    fontSizeSp: Float,
    lineSpacing: Float,
    letterSpacing: Float,
    cursorStyle: Int,
    cursorBlink: Boolean,
    resolveTypeface: (String, String) -> Typeface,
    onSelectScheme: (String) -> Unit,
    onSelectLightScheme: (String) -> Unit,
    onSchemeFollowsTheme: (Boolean) -> Unit,
    onSelectPrimary: (String) -> Unit,
    onSelectFallback: (String) -> Unit,
    onFontSize: (Float) -> Unit,
    onLineSpacing: (Float) -> Unit,
    onLetterSpacing: (Float) -> Unit,
    onCursorStyle: (Int) -> Unit,
    onCursorBlink: (Boolean) -> Unit,
    onResetDefaults: () -> Unit,
    onOpenFonts: () -> Unit,
    onBack: (() -> Unit)?,
) {
    // 能力标签在 @Composable 作用域先取好（capTags 是普通局部函数，内部不能调 stringResource）。
    val tagBundled = stringResource(R.string.tag_bundled)
    val tagLocal = stringResource(R.string.tag_local)
    val tagCjk = stringResource(R.string.tag_cjk)
    val tagLigature = stringResource(R.string.tag_ligature)
    val tagLight = stringResource(R.string.tag_light_scheme)
    val defaultSchemeTitle = stringResource(R.string.scheme_default)
    // 标签配色在 @Composable 作用域先取好（下方 capTags 等在普通 map 中构造 BadgeSpec）。
    // 能力标签一律中性：标签只说明事实，不抢可点元素的注意力。
    val cTertiary = MaterialTheme.colorScheme.onSurfaceVariant
    val cPrimary = MaterialTheme.colorScheme.onSurfaceVariant
    val cSecondary = MaterialTheme.colorScheme.onSurfaceVariant

    fun installed(id: String) = fontStates[id] is FontInstallState.Installed
    // 走共享 fontCapabilityBadges：与字体管理卡片里的同批标签文案/配色完全一致。
    fun capTags(spec: com.briqt.moke.terminal.FontSpec) =
        fontCapabilityBadges(spec, tagBundled, tagLocal, tagCjk, tagLigature, cTertiary, cPrimary, cSecondary)
    // 主字体：内置 + 已安装（含用户上传）
    val primaryOptions = fonts.filter { it.bundled || installed(it.id) }.map { spec ->
        DropdownOption(
            id = spec.id,
            title = spec.name,
            subtitle = spec.license.takeIf { it.isNotEmpty() },
            tags = capTags(spec),
        )
    }
    // 回退字体：无 + 已安装的含中文字体（回退用来补 Latin 缺失字形，如中文）。
    val fallbackOptions = listOf(DropdownOption(id = "", title = stringResource(R.string.fallback_none))) +
        fonts.filter { (it.bundled || installed(it.id)) && (it.cjk || it.userUploaded) }.map { spec ->
            DropdownOption(
                id = spec.id,
                title = spec.name,
                tags = if (spec.userUploaded) listOf(BadgeSpec(tagLocal, cTertiary)) else listOf(BadgeSpec(tagCjk, cPrimary)),
            )
        }
    // 配色列表：浅色方案打「浅色」标，便于在以暗色为主的列表里一眼分辨。
    val schemeOptions = TerminalThemes.all.map { s ->
        DropdownOption(
            id = s.id,
            title = if (s.id == TerminalThemes.DEFAULT_ID || s.id == TerminalThemes.DEFAULT_LIGHT_ID) defaultSchemeTitle else s.name,
            tags = if (!s.isDark) listOf(BadgeSpec(tagLight, cSecondary)) else emptyList(),
            leading = { SchemeSwatches(s) },
        )
    }

    val snackbarState = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()
    var overflowOpen by remember { mutableStateOf(false) }
    // Snackbar 文案在 @Composable 作用域先取好（协程里不能调 stringResource）。
    val resetDoneMsg = stringResource(R.string.reset_done)
    // 恢复默认会覆盖字体 / 配色 / 字号 / 光标：危险操作统一二次确认，不提供"撤销"。
    var confirmReset by remember { mutableStateOf(false) }
    if (confirmReset) {
        ConfirmDialog(
            title = stringResource(R.string.reset_default),
            message = stringResource(R.string.reset_default_confirm),
            confirmLabel = stringResource(R.string.reset_default),
            destructive = true,
            onConfirm = {
                confirmReset = false
                onResetDefaults()
                scope.launch { snackbarState.showSnackbar(resetDoneMsg, duration = SnackbarDuration.Short) }
            },
            onDismiss = { confirmReset = false },
        )
    }

    Scaffold(
        snackbarHost = { SnackbarHost(snackbarState) },
        topBar = {
            TopAppBar(
                title = { TopBarTitle(stringResource(R.string.menu_appearance)) },
                navigationIcon = { BackButton(onBack) },
                actions = {
                    Box {
                        IconButton(onClick = { overflowOpen = true }) {
                            Icon(MokeIcons.MoreVert, contentDescription = stringResource(R.string.action_more))
                        }
                        MokeDropdownMenu(expanded = overflowOpen, onDismissRequest = { overflowOpen = false }) {
                            DropdownMenuItem(
                                text = { Text(stringResource(R.string.reset_default)) },
                                leadingIcon = { Icon(MokeIcons.RestartAlt, contentDescription = null, modifier = Modifier.size(20.dp)) },
                                onClick = {
                                    overflowOpen = false
                                    confirmReset = true
                                },
                            )
                        }
                    }
                },
                expandedHeight = MokeDimens.topBarHeight,
                colors = mokeTopBarColors(),
            )
        },
    ) { padding ->
        androidx.compose.foundation.layout.BoxWithConstraints(Modifier.fillMaxSize()) {
        // On its side a phone has no height for both.
        val beside = maxWidth >= 640.dp && maxHeight < 480.dp
        // 控制区分组：字体 → 排版 → 配色 → 光标。恢复默认收进顶栏 ⋮。
        // 用 bodyMedium 收敛正文/输入框字号，与外层列表页一致（进设置页不再明显变大）；间距/内边距也向列表页看齐。
        val controls: @Composable (Modifier) -> Unit = { controlsModifier ->
            CompositionLocalProvider(LocalTextStyle provides MaterialTheme.typography.bodyMedium) {
                CenteredScrollColumn(
                    modifier = controlsModifier,
                    contentPadding = PaddingValues(bottom = padding.calculateBottomPadding()),
                ) {
                // 「界面」= 应用自身的明暗与取色；与下方「配色」（终端调色板）分成两个分区，避免混淆。
                SectionHeader(stringResource(R.string.section_ui))
                val themeOptions = com.briqt.moke.data.ThemeMode.entries.map {
                    DropdownOption(it.name, stringResource(themeModeLabel(it)))
                }
                SettingsGroup {
                    DropdownSettingRow(
                        icon = MokeIcons.Contrast,
                        title = stringResource(R.string.menu_theme),
                        options = themeOptions,
                        selectedId = themeMode.name,
                        onSelect = { onThemeMode(com.briqt.moke.data.ThemeMode.valueOf(it)) },
                    )
                    DropdownSettingRow(
                        icon = MokeIcons.Colorize,
                        title = stringResource(R.string.menu_tone),
                        options = Tone.entries.map { t -> DropdownOption(t.id, stringResource(toneLabel(t)), leading = { ToneSample(t.sample) }) } +
                            if (hasWallpaperColors) listOf(DropdownOption(Tone.WALLPAPER, stringResource(R.string.tone_wallpaper), leading = { Icon(MokeIcons.Palette, contentDescription = null, Modifier.size(24.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant) })) else emptyList(),
                        selectedId = if (tone == Tone.WALLPAPER && hasWallpaperColors) tone else Tone.of(tone).id,
                        onSelect = onTone,
                    )
                }

                SectionHeader(stringResource(R.string.section_font))
                // 字体、排版都用与设置一级页同款的分组行：一样的行高与对齐，当前值靠右。
                SettingsGroup {
                    DropdownSettingRow(
                        icon = MokeIcons.MatchCase,
                        title = stringResource(R.string.primary_font),
                        options = primaryOptions,
                        selectedId = primaryFontId,
                        onSelect = onSelectPrimary,
                    )
                    DropdownSettingRow(
                        icon = MokeIcons.Translate,
                        title = stringResource(R.string.fallback_font),
                        options = fallbackOptions,
                        selectedId = fallbackFontId,
                        onSelect = onSelectFallback,
                    )
                    // 常驻入口：进入字体管理下载/上传/设角色。
                    NavRow(
                        icon = MokeIcons.FontDownload,
                        title = stringResource(R.string.font_manage_title),
                        onClick = onOpenFonts,
                    )
                }

                SectionHeader(stringResource(R.string.section_typography))
                // 字号 0.5 步进；行距/字距 0.1 步进。滑块快调 + ± 精调。
                val sliders = listOf(R.string.font_size, R.string.line_spacing, R.string.letter_spacing).map { stringResource(it) }
                SettingsGroup {
                SliderSettingRow(
                    icon = MokeIcons.FormatSize,
                    title = stringResource(R.string.font_size),
                    valueText = fmtFontSize(fontSizeSp),
                    value = fontSizeSp,
                    valueRange = 8f..24f,
                    steps = 31,
                    onValue = onFontSize,
                    onMinus = { onFontSize(fontSizeSp - 0.5f) },
                    onPlus = { onFontSize(fontSizeSp + 0.5f) },
                    titles = sliders,
                )
                SliderSettingRow(
                    icon = MokeIcons.FormatLineSpacing,
                    title = stringResource(R.string.line_spacing),
                    valueText = String.format("%.1f", lineSpacing),
                    value = lineSpacing,
                    valueRange = 0.7f..1.3f,
                    steps = 5,
                    onValue = onLineSpacing,
                    onMinus = { onLineSpacing((lineSpacing - 0.1f).coerceIn(0.7f, 1.3f)) },
                    onPlus = { onLineSpacing((lineSpacing + 0.1f).coerceIn(0.7f, 1.3f)) },
                    titles = sliders,
                )
                SliderSettingRow(
                    icon = MokeIcons.FormatLetterSpacing,
                    title = stringResource(R.string.letter_spacing),
                    valueText = String.format("%.1f", letterSpacing),
                    value = letterSpacing,
                    valueRange = 0.7f..1.3f,
                    steps = 5,
                    onValue = onLetterSpacing,
                    onMinus = { onLetterSpacing((letterSpacing - 0.1f).coerceIn(0.7f, 1.3f)) },
                    onPlus = { onLetterSpacing((letterSpacing + 0.1f).coerceIn(0.7f, 1.3f)) },
                    titles = sliders,
                )
                }

                SectionHeader(stringResource(R.string.section_colors))
                // 联动开启后拆成两套（深色用 / 浅色用），关闭时只有一套——避免平时多摆一个用不上的选项。
                SettingsGroup {
                    SwitchRow(
                        icon = MokeIcons.Contrast,
                        title = stringResource(R.string.scheme_follows_theme),
                        checked = schemeFollowsTheme,
                        onCheckedChange = onSchemeFollowsTheme,
                    )
                    DropdownSettingRow(
                        icon = if (schemeFollowsTheme) MokeIcons.DarkMode else MokeIcons.Palette,
                        title = stringResource(if (schemeFollowsTheme) R.string.color_scheme_dark else R.string.color_scheme),
                        options = schemeOptions,
                        selectedId = schemeId,
                        onSelect = onSelectScheme,
                    )
                    if (schemeFollowsTheme) {
                        DropdownSettingRow(
                            icon = MokeIcons.LightMode,
                            title = stringResource(R.string.color_scheme_light),
                            options = schemeOptions,
                            selectedId = lightSchemeId,
                            onSelect = onSelectLightScheme,
                        )
                    }
                }

                SectionHeader(stringResource(R.string.section_cursor))
                val cursorOptions = listOf(R.string.cursor_block, R.string.cursor_underline, R.string.cursor_bar)
                    .mapIndexed { i, res -> DropdownOption(i.toString(), stringResource(res)) }
                SettingsGroup {
                    DropdownSettingRow(
                        icon = MokeIcons.TextSelectStart,
                        title = stringResource(R.string.cursor_style),
                        options = cursorOptions,
                        selectedId = cursorStyle.toString(),
                        onSelect = { onCursorStyle(it.toInt()) },
                    )
                    SwitchRow(
                        icon = MokeIcons.Timelapse,
                        title = stringResource(R.string.cursor_blink),
                        checked = cursorBlink,
                        onCheckedChange = onCursorBlink,
                    )
                }
            }
        }
        }

        if (beside) {
            Box(
                modifier = Modifier.fillMaxSize().padding(top = padding.calculateTopPadding()),
                contentAlignment = Alignment.TopCenter,
            ) {
                Row(
                    modifier = Modifier.fillMaxHeight().widthIn(max = 1080.dp).fillMaxWidth(),
                ) {
                    AppearancePreview(
                        // 预览必须跟"眼下真正生效"的那套一致，否则联动开启时改一个下拉、预览却不动。
                        schemeId = effectiveSchemeId,
                        primaryFontId = primaryFontId,
                        fallbackFontId = fallbackFontId,
                        fontSizeSp = fontSizeSp,
                        lineSpacing = lineSpacing,
                        letterSpacing = letterSpacing,
                        cursorStyle = cursorStyle,
                        cursorBlink = cursorBlink,
                        resolveTypeface = resolveTypeface,
                        modifier = Modifier
                            .weight(0.42f)
                            .fillMaxHeight()
                            .padding(12.dp)
                            .previewCard(),
                    )
                    controls(Modifier.weight(0.58f))
                }
            }
        } else {
            Column(modifier = Modifier.fillMaxSize().padding(top = padding.calculateTopPadding()), horizontalAlignment = Alignment.CenterHorizontally) {
                // 预览高度按样张 5 行估算：含中文回退时行高偏大（≈ 字号×行距×1.6dp）+ 上下留白。
                // 上限 200dp：大字号时不至于吃掉整块滚动区（超出部分终端内部滚动，色带仍在底部可见）。
                val previewHeight = (fontSizeSp * lineSpacing * 1.6f * 5 + 40).dp.coerceAtMost(200.dp)
                // 顶部固定实时预览：字体/字号/配色/光标任一改动都即时反映
                AppearancePreview(
                    // 预览必须跟"眼下真正生效"的那套一致，否则联动开启时改一个下拉、预览却不动。
                    schemeId = effectiveSchemeId,
                    primaryFontId = primaryFontId,
                    fallbackFontId = fallbackFontId,
                    fontSizeSp = fontSizeSp,
                    lineSpacing = lineSpacing,
                    letterSpacing = letterSpacing,
                    cursorStyle = cursorStyle,
                    cursorBlink = cursorBlink,
                    resolveTypeface = resolveTypeface,
                    modifier = Modifier
                        .widthIn(max = MokeDimens.contentMaxWidth)
                        .fillMaxWidth()
                        .height(previewHeight)
                        .padding(12.dp)
                        .previewCard(),
                )
                controls(Modifier.weight(1f))
            }
        }
        }
    }
}

@Composable
private fun Modifier.previewCard(): Modifier =
    clip(MokeShapes.card).border(1.dp, MaterialTheme.colorScheme.outlineVariant, MokeShapes.card)

private fun toneLabel(tone: Tone): Int = when (tone) {
    Tone.INK -> R.string.tone_ink
    Tone.PAPER -> R.string.tone_paper
    Tone.BAMBOO -> R.string.tone_bamboo
    Tone.HILLS -> R.string.tone_hills
    Tone.DUSK -> R.string.tone_dusk
}

@Composable
private fun ToneSample(color: Color) {
    Box(Modifier.size(24.dp).background(color, androidx.compose.foundation.shape.CircleShape))
}

/** 配色前导：5 个小色块（背景 / 红 / 绿 / 蓝 / 前景）。 */
@Composable
private fun SchemeSwatches(s: TermColorScheme) {
    Row(
        modifier = Modifier.clip(MokeShapes.xs),
        horizontalArrangement = Arrangement.spacedBy(0.dp),
    ) {
        listOf(s.bg, s.ansi[1], s.ansi[2], s.ansi[4], s.fg).forEach { c ->
            Box(modifier = Modifier.size(width = 7.dp, height = 22.dp).background(hex(c)))
        }
    }
}

/**
 * 实时预览：真 TerminalView 渲染紧凑样张（Latin+中文+符号+0-15 色带），随外观设置即时变化。
 * 配色即时换：重新 applyToTerminal + 对预览屏 `resetPalette()`，内核按新调色板出新帧。
 */
@Composable
private fun AppearancePreview(
    schemeId: String,
    primaryFontId: String,
    fallbackFontId: String,
    fontSizeSp: Float,
    lineSpacing: Float,
    letterSpacing: Float,
    cursorStyle: Int,
    cursorBlink: Boolean,
    resolveTypeface: (String, String) -> Typeface,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val controller = remember { TerminalController(context) }
    val view = remember { TerminalView(context, null).apply { setGlyphPainter(TerminalGlyphs()) } }
    val preview = remember { PreviewTransport(context) }
    val session = remember { HostTerminalSession(preview, controller) }
    val density = LocalDensity.current.density
    val background = remember(schemeId) {
        runCatching { android.graphics.Color.parseColor(TerminalThemes.byId(schemeId).bg) }
            .getOrDefault(android.graphics.Color.BLACK)
    }

    DisposableEffect(Unit) {
        controller.view = view
        view.setTerminalViewClient(controller)
        view.isFocusable = false
        view.isFocusableInTouchMode = false
        controller.cursorStyle = cursorStyle
        controller.cursorBlink = cursorBlink
        val px = Math.round(fontSizeSp * density)
        view.setTextSize(px)
        view.setTypeface(resolveTypeface(primaryFontId, fallbackFontId))
        view.setFontSpacing(lineSpacing, letterSpacingEm(letterSpacing))
        view.attachSession(session)
        onDispose {
            if (controller.view === view) controller.view = null
            session.dispose()
        }
    }

    // 字号/字距/字体改列数时，样张由内核本地链路在新尺寸下重画（内容顶格、色带常在）；列数不变时按新度量重画已确认的帧。
    LaunchedEffect(primaryFontId, fallbackFontId) {
        view.setTypeface(resolveTypeface(primaryFontId, fallbackFontId))
        view.onScreenUpdated()
    }
    LaunchedEffect(fontSizeSp) {
        view.setTextSize(Math.round(fontSizeSp * density))
        view.onScreenUpdated()
    }
    LaunchedEffect(lineSpacing, letterSpacing) {
        view.setFontSpacing(lineSpacing, letterSpacingEm(letterSpacing))
        view.onScreenUpdated()
    }
    LaunchedEffect(cursorStyle) {
        controller.cursorStyle = cursorStyle
        session.emulator?.setCursorStyle()
        view.onScreenUpdated()
    }
    LaunchedEffect(cursorBlink) {
        controller.cursorBlink = cursorBlink
        view.setTerminalCursorBlinkerState(cursorBlink, false)
    }
    LaunchedEffect(schemeId) {
        // 确保全局调色板=当前所选，再刷新预览 emulator 的调色板（顺序无关）。
        TerminalThemes.byId(schemeId).applyToTerminal()
        session.emulator?.resetPalette()
        // 与终端页同因：默认背景那片 renderer 不画，得由 View 自己铺，否则预览会露出应用底色。
        view.setBackgroundColor(background)
        view.onScreenUpdated()
    }

    // 留白与终端同底色，文字不被卡片圆角切到，左缘与下方各行标题对齐。
    TerminalCanvas(
        view,
        controller,
        modifier.background(Color(background)).padding(horizontal = 16.dp, vertical = 6.dp),
    )
}
