package com.briqt.moke.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Badge
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LocalMinimumInteractiveComponentSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.MenuDefaults
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBarColors
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.hideFromAccessibility
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.DpOffset
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import com.briqt.moke.R
import com.briqt.moke.data.KeyboardMode
import com.briqt.moke.data.RemoteCloseAction
import com.briqt.moke.data.ScrollMode
import com.briqt.moke.data.ThemeMode
import com.briqt.moke.net.NetworkRecovery
import com.briqt.moke.net.RecoveryKind
import com.briqt.moke.terminal.BackgroundKeepalive
import com.briqt.moke.terminal.FontSpec
import com.briqt.moke.terminal.SessionMark
import com.briqt.moke.ui.theme.LocalRaised
import com.briqt.moke.ui.theme.MokeDimens
import com.briqt.moke.ui.theme.MokeIcons
import com.briqt.moke.ui.theme.MokeShapes
import com.briqt.moke.ui.theme.extra
import com.briqt.moke.ui.theme.mokeMenuBorder
import com.briqt.moke.ui.theme.mokeSwitchColors
import com.briqt.moke.ui.theme.fieldGround
import com.briqt.moke.ui.theme.pickedGround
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
            style = MaterialTheme.typography.labelSmall,
            modifier = Modifier.padding(horizontal = 6.dp, vertical = 1.dp),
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
 * Rows that belong together are the segmented list of Material: each has a ground, with a small gap to the next, and
 * the group is round at its corners. It starts where the fields of a form do. A list as long as that of files has no
 * ground: there the names are all there is to see.
 */
internal val RowSide = 12.dp
/** Beside rows without a ground of their own. */
internal val PlainRowSide = 6.dp
internal val RowPad = 14.dp

/** Of a note right below the title of a panel, in what keeps [RowSide] free: it starts where the title does. */
internal val NotePad = 8.dp
internal val RowIcon = 20.dp
/** Around a page of rows, and around a form, whose fields have a ground of their own. */
internal val RowsPadding = androidx.compose.foundation.layout.PaddingValues(start = RowSide, end = RowSide, bottom = 24.dp)
internal val FormPadding = androidx.compose.foundation.layout.PaddingValues(start = 12.dp, end = 12.dp, top = 4.dp, bottom = 24.dp)
private val RowIconTextGap = 14.dp
internal val RowOneLine = 56.dp
internal val RowTwoLines = 64.dp

@Composable
internal fun SectionHeader(
    text: String,
    modifier: Modifier = Modifier,
    startPadding: Dp = RowPad,
    topPadding: Dp = 20.dp,
) {
    Text(
        text,
        style = MaterialTheme.typography.titleSmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = modifier.padding(start = startPadding, top = topPadding, bottom = 4.dp).semantics { heading() },
    )
}

/** The shape of a row within its group, or null for a row on the page itself, which has no ground. */
internal val LocalSegment = androidx.compose.runtime.compositionLocalOf<androidx.compose.ui.graphics.Shape?> { null }
internal val SegmentGap = 2.dp

internal fun segmentShape(first: Boolean, last: Boolean): RoundedCornerShape {
    val top = if (first) MokeShapes.card.topStart else MokeShapes.xs.topStart
    val bottom = if (last) MokeShapes.card.topStart else MokeShapes.xs.topStart
    return RoundedCornerShape(top, top, bottom, bottom)
}

/** 设置分组：相邻的 [NavRow] / [SwitchRow]。 */
@Composable
fun SettingsGroup(modifier: Modifier = Modifier, content: @Composable ColumnScope.() -> Unit) {
    Column(modifier.fillMaxWidth().clip(MokeShapes.card), Arrangement.spacedBy(SegmentGap)) {
        val column = this
        CompositionLocalProvider(LocalSegment provides MokeShapes.xs) { column.content() }
    }
}

/** One row slot within a segmented group in a lazy list. */
@Composable
internal fun SegmentSlot(first: Boolean, last: Boolean, content: @Composable () -> Unit) {
    Box(Modifier.padding(top = if (first) 0.dp else SegmentGap)) {
        CompositionLocalProvider(LocalSegment provides segmentShape(first, last), content)
    }
}

/** One of the [count] rows of a group in a lazy list. */
@Composable
internal fun Segment(index: Int, count: Int, content: @Composable () -> Unit) =
    SegmentSlot(first = index == 0, last = index == count - 1, content = content)

internal fun <T : Any> androidx.compose.foundation.lazy.LazyListScope.segments(items: List<T>, key: (T) -> Any, row: @Composable (T) -> Unit) =
    items(items.size, key = { key(items[it]) }) { index -> Segment(index, items.size) { row(items[index]) } }

/** The ground of a row and its place in the group. */
@Composable
internal fun Modifier.segment(current: Boolean = false): Modifier {
    val shape = LocalSegment.current
    val ground = shape != null && !current && !LocalRaised.current
    return clip(shape ?: MokeShapes.card).then(if (ground) Modifier.background(MaterialTheme.extra.row) else Modifier).current(current)
}

/** The ground of a row that is shown in the middle, or was picked: filled, with a short bar at its start. */
@Composable
internal fun Modifier.current(on: Boolean): Modifier {
    if (!on) return this
    val bar = MaterialTheme.colorScheme.onSurface
    return background(MaterialTheme.pickedGround).drawBehind {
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
            .segment(current)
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
            Text(subtitle, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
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
    /** 行尾点一枚 6dp 墨色圆点（用于"远端有更新"、"网络待登录"等无打扰提示）。 */
    showDot: Boolean = false,
    /** Its page is shown beside the menu. */
    current: Boolean = false,
    enabled: Boolean = true,
) {
    SettingsRowShell(onClick = onClick.takeIf { enabled }, modifier = modifier, current = current, lines = if (subtitle.isEmpty()) 1 else 2) {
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

internal fun keyboardModeDesc(m: KeyboardMode): Int = when (m) {
    KeyboardMode.SECURE -> R.string.kbmode_secure_desc
    KeyboardMode.STANDARD -> R.string.kbmode_standard_desc
    KeyboardMode.IME -> R.string.kbmode_ime_desc
}

fun scrollModeLabel(m: ScrollMode): Int = when (m) {
    ScrollMode.SMART -> R.string.scroll_mode_smart
    ScrollMode.WHEEL -> R.string.scroll_mode_wheel
    ScrollMode.ARROWS -> R.string.scroll_mode_arrows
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
                    style = MaterialTheme.typography.bodyMedium,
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

fun remoteCloseActionLabel(action: RemoteCloseAction): Int = when (action) {
    RemoteCloseAction.ASK -> R.string.remote_close_ask
    RemoteCloseAction.DISCONNECT -> R.string.session_disconnect
    RemoteCloseAction.END -> R.string.remote_close_end
}

/** 统一弹出菜单：浮层底色、12dp 圆角、1dp 细边。[MenuLine] 把它切成一组一块。 */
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
        modifier = modifier.menuGround(),
        offset = offset,
        shape = MenuDefaults.shape,
        containerColor = Color.Transparent,
        shadowElevation = 0.dp,
        content = content,
    )
}

/** The ground of a menu, drawn by its content and not by the menu itself, so that a [MenuLine] can be cut out of it. */
@Composable
internal fun Modifier.menuGround(): Modifier = graphicsLayer { compositingStrategy = CompositingStrategy.Offscreen }
    .background(MenuDefaults.containerColor, MenuDefaults.shape).border(mokeMenuBorder(), MenuDefaults.shape)

/** One of several to choose from. The chosen one is filled and ticked at its start, where the others keep the space. One that stands alone has [idle] there. */
@Composable
internal fun MenuChoice(chosen: Boolean, onClick: () -> Unit, idle: ImageVector? = null, text: @Composable () -> Unit) {
    MenuItem(
        text = text,
        leadingIcon = { (if (chosen) MokeIcons.Check else idle)?.let { Icon(it, contentDescription = null, Modifier.size(20.dp)) } ?: Box(Modifier.size(20.dp)) },
        onClick = onClick,
        inset = 4.dp,
        modifier = Modifier.padding(horizontal = 4.dp).clip(MokeShapes.control)
            .background(if (chosen) MaterialTheme.colorScheme.onSurface.copy(alpha = .1f) else Color.Transparent).semantics { selected = chosen },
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
                    .background(if (chosen) MaterialTheme.pickedGround else MaterialTheme.fieldGround)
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
        Text(text, style = MaterialTheme.typography.bodyMedium, color = color)
    }
}

/** What there is to say about the rows above it, or with [onClick] where more is said. */
@Composable
internal fun RowsNote(text: String, modifier: Modifier = Modifier, onClick: (() -> Unit)? = null) {
    Text(
        text,
        modifier.then(if (onClick != null) Modifier.clip(MokeShapes.control).clickable(onClick = onClick) else Modifier).padding(horizontal = RowPad, vertical = 6.dp),
        style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
        textDecoration = if (onClick != null) androidx.compose.ui.text.style.TextDecoration.Underline else null,
    )
}

/** 墨色提示圆点（有新的、待处理的设置项）：直接采用 M3 官方 6dp 无字 Badge（确保在 BadgedBox 内命中右上角 6dp 标准圆点锚位，不触发大胶囊内缩）。 */
@Composable
fun Dot(modifier: Modifier = Modifier) {
    Badge(
        modifier = modifier,
        containerColor = MaterialTheme.colorScheme.onSurface,
    )
}

/** A session wants the user, which is all that cinnabar stands for in a list or a bar. */
@Composable
internal fun AttentionMark(@androidx.annotation.StringRes says: Int, modifier: Modifier = Modifier, size: Dp = 8.dp) {
    val description = stringResource(says)
    Box(modifier.size(size).background(MaterialTheme.extra.seal, MokeShapes.seal).semantics { contentDescription = description })
}

/** What is going on in a session, at the end of its row. Each mark has a shape of its own. */
@Composable
internal fun RowMark(mark: SessionMark, modifier: Modifier = Modifier) {
    val colors = MaterialTheme.colorScheme
    Box(modifier.size(20.dp), contentAlignment = Alignment.Center) {
        when (mark) {
            SessionMark.WANTED -> AttentionMark(R.string.session_needs_you)
            SessionMark.WORKING -> {
                val working = stringResource(R.string.session_working)
                CircularProgressIndicator(Modifier.size(14.dp).clearAndSetSemantics { contentDescription = working }, colors.onSurface, 2.dp, colors.secondaryContainer)
            }
            // The second line says these.
            SessionMark.DONE -> Box(Modifier.size(8.dp).background(colors.onSurface, CircleShape))
            SessionMark.FAILED -> Box(Modifier.size(8.dp).background(colors.error, CircleShape))
        }
    }
}

/** 浮层细线：只给浮在终端上的面板（附加键全键盘）用，页面里的卡片和列表靠底色分层、不描边。 */
@Composable
fun cardBorder(): BorderStroke = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)

/**
 * 计数角标（会话数、转发数、tmux 会话数）：与印同形的小方块，但用中性的浮起控件底——
 * 计数只是「这里有几个」，不是要你注意的事；其中有要你处理的（[wanted]）才用朱砂底。
 */
@Composable
fun CountBadge(text: String, modifier: Modifier = Modifier, wanted: Boolean = false) {
    Box(
        modifier = modifier
            // Clear of the drawing under it.
            .offset(x = 4.dp, y = (-1).dp)
            .heightIn(min = 14.dp)
            .widthIn(min = 14.dp)
            .background(if (wanted) MaterialTheme.extra.sealFill else MaterialTheme.colorScheme.secondaryContainer, MokeShapes.seal)
            .padding(horizontal = 3.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text,
            color = if (wanted) MaterialTheme.extra.onSealFill else MaterialTheme.colorScheme.onSecondaryContainer,
            style = MaterialTheme.typography.labelSmall.copy(lineHeight = 14.sp),
            fontWeight = FontWeight.SemiBold,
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
internal fun TopBarTitle(text: String, modifier: Modifier = Modifier) {
    Text(
        text,
        style = MaterialTheme.typography.titleLarge,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
        modifier = modifier.semantics { heading() },
    )
}

/** The one thing to do on a page, or with [tonal] something beside it: as wide as its text. */
@Composable
fun MokeButton(onClick: () -> Unit, modifier: Modifier = Modifier, enabled: Boolean = true, tonal: Boolean = false, content: @Composable RowScope.() -> Unit) {
    val colors = if (tonal) androidx.compose.material3.ButtonDefaults.buttonColors(
        containerColor = MaterialTheme.pickedGround, contentColor = MaterialTheme.colorScheme.onSurface,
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
    subtitle: CharSequence?,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    /** The end of the second line, which stays whole when the rest is cut. */
    kept: String? = null,
    onLongClick: (() -> Unit)? = null,
    dragHandle: Modifier? = null,
    dragging: Boolean = false,
    maxLines: Int = 1,
    /** What is shown in the middle, or in front. */
    current: Boolean = false,
    /** Something the user gave a name, among others of its kind. */
    strong: Boolean = false,
    /** Over, but still there to open. */
    faded: Boolean = false,
    enabled: Boolean = true,
    onClickLabel: String? = null,
    /** Where the title is cut. */
    cut: TextOverflow = TextOverflow.Ellipsis,
    trailing: @Composable RowScope.() -> Unit = {},
) {
    val longClick: (() -> Unit)? = if (dragHandle != null) ({}) else onLongClick
    Row(
        modifier = modifier
            .fillMaxWidth()
            .then(if (dragging) Modifier.shadow(6.dp, MokeShapes.card) else Modifier)
            .then(if (dragging) Modifier.clip(MokeShapes.card).background(MaterialTheme.colorScheme.surfaceContainerHigh) else Modifier.segment(current))
            .then(
                if (longClick != null) Modifier.combinedClickable(enabled, onClickLabel, onClick = onClick, onLongClick = longClick)
                else Modifier.clickable(enabled, onClickLabel, onClick = onClick)
            )
            // 拖动检测要排在点击之后（更靠内，先拿到事件）：点击的长按判定一触发就吞掉后续事件，排在前面拖动就收不到。
            .then(dragHandle ?: Modifier)
            .heightIn(min = if (subtitle == null && kept == null) RowOneLine else RowTwoLines)
            .alpha(if (enabled) 1f else 0.38f)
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
                fontWeight = if (strong) FontWeight.Medium else FontWeight.Normal,
                color = if (faded) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.onSurface,
                maxLines = maxLines,
                overflow = cut,
            )
            if (subtitle != null || kept != null) Row {
                if (subtitle != null) Text(
                    subtitle as? androidx.compose.ui.text.AnnotatedString ?: androidx.compose.ui.text.AnnotatedString(subtitle.toString()),
                    Modifier.weight(1f, fill = false).alignByBaseline(),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = maxLines,
                    overflow = TextOverflow.Ellipsis,
                )
                if (kept != null) Text(
                    if (subtitle == null) kept else " · $kept",
                    Modifier.alignByBaseline(),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    softWrap = false,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        trailing()
    }
}

/** Filled while there is a connection, hollow without one, so that it does not say so by its colour alone. [broken]: not as meant. */
@Composable
fun StateDot(on: Boolean, broken: Boolean = false) {
    val color = if (on) MaterialTheme.extra.ok else if (broken) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant
    Box(Modifier.size(if (on) 8.dp else 9.dp).then(
        if (on) Modifier.background(color, androidx.compose.foundation.shape.CircleShape)
        else Modifier.border(1.5.dp, color, androidx.compose.foundation.shape.CircleShape)))
}

/** 左沿 1px 细线（右侧栏与内容分界）。 */
@Composable
fun Modifier.startHairline(): Modifier {
    val color = MaterialTheme.colorScheme.outlineVariant
    return drawWithContent {
        drawContent()
        val x = if (layoutDirection == LayoutDirection.Ltr) 0.5.dp.toPx() else size.width - 0.5.dp.toPx()
        drawLine(color, Offset(x, 0f), Offset(x, size.height), strokeWidth = 1.dp.toPx())
    }
}

/** 右沿 1px 细线（侧边导航栏与内容分界）。 */
@Composable
fun Modifier.endHairline(): Modifier {
    val color = MaterialTheme.colorScheme.outlineVariant
    return drawWithContent {
        drawContent()
        val x = if (layoutDirection == LayoutDirection.Ltr) size.width - 0.5.dp.toPx() else 0.5.dp.toPx()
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
    subtitle: String = "",
    subtitleError: Boolean = false,
    enabled: Boolean = true,
    /** Before each option that is not chosen. */
    optionIcon: ImageVector? = null,
    /** What else can be done, below the options. */
    footer: (@Composable (dismiss: () -> Unit) -> Unit)? = null,
) {
    var open by remember { mutableStateOf(false) }
    val selected = options.firstOrNull { it.id == selectedId }
    val valueMaxWidth = if (rememberWindowAdaptiveSpec().constrainReadableWidth) 280.dp else 168.dp
    // Under large text the current value moves under the title, and any note follows below it.
    val valueBelow = largeText()
    val lines = 1 + (if (valueBelow) 1 else 0) + (if (subtitle.isNotEmpty()) 1 else 0)
    SettingsRowShell(onClick = { open = true }.takeIf { enabled }, lines = lines) {
        RowGlyph(icon)
        Column(modifier = Modifier.weight(1f).padding(start = RowIconTextGap, end = 8.dp)) {
            Text(title, style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurface)
            if (valueBelow) {
                Text(selected?.title ?: missingTitle, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            if (subtitle.isNotEmpty()) {
                Text(
                    subtitle,
                    style = MaterialTheme.typography.bodyMedium,
                    color = if (subtitleError) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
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
                    MenuChoice(opt.id == selectedId, onClick = { onSelect(opt.id); open = false }, optionIcon) { OptionRow(opt, selected = opt.id == selectedId) }
                }
                footer?.invoke { open = false }
            }
        }
    }
}

/** What the name before a slider may take, so that enough is left of the slider. */
private val SliderNameMax = 120.dp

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
    /** The titles of all the rows below each other, so that their sliders start at one line. */
    titles: List<String> = listOf(title),
) {
    // The slider says both the name and the value.
    val name: @Composable (Modifier) -> Unit = {
        Text(title, style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurface,
            modifier = it.semantics { hideFromAccessibility() })
    }
    val number: @Composable () -> Unit = {
        Text(
            valueText,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = androidx.compose.ui.text.style.TextAlign.End,
            modifier = Modifier.widthIn(min = 36.dp).semantics { hideFromAccessibility() },
        )
    }
    val controls: @Composable RowScope.(Modifier) -> Unit = { button ->
        androidx.compose.material3.IconButton(onClick = onMinus, modifier = button) {
            Icon(MokeIcons.Remove, contentDescription = stringResource(R.string.action_of, title, stringResource(R.string.decrease)), modifier = Modifier.size(18.dp))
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
                    inactiveTrackColor = MaterialTheme.colorScheme.secondaryContainer,
                    activeTickColor = androidx.compose.ui.graphics.Color.Transparent,
                    inactiveTickColor = androidx.compose.ui.graphics.Color.Transparent,
                ),
                modifier = Modifier.weight(1f).height(32.dp).semantics { contentDescription = title; stateDescription = valueText },
            )
        }
        androidx.compose.material3.IconButton(onClick = onPlus, modifier = button) {
            Icon(MokeIcons.Add, contentDescription = stringResource(R.string.action_of, title, stringResource(R.string.increase)), modifier = Modifier.size(18.dp))
        }
    }
    val measurer = androidx.compose.ui.text.rememberTextMeasurer()
    val style = MaterialTheme.typography.bodyLarge
    val density = LocalDensity.current
    fun widest(texts: List<String>) = with(density) { texts.maxOf { measurer.measure(it, style).size.width }.toDp() + 1.dp }
    val width = remember(titles, style, density, measurer) { widest(titles) }
    val word = remember(titles, style, density, measurer) { widest(titles.flatMap { it.split(' ') }) }
    SettingsRowShell(onClick = null) {
        RowGlyph(icon)
        if (largeText() || word > SliderNameMax) {
            // 大字号下名称和数值会把滑块挤没，长单词则会从中间断开：滑块另起一行。
            Column(Modifier.weight(1f).padding(start = RowIconTextGap)) {
                Row(verticalAlignment = Alignment.CenterVertically) { name(Modifier.weight(1f)); number() }
                Row(verticalAlignment = Alignment.CenterVertically) { controls(Modifier) }
            }
        } else {
            name(Modifier.padding(start = RowIconTextGap, end = 4.dp).width(width.coerceIn(52.dp, SliderNameMax)))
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
