package com.briqt.moke.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.TopAppBarColors
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.draw.shadow
import androidx.compose.foundation.combinedClickable
import androidx.compose.ui.text.style.TextOverflow
import com.briqt.moke.ui.theme.MokeIcons
import com.briqt.moke.ui.theme.MokeMono
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.material3.Badge
import androidx.compose.material3.RadioButton
import androidx.compose.material3.TextButton
import androidx.compose.material3.Switch
import com.briqt.moke.data.ThemeMode
import com.briqt.moke.net.NetworkRecovery
import com.briqt.moke.net.RecoveryKind
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.IconButton
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.material3.MenuDefaults
import androidx.compose.foundation.border
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.unit.DpOffset
import com.briqt.moke.ui.theme.mokeMenuBorder
import com.briqt.moke.ui.theme.mokeSwitchColors
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.hideFromAccessibility
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.briqt.moke.R
import com.briqt.moke.data.KeyboardMode
import com.briqt.moke.data.ScrollMode
import com.briqt.moke.terminal.FontSpec
import com.briqt.moke.ui.theme.MokeDimens
import com.briqt.moke.ui.theme.MokeShapes
import com.briqt.moke.ui.theme.extra
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.material3.LocalMinimumInteractiveComponentSize
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import com.briqt.moke.terminal.BackgroundKeepalive
import kotlinx.coroutines.delay

/** 徽标 / 能力标签规格：文案 + 强调色（背景取该色的淡版）。 */
data class BadgeSpec(val text: String, val color: Color)

/**
 * 统一小徽标（能力标签 / 状态标签）：强调色文字 + 同色淡背景 + 统一胶囊圆角。
 * 收敛此前分散的 TagChip(secondaryContainer,5dp) 与 FontsScreen.Badge(0.16f,6dp)，
 * 使同一批标签在下拉与卡片里长得一致。协议徽标（等宽、紧贴文字的内联变体）见 ProtocolBadge。
 */
@Composable
fun MokeBadge(text: String, color: Color, modifier: Modifier = Modifier) {
    Surface(
        color = color.copy(alpha = MokeDimens.badgeAlpha),
        shape = MokeShapes.pill,
        modifier = modifier,
    ) {
        Text(
            text,
            color = color,
            fontSize = 11.sp,
            fontWeight = FontWeight.Medium,
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
        )
    }
}

/**
 * 字体能力标签（内置 / 本地 / 中文 / 连字）及其配色，供字体管理卡片与外观页下拉共用，
 * 保证同一字体的标签在两处颜色/文案一致。为可在非 @Composable 的 map 中调用，
 * 颜色与文案由调用方在 @Composable 作用域预取后传入。
 */
fun fontCapabilityBadges(
    spec: FontSpec,
    bundled: String,
    local: String,
    cjk: String,
    ligature: String,
    tertiary: Color,
    primary: Color,
    secondary: Color,
): List<BadgeSpec> = buildList {
    if (spec.bundled) add(BadgeSpec(bundled, tertiary))
    if (spec.userUploaded) add(BadgeSpec(local, tertiary))
    if (spec.cjk) add(BadgeSpec(cjk, primary))
    if (spec.ligature) add(BadgeSpec(ligature, secondary))
}

/*
 * A list is rows on the page, without a ground or lines of their own; room above a heading sets groups apart. What is
 * marked starts at 20 from the edge and what is said at 54, on every page. The padding of the row is part of that, so
 * that the ground of the current row reaches out around both.
 */
internal val RowSide = 6.dp
internal val RowPad = 14.dp
internal val RowIcon = 20.dp
private val RowIconTextGap = 14.dp
private val RowOneLine = 48.dp
private val RowTwoLines = 56.dp

@Composable
internal fun SectionHeader(
    text: String,
    modifier: Modifier = Modifier,
    startPadding: Dp = RowPad,
    topPadding: Dp = 12.dp,
) {
    Text(
        text,
        style = MaterialTheme.typography.labelMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = modifier.padding(start = startPadding, top = topPadding, bottom = 4.dp).semantics { heading() },
    )
}

/** 设置分组：相邻的 [NavRow] / [SwitchRow]。 */
@Composable
fun SettingsGroup(modifier: Modifier = Modifier, content: @Composable ColumnScope.() -> Unit) {
    Column(modifier = modifier.fillMaxWidth(), content = content)
}

/** The ground of a row that is shown in the middle, or was picked: filled, with a short bar at its start. */
@Composable
internal fun Modifier.current(on: Boolean): Modifier {
    if (!on) return this
    val bar = MaterialTheme.colorScheme.onSurface
    return background(MaterialTheme.colorScheme.surfaceContainerHighest).drawBehind {
        val height = 18.dp.toPx(); val width = 3.dp.toPx()
        val x = if (layoutDirection == androidx.compose.ui.unit.LayoutDirection.Rtl) size.width - 5.dp.toPx() - width else 5.dp.toPx()
        drawRoundRect(bar, Offset(x, (size.height - height) / 2), androidx.compose.ui.geometry.Size(width, height), androidx.compose.ui.geometry.CornerRadius(width / 2))
    }.semantics { selected = true }
}

/** 设置行外壳。 */
@Composable
private fun SettingsRowShell(
    onClick: (() -> Unit)?,
    modifier: Modifier = Modifier,
    current: Boolean = false,
    lines: Int = 1,
    content: @Composable RowScope.() -> Unit,
) {
    Row(
        modifier = modifier
            .fillMaxWidth()
            .clip(MokeShapes.card)
            .current(current)
            .then(if (onClick != null) Modifier.clickable(onClick = onClick) else Modifier)
            .heightIn(min = if (lines > 1) RowTwoLines else RowOneLine)
            .padding(horizontal = RowPad, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        content = content,
    )
}

@Composable
internal fun RowGlyph(icon: ImageVector, tint: Color = MaterialTheme.colorScheme.onSurfaceVariant) =
    Icon(icon, contentDescription = null, tint = tint, modifier = Modifier.size(RowIcon))

@Composable
private fun RowScope.SettingsRowText(title: String, subtitle: String) {
    Column(modifier = Modifier.weight(1f).padding(start = RowIconTextGap, end = 8.dp)) {
        Text(title, style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurface)
        if (subtitle.isNotEmpty()) {
            Text(subtitle, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

/**
 * 统一「设置入口行」：图标 + 标题 + 副标题，整行可点。与系统设置一样不画行尾箭头。
 */
@Composable
fun NavRow(
    icon: ImageVector,
    title: String,
    subtitle: String = "",
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    /** 行尾点一枚 6dp 朱砂圆点（用于"远端有更新"、"网络待登录"等无打扰提示）。 */
    showDot: Boolean = false,
    /** Its page is shown beside the menu. */
    current: Boolean = false,
) {
    SettingsRowShell(onClick = onClick, modifier = modifier, current = current, lines = if (subtitle.isEmpty()) 1 else 2) {
        RowGlyph(icon)
        SettingsRowText(title, subtitle)
        if (showDot) Dot()
    }
}

/** 键盘模式 → 文案资源（列表与终端菜单共用，避免两处文案漂移）。 */
fun keyboardModeLabel(m: KeyboardMode): Int = when (m) {
    KeyboardMode.SECURE -> R.string.kbmode_secure
    KeyboardMode.STANDARD -> R.string.kbmode_standard
    KeyboardMode.IME -> R.string.kbmode_ime
}

private fun keyboardModeDesc(m: KeyboardMode): Int = when (m) {
    KeyboardMode.SECURE -> R.string.kbmode_secure_desc
    KeyboardMode.STANDARD -> R.string.kbmode_standard_desc
    KeyboardMode.IME -> R.string.kbmode_ime_desc
}

/**
 * 键盘模式选择弹窗：三档带说明的单选。终端页 ⋮ 与设置页共用同一个，
 * 保证"在哪儿改都是同一个开关"。
 */
/** 当前连接的临时滑动输入方式，选择后立即生效。 */
@Composable
fun ScrollModeDialog(
    current: ScrollMode,
    onPick: (ScrollMode) -> Unit,
    onDismiss: () -> Unit,
) {
    MokeDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.scroll_mode), style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                Text(
                    stringResource(R.string.scroll_temporary),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(bottom = 8.dp),
                )
                ScrollMode.entries.forEach { m ->
                    Row(
                        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).clip(MokeShapes.control).clickable { onPick(m) }
                            .padding(vertical = 6.dp, horizontal = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        RadioButton(selected = current == m, onClick = { onPick(m) })
                        Column(Modifier.weight(1f).padding(start = 8.dp)) {
                            Text(stringResource(scrollModeLabel(m)), style = MaterialTheme.typography.bodyLarge)
                            if (m != ScrollMode.SMART) {
                                Text(
                                    stringResource(if (m == ScrollMode.WHEEL) R.string.scroll_wheel_description else R.string.scroll_arrows_description),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.action_close)) } },
    )
}

fun scrollModeLabel(m: ScrollMode): Int = when (m) {
    ScrollMode.SMART -> R.string.scroll_mode_smart
    ScrollMode.WHEEL -> R.string.scroll_mode_wheel
    ScrollMode.ARROWS -> R.string.scroll_mode_arrows
}

@Composable
fun KeyboardModeDialog(
    current: KeyboardMode,
    onPick: (KeyboardMode) -> Unit,
    onDismiss: () -> Unit,
) {
    MokeDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.keyboard_mode), style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                KeyboardMode.entries.forEach { m ->
                    Row(
                        modifier = Modifier.fillMaxWidth().clip(MokeShapes.control).clickable { onPick(m) }
                            .padding(vertical = 6.dp, horizontal = 4.dp),
                        verticalAlignment = Alignment.Top,
                    ) {
                        RadioButton(selected = current == m, onClick = { onPick(m) })
                        Column(modifier = Modifier.weight(1f).padding(start = 8.dp, top = 12.dp)) {
                            Text(stringResource(keyboardModeLabel(m)), style = MaterialTheme.typography.bodyLarge)
                            Text(
                                stringResource(keyboardModeDesc(m)),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.action_close)) } },
    )
}

/** 通用二次确认弹窗（[destructive] 时确认按钮用错误色）。 */
@Composable
fun ConfirmDialog(
    title: String,
    message: String,
    confirmLabel: String,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
    destructive: Boolean = false,
    dismissLabel: String = stringResource(R.string.action_cancel),
) {
    MokeDialog(
        onDismissRequest = onDismiss,
        title = { Text(title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold) },
        text = { Text(message, Modifier.verticalScroll(rememberScrollState()), style = MaterialTheme.typography.bodyMedium) },
        confirmButton = {
            TextButton(onClick = onConfirm) {
                Text(confirmLabel, color = if (destructive) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface)
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(dismissLabel) } },
    )
}

/** What went wrong with the page below, with the one action that may help. */
@Composable
internal fun ErrorBanner(
    message: String,
    onDismiss: () -> Unit,
    recovery: NetworkRecovery?,
    hostId: String?,
    onRecover: (NetworkRecovery) -> Unit,
) {
    Surface(color = MaterialTheme.colorScheme.errorContainer, modifier = Modifier.fillMaxWidth()) {
        CenteredItem {
            Row(
                modifier = Modifier.padding(start = 12.dp, end = 4.dp, top = 6.dp, bottom = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    message,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onErrorContainer,
                    modifier = Modifier.weight(1f),
                )
                if (recovery != null) {
                    val label = recoveryActionLabel(recovery, hostId)
                    TextButton(onClick = { onRecover(recovery) }) {
                        Text(stringResource(label), color = MaterialTheme.colorScheme.onErrorContainer)
                    }
                }
                IconButton(onClick = onDismiss) {
                    Icon(
                        MokeIcons.Close,
                        contentDescription = stringResource(R.string.action_close),
                        tint = MaterialTheme.colorScheme.onErrorContainer,
                        modifier = Modifier.size(18.dp),
                    )
                }
            }
        }
    }
}

/** A page over the one that opened it, which stays as it is underneath. [content] owns the way back. */
@Composable
internal fun FullScreenLayer(content: @Composable () -> Unit) {
    Dialog(onDismissRequest = {}, properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false, dismissOnBackPress = false, dismissOnClickOutside = false)) {
        Surface(modifier = Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background, content = content)
    }
}

/** Action labels follow structured recovery data, never translated error text. */
fun recoveryActionLabel(kind: RecoveryKind): Int = when (kind) {
    RecoveryKind.LOGIN_NETWORK -> R.string.action_login
    RecoveryKind.VIEW_NETWORK -> R.string.action_view_network
    RecoveryKind.EDIT_NETWORK -> R.string.action_edit_network
    RecoveryKind.EDIT_HOST -> R.string.action_edit_host
    RecoveryKind.RETRY -> R.string.action_retry
    RecoveryKind.USE_SSH -> R.string.action_use_ssh
}

fun recoveryActionLabel(recovery: NetworkRecovery, hostId: String?): Int = when {
    recovery.kind == RecoveryKind.EDIT_HOST && !hostId.isNullOrBlank() &&
        !recovery.targetHostId.isNullOrBlank() && recovery.targetHostId != hostId -> R.string.action_edit_jump_host
    else -> recoveryActionLabel(recovery.kind)
}

/** 明暗主题 → 文案资源。 */
fun themeModeLabel(m: ThemeMode): Int = when (m) {
    ThemeMode.SYSTEM -> R.string.theme_system
    ThemeMode.LIGHT -> R.string.theme_light
    ThemeMode.DARK -> R.string.theme_dark
}

/** 统一弹出菜单：继承主题浮层底色与 12dp 圆角，并附 1dp 细护边，消除深浅色下菜单与卡片同色粘连。 */
@Composable
fun MokeDropdownMenu(
    expanded: Boolean,
    onDismissRequest: () -> Unit,
    modifier: Modifier = Modifier,
    offset: DpOffset = DpOffset(0.dp, 0.dp),
    content: @Composable ColumnScope.() -> Unit,
) {
    androidx.compose.material3.DropdownMenu(
        expanded = expanded,
        onDismissRequest = onDismissRequest,
        modifier = modifier,
        offset = offset,
        shape = MenuDefaults.shape,
        containerColor = MenuDefaults.containerColor,
        border = mokeMenuBorder(),
        content = content,
    )
}

/** 表单内 2～4 项单选：每段一块底，选中的浮起一档，不描边、不打勾。 */
@Composable
fun MokeSegmentedChoices(
    options: List<String>,
    selectedIndex: Int,
    onSelect: (Int) -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
) {
    // 三段以上每段只有约 80dp，字再大就会从词中间断开。
    val density = LocalDensity.current
    val labelDensity = if (options.size > 2) Density(density.density, density.fontScale.coerceAtMost(1.3f)) else density
    Row(modifier.fillMaxWidth().height(IntrinsicSize.Min).selectableGroup(), horizontalArrangement = Arrangement.spacedBy(2.dp)) {
        options.forEachIndexed { index, text ->
            val chosen = selectedIndex == index
            val start = if (index == 0) 10.dp else 4.dp
            val end = if (index == options.lastIndex) 10.dp else 4.dp
            Box(
                Modifier.weight(1f).fillMaxHeight()
                    .clip(RoundedCornerShape(start, end, end, start))
                    .background(if (chosen) MaterialTheme.colorScheme.secondaryContainer else MaterialTheme.colorScheme.surface)
                    .selectable(chosen, enabled, androidx.compose.ui.semantics.Role.RadioButton) { onSelect(index) }
                    .heightIn(min = 40.dp).padding(horizontal = 6.dp, vertical = 4.dp),
                contentAlignment = Alignment.Center,
            ) {
                CompositionLocalProvider(LocalDensity provides labelDensity) {
                    Text(
                        text, maxLines = 2, overflow = TextOverflow.Ellipsis, textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                        style = MaterialTheme.typography.labelLarge, fontWeight = if (chosen) FontWeight.SemiBold else FontWeight.Medium,
                        color = (if (chosen) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant).copy(alpha = if (enabled) 1f else 0.38f),
                    )
                }
            }
        }
    }
}

/** 配置表单分组小标题（与设置页分组头字阶一致，贴合表单水平节奏）。 */
@Composable
fun FormSectionHeader(text: String, modifier: Modifier = Modifier) {
    SectionHeader(text, modifier)
}

/** 开关行：与 [NavRow] 同款外壳，右侧是无粗框色阶 Switch（整行可点即切换）。 */
@Composable
fun SwitchRow(
    icon: ImageVector,
    title: String,
    subtitle: String = "",
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
) {
    SettingsRowShell(onClick = { onCheckedChange(!checked) }, lines = if (subtitle.isEmpty()) 1 else 2) {
        RowGlyph(icon)
        SettingsRowText(title, subtitle)
        // 整行就是触控区，Switch 不再另撑 48dp 最小触控高度——否则开关行比箭头行高一截。
        CompositionLocalProvider(LocalMinimumInteractiveComponentSize provides 0.dp) {
            Switch(checked = checked, onCheckedChange = onCheckedChange, colors = mokeSwitchColors())
        }
    }
}

/**
 * 表单里的说明行：小图标 + 一段 bodySmall 文字。中性说明用 info 图标；[error] 时换错误色与警告图标，
 * 用于「必须先改正才能保存」的原因（如 mosh 选了不能转 UDP 的代理）。
 */
@Composable
fun InfoNote(text: String, modifier: Modifier = Modifier, error: Boolean = false) {
    val color = if (error) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant
    Row(modifier = modifier.semantics { if (error) liveRegion = LiveRegionMode.Polite }, horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.Top) {
        Icon(
            if (error) MokeIcons.Error else MokeIcons.Info,
            contentDescription = null,
            modifier = Modifier.padding(top = 1.dp).size(16.dp),
            tint = color,
        )
        Text(text, style = MaterialTheme.typography.bodySmall, color = color)
    }
}

/** 朱砂提示圆点：直接采用 M3 官方 6dp 无字 Badge（确保在 BadgedBox 内命中右上角 6dp 标准圆点锚位，不触发大胶囊内缩）。 */
@Composable
fun Dot(modifier: Modifier = Modifier) {
    Badge(
        modifier = modifier,
        containerColor = MaterialTheme.extra.sealFill,
    )
}

/** 浮层细线：只给浮在终端上的面板（附加键全键盘）用，页面里的卡片和列表靠底色分层、不描边。 */
@Composable
fun cardBorder(): BorderStroke = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)

/**
 * 计数角标（会话数、转发数、tmux 会话数）：与印同形的小方块，但用中性的浮起控件底——
 * 计数只是「这里有几个」，不是要你注意的事；朱砂只留给 [Dot] 那类提示。
 */
@Composable
fun CountBadge(text: String, modifier: Modifier = Modifier) {
    Box(
        modifier = modifier
            // Clear of the drawing under it.
            .offset(x = 5.dp, y = (-3).dp)
            .heightIn(min = 16.dp)
            .widthIn(min = 16.dp)
            .background(MaterialTheme.colorScheme.secondaryContainer, MokeShapes.seal)
            .padding(horizontal = 4.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text,
            color = MaterialTheme.colorScheme.onSecondaryContainer,
            fontSize = 10.sp,
            lineHeight = 12.sp,
            fontWeight = FontWeight.SemiBold,
            fontFamily = MokeMono,
        )
    }
}

/** Leads back, where there is something to go back to. */
@Composable
internal fun BackButton(onBack: (() -> Unit)?) {
    if (onBack != null) IconButton(onClick = onBack) { Icon(MokeIcons.ArrowBack, contentDescription = stringResource(R.string.action_back)) }
}

/** A page's title in its top bar: one line, and a stop for a screen reader's navigation by headings. */
@Composable
internal fun TopBarTitle(text: String) {
    Text(
        text,
        style = MaterialTheme.typography.titleLarge,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
        modifier = Modifier.semantics { heading() },
    )
}

/** The one thing to do on a page, or with [tonal] something beside it: as wide as its text. */
@Composable
fun MokeButton(onClick: () -> Unit, modifier: Modifier = Modifier, enabled: Boolean = true, tonal: Boolean = false, content: @Composable RowScope.() -> Unit) {
    val colors = if (tonal) androidx.compose.material3.ButtonDefaults.buttonColors(
        containerColor = MaterialTheme.colorScheme.surfaceContainerHighest, contentColor = MaterialTheme.colorScheme.onSurface,
    ) else androidx.compose.material3.ButtonDefaults.buttonColors()
    androidx.compose.material3.Button(onClick, modifier, enabled, MokeShapes.button, colors, contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 16.dp, vertical = 8.dp), content = content)
}

/** 各页顶栏统一配色：与页面同底。 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun mokeTopBarColors(ground: Color = MaterialTheme.colorScheme.background): TopAppBarColors = TopAppBarDefaults.topAppBarColors(
    containerColor = ground,
    scrolledContainerColor = ground,
    titleContentColor = MaterialTheme.colorScheme.onSurface,
    navigationIconContentColor = MaterialTheme.colorScheme.onSurface,
    actionIconContentColor = MaterialTheme.colorScheme.onSurfaceVariant,
)

/** 上沿 1px 细线（底栏、底部操作区与内容分界，代替阴影）。 */
@Composable
fun Modifier.topHairline(): Modifier {
    val color = MaterialTheme.colorScheme.outlineVariant
    return drawBehind { drawLine(color, Offset(0f, 0f), Offset(size.width, 0f), strokeWidth = 1.dp.toPx()) }
}

/** 下沿 1px 细线（顶栏与内容分界）。 */
@Composable
fun Modifier.bottomHairline(): Modifier {
    val color = MaterialTheme.colorScheme.outlineVariant
    return drawBehind {
        val y = size.height - 0.5.dp.toPx()
        drawLine(color, Offset(0f, y), Offset(size.width, y), strokeWidth = 1.dp.toPx())
    }
}

/**
 * 主机、会话这类列表的一行：与设置行同一版式。
 *
 * 可拖动时（[dragHandle] 非空）整行就是拖动区：长按后移动是拖动排序，长按后原地松手由列表回调弹出菜单；
 * 这时行自己的长按只用来吞掉长按后的单击。不可拖时长按直接调 [onLongClick]。
 */
@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
@Composable
fun ListRow(
    /** An icon or a [StateDot], centred on the line all marks stand on. */
    mark: @Composable () -> Unit,
    title: String,
    subtitle: androidx.compose.ui.text.AnnotatedString?,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    onLongClick: (() -> Unit)? = null,
    dragHandle: Modifier? = null,
    dragging: Boolean = false,
    maxLines: Int = 1,
    /** What is shown in the middle, or in front. */
    current: Boolean = false,
    trailing: @Composable RowScope.() -> Unit = {},
) {
    val longClick: (() -> Unit)? = if (dragHandle != null) ({}) else onLongClick
    Row(
        modifier = modifier
            .fillMaxWidth()
            .then(if (dragging) Modifier.shadow(6.dp, MokeShapes.card) else Modifier)
            .clip(MokeShapes.card)
            .then(if (dragging) Modifier.background(MaterialTheme.colorScheme.surfaceContainerHigh) else Modifier.current(current))
            .then(
                if (longClick != null) Modifier.combinedClickable(onClick = onClick, onLongClick = longClick)
                else Modifier.clickable(onClick = onClick)
            )
            // 拖动检测要排在点击之后（更靠内，先拿到事件）：点击的长按判定一触发就吞掉后续事件，排在前面拖动就收不到。
            .then(dragHandle ?: Modifier)
            .heightIn(min = if (subtitle == null) RowOneLine else RowTwoLines)
            .padding(start = RowPad, end = 2.dp, top = 4.dp, bottom = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.size(RowIcon), contentAlignment = Alignment.Center) { mark() }
        Column(
            modifier = Modifier.weight(1f).padding(start = RowIconTextGap, end = 4.dp),
        ) {
            Text(
                title,
                style = MaterialTheme.typography.bodyLarge,
                fontWeight = if (subtitle == null) FontWeight.Normal else FontWeight.Medium,
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = maxLines,
                overflow = TextOverflow.Ellipsis,
            )
            if (subtitle != null) Text(
                subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = maxLines,
                overflow = TextOverflow.Ellipsis,
            )
        }
        trailing()
    }
}

/** Filled while there is a connection, hollow without one, so that it does not say so by its colour alone. */
@Composable
fun StateDot(on: Boolean) {
    val color = if (on) MaterialTheme.extra.ok else MaterialTheme.colorScheme.outline
    Box(Modifier.size(if (on) 8.dp else 9.dp).then(
        if (on) Modifier.background(color, androidx.compose.foundation.shape.CircleShape)
        else Modifier.border(1.5.dp, color, androidx.compose.foundation.shape.CircleShape)))
}

/** What a machine said, in a line of the interface: an address, a path, a time, a size. */
@Composable
fun dataText(text: String): androidx.compose.ui.text.AnnotatedString =
    androidx.compose.ui.text.AnnotatedString(text, androidx.compose.ui.text.SpanStyle(fontFamily = com.briqt.moke.ui.theme.MokeMono, fontSize = 12.sp))

/** 左沿 1px 细线（右侧栏与内容分界）。 */
@Composable
fun Modifier.startHairline(): Modifier {
    val color = MaterialTheme.colorScheme.outlineVariant
    return drawBehind { drawLine(color, Offset(0.5.dp.toPx(), 0f), Offset(0.5.dp.toPx(), size.height), strokeWidth = 1.dp.toPx()) }
}

/** 右沿 1px 细线（侧边导航栏与内容分界）。 */
@Composable
fun Modifier.endHairline(): Modifier {
    val color = MaterialTheme.colorScheme.outlineVariant
    return drawBehind {
        val x = size.width - 0.5.dp.toPx()
        drawLine(color, Offset(x, 0f), Offset(x, size.height), strokeWidth = 1.dp.toPx())
    }
}

/**
 * 设置行式下拉：与 [NavRow] 同高同排版，当前值靠右显示，点整行在行下展开选项（选项排版同 [RichDropdown]）。
 * 设置页里用它代替带浮动标签的方框下拉——后者高一截、又是另一种样式，夹在分组行之间显得乱。
 */
@Composable
fun DropdownSettingRow(
    icon: ImageVector,
    title: String,
    options: List<DropdownOption>,
    selectedId: String,
    onSelect: (String) -> Unit,
    missingTitle: String = "—",
) {
    var open by remember { mutableStateOf(false) }
    val selected = options.firstOrNull { it.id == selectedId }
    val valueMaxWidth = if (rememberWindowAdaptiveSpec().constrainReadableWidth) 280.dp else 168.dp
    // 大字号下名称和当前值并排会互相挤碎：当前值改放名称下面。
    val valueBelow = largeText()
    SettingsRowShell(onClick = { open = true }) {
        RowGlyph(icon)
        SettingsRowText(title, if (valueBelow) selected?.title ?: missingTitle else "")
        Box {
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (!valueBelow) Text(
                    selected?.title ?: missingTitle,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = androidx.compose.ui.text.style.TextAlign.End,
                    modifier = Modifier.widthIn(max = valueMaxWidth),
                )
                Icon(MokeIcons.ArrowDropDown, contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            MokeDropdownMenu(expanded = open, onDismissRequest = { open = false }) {
                options.forEach { opt ->
                    val isSelected = opt.id == selectedId
                    androidx.compose.material3.DropdownMenuItem(
                        text = { OptionRow(opt, selected = isSelected) },
                        trailingIcon = if (isSelected && opt.status == null) {
                            { Icon(MokeIcons.Check, contentDescription = null, modifier = Modifier.size(18.dp)) }
                        } else null,
                        onClick = { onSelect(opt.id); open = false },
                        modifier = Modifier
                            .padding(horizontal = 4.dp)
                            .clip(MokeShapes.control)
                            .background(
                                if (isSelected) MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.5f)
                                else Color.Transparent,
                            ),
                    )
                }
            }
        }
    }
}

/**
 * 设置行式数值滑块：名称、−、滑块、+、当前值在一行（与其它设置行同高）。滑块快调（离散步进），± 单档精调。
 */
@Composable
fun SliderSettingRow(
    icon: ImageVector,
    title: String,
    valueText: String,
    value: Float,
    valueRange: ClosedFloatingPointRange<Float>,
    steps: Int,
    onValue: (Float) -> Unit,
    onMinus: () -> Unit,
    onPlus: () -> Unit,
) {
    // The slider says both the name and the value.
    val name: @Composable (Modifier) -> Unit = {
        Text(title, style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurface,
            modifier = it.semantics { hideFromAccessibility() })
    }
    val number: @Composable () -> Unit = {
        Text(
            valueText,
            fontFamily = com.briqt.moke.ui.theme.MokeMono,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = androidx.compose.ui.text.style.TextAlign.End,
            modifier = Modifier.widthIn(min = 36.dp).semantics { hideFromAccessibility() },
        )
    }
    val controls: @Composable RowScope.(Modifier) -> Unit = { button ->
        androidx.compose.material3.IconButton(onClick = onMinus, modifier = button) {
            Icon(MokeIcons.Remove, contentDescription = stringResource(R.string.decrease), modifier = Modifier.size(18.dp))
        }
        CompositionLocalProvider(LocalMinimumInteractiveComponentSize provides 0.dp) {
            androidx.compose.material3.Slider(
                value = value.coerceIn(valueRange.start, valueRange.endInclusive),
                onValueChange = onValue,
                valueRange = valueRange,
                steps = steps,
                // 墨色滑块：滑钮与已走过的轨道是正文墨，刻度点不画（字号有 30 多档，点会连成一串）。
                colors = androidx.compose.material3.SliderDefaults.colors(
                    thumbColor = MaterialTheme.colorScheme.onSurface,
                    activeTrackColor = MaterialTheme.colorScheme.onSurface,
                    inactiveTrackColor = MaterialTheme.colorScheme.surfaceContainerHighest,
                    activeTickColor = androidx.compose.ui.graphics.Color.Transparent,
                    inactiveTickColor = androidx.compose.ui.graphics.Color.Transparent,
                ),
                modifier = Modifier.weight(1f).height(32.dp).semantics { contentDescription = title; stateDescription = valueText },
            )
        }
        androidx.compose.material3.IconButton(onClick = onPlus, modifier = button) {
            Icon(MokeIcons.Add, contentDescription = stringResource(R.string.increase), modifier = Modifier.size(18.dp))
        }
    }
    SettingsRowShell(onClick = null) {
        RowGlyph(icon)
        if (largeText()) {
            // 大字号下名称和数值会把滑块挤没：滑块另起一行。
            Column(Modifier.weight(1f).padding(start = RowIconTextGap)) {
                Row(verticalAlignment = Alignment.CenterVertically) { name(Modifier.weight(1f)); number() }
                Row(verticalAlignment = Alignment.CenterVertically) { controls(Modifier) }
            }
        } else {
            name(Modifier.padding(start = RowIconTextGap, end = 4.dp).widthIn(min = 52.dp, max = 120.dp))
            controls(Modifier.size(32.dp))
            number()
        }
    }
}

/**
 * Observes system permission/channel/whitelist state across settings/dialog returns, including
 * short delayed re-checks (`250ms` and `800ms`) for asynchronous system service propagation.
 */
@Composable
fun <T> rememberSystemState(extraTrigger: Any? = Unit, query: (android.content.Context) -> T): T {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val currentQuery by androidx.compose.runtime.rememberUpdatedState(query)
    var state by remember(context) {
        mutableStateOf(currentQuery(context))
    }
    val skipFirstImmediate = remember(context) { booleanArrayOf(true) }
    LaunchedEffect(lifecycleOwner, context, extraTrigger) {
        if (!skipFirstImmediate[0]) {
            state = currentQuery(context)
        }
        lifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            if (skipFirstImmediate[0]) {
                skipFirstImmediate[0] = false
            } else {
                state = currentQuery(context)
            }
            delay(250)
            state = currentQuery(context)
            delay(550)
            state = currentQuery(context)
        }
    }
    return state
}

@Composable
fun rememberIgnoringBatteryOptimizations(extraTrigger: Any? = Unit): Boolean =
    rememberSystemState(extraTrigger, BackgroundKeepalive::isIgnoringBatteryOptimizations)
