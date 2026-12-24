package com.briqt.moke.ui

import android.content.Context
import android.os.Build
import android.view.WindowManager
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.background
import androidx.compose.foundation.indication
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.FlowRowScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.BasicAlertDialog
import androidx.compose.material3.BottomSheetDefaults
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.ProvideTextStyle
import androidx.compose.material3.SheetState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.DialogWindowProvider
import com.briqt.moke.ui.theme.LocalRaised
import com.briqt.moke.ui.theme.MokeDimens
import com.briqt.moke.ui.theme.MokeShapes
import com.briqt.moke.ui.theme.extra
import com.briqt.moke.ui.theme.pickedGround

/** The side of a wide window: its tabs, then the page of the chosen one. */
@Composable
internal fun PanelFrame(content: @Composable ColumnScope.() -> Unit) {
    Surface(color = MaterialTheme.extra.ground, modifier = Modifier.fillMaxSize()) {
        Column(Modifier.windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Top + WindowInsetsSides.End)), content = content)
    }
}

@Composable
internal fun <T> PanelTabs(labels: List<Triple<T, String, Int>>, selected: T, onSelect: (T) -> Unit, modifier: Modifier = Modifier) {
    // Drawn lower than it can be hit.
    val field = MaterialTheme.colorScheme.surfaceContainerHighest
    Row(modifier.height(48.dp).drawBehind {
        drawRoundRect(field, Offset(0f, 4.dp.toPx()), Size(size.width, 40.dp.toPx()), CornerRadius(10.dp.toPx()))
    }.padding(horizontal = 3.dp).selectableGroup()) {
        labels.forEach { (tab, label, count) ->
            val on = tab == selected
            val touched = remember { MutableInteractionSource() }
            Row(
                Modifier.weight(1f).fillMaxHeight()
                    .selectable(on, touched, indication = null, role = Role.Tab) { onSelect(tab) }.padding(vertical = 7.dp)
                    .clip(RoundedCornerShape(8.dp)).indication(touched, LocalIndication.current)
                    .then(if (on) Modifier.background(MaterialTheme.colorScheme.secondaryContainer) else Modifier)
                    .padding(horizontal = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = androidx.compose.foundation.layout.Arrangement.Center,
            ) {
                Text(
                    label, style = MaterialTheme.typography.labelLarge, fontWeight = if (on) FontWeight.SemiBold else FontWeight.Medium,
                    color = if (on) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false),
                )
                if (count > 0) Text(
                    count.toString(), style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.Normal,
                    color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(start = 5.dp),
                )
            }
        }
    }
}

/** What the panel is about, and what can be done with all of it. */
@Composable
internal fun PanelLine(label: AnnotatedString, modifier: Modifier = Modifier, actions: @Composable RowScope.() -> Unit = {}) {
    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).padding(start = 20.dp, end = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(
            label, modifier.weight(1f), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1, overflow = TextOverflow.Ellipsis,
        )
        CompositionLocalProvider(LocalContentColor provides MaterialTheme.colorScheme.onSurfaceVariant) { actions() }
    }
}

/** Floats over the terminal, which keeps its size underneath. */
@Composable
internal fun FloatingCard(modifier: Modifier = Modifier, content: @Composable () -> Unit) {
    Surface(
        modifier.widthIn(max = MokeDimens.terminalControlsMaxWidth).fillMaxWidth(), shape = MokeShapes.card,
        color = MaterialTheme.colorScheme.surfaceContainerHigh, contentColor = MaterialTheme.colorScheme.onSurface,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant), content = content,
    )
}

/** What a sheet is about, the machine or file in [detail] it is for, and what can be done with all of it. */
@Composable
internal fun SheetTitle(title: String, detail: String = "", spoken: String = detail, actions: @Composable RowScope.() -> Unit = {}) {
    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).padding(start = 20.dp, end = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.titleMedium, modifier = Modifier.semantics { heading() })
            if (detail.isNotEmpty()) Text(
                detail, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1, overflow = TextOverflow.MiddleEllipsis, modifier = Modifier.clearAndSetSemantics { contentDescription = spoken },
            )
        }
        actions()
    }
}

/** Keeps clear of the lowest 32, where a swipe leads home. */
@Composable
internal fun PanelFoot(content: @Composable ColumnScope.() -> Unit) {
    Column(Modifier.fillMaxWidth().windowInsetsPadding(WindowInsets.navigationBars.only(WindowInsetsSides.Bottom)).padding(horizontal = RowSide, vertical = 8.dp), content = content)
}

/** The one thing a panel lets one add, across its foot. */
@Composable
internal fun PanelAction(icon: ImageVector, text: String, enabled: Boolean = true, onClick: () -> Unit) {
    Surface(
        onClick = onClick, enabled = enabled, shape = MokeShapes.card, color = MaterialTheme.pickedGround,
        contentColor = MaterialTheme.colorScheme.onSurface, modifier = Modifier.fillMaxWidth().alpha(if (enabled) 1f else 0.5f),
    ) {
        Row(Modifier.heightIn(min = 48.dp).padding(horizontal = RowPad), verticalAlignment = Alignment.CenterVertically) {
            RowGlyph(icon)
            Text(text, Modifier.padding(start = 14.dp), style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
}

/** Comes up from the foot over a page that is blurred behind it. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun MokeSheet(
    onDismissRequest: () -> Unit,
    sheetState: SheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
    contentWindowInsets: @Composable () -> WindowInsets = { BottomSheetDefaults.modalWindowInsets },
    content: @Composable ColumnScope.() -> Unit,
) {
    ModalBottomSheet(
        onDismissRequest = onDismissRequest,
        sheetState = sheetState,
        contentWindowInsets = contentWindowInsets,
        shape = RoundedCornerShape(topStart = 20.dp, topEnd = 20.dp),
        containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
        scrimColor = MaterialTheme.colorScheme.scrim,
        dragHandle = {
            Box(Modifier.padding(vertical = 8.dp).size(32.dp, 4.dp).background(MaterialTheme.colorScheme.outline, RoundedCornerShape(2.dp)))
        },
    ) {
        BlurBehind(dim = false)
        val column = this
        CompositionLocalProvider(LocalRaised provides true) { column.content() }
    }
}

/** A question over a page that is blurred behind it: small, with its buttons in one line where they fit. */
@Composable
internal fun MokeDialog(
    onDismissRequest: () -> Unit,
    confirmButton: @Composable () -> Unit,
    modifier: Modifier = Modifier,
    dismissButton: @Composable (() -> Unit)? = null,
    title: @Composable (() -> Unit)? = null,
    text: @Composable (() -> Unit)? = null,
    properties: DialogProperties = DialogProperties(),
) {
    DialogSurface(onDismissRequest, modifier, properties) {
        if (title != null) ProvideTextStyle(MaterialTheme.typography.titleMedium, title)
        if (text != null) Box(Modifier.weight(1f, fill = false)) {
            CompositionLocalProvider(LocalContentColor provides MaterialTheme.colorScheme.onSurfaceVariant) {
                ProvideTextStyle(MaterialTheme.typography.bodyMedium, text)
            }
        }
        DialogButtons { dismissButton?.invoke(); confirmButton() }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun DialogSurface(
    onDismissRequest: () -> Unit,
    modifier: Modifier = Modifier,
    properties: DialogProperties = DialogProperties(),
    content: @Composable ColumnScope.() -> Unit,
) {
    BasicAlertDialog(onDismissRequest, modifier.widthIn(min = 280.dp, max = 340.dp), properties) {
        BlurBehind()
        // A long list is seen to go on, and the page to be still there. In a low window nothing is given away.
        val tall = LocalConfiguration.current.screenHeightDp.takeIf { it >= 600 }
        Surface(Modifier.heightIn(max = tall?.let { (it * .8f).dp } ?: Dp.Unspecified), shape = MaterialTheme.shapes.extraLarge, color = MaterialTheme.colorScheme.surfaceContainerHigh, contentColor = MaterialTheme.colorScheme.onSurface) {
            CompositionLocalProvider(LocalRaised provides true) {
                Column(Modifier.padding(start = 20.dp, end = 20.dp, top = 18.dp, bottom = 10.dp), verticalArrangement = Arrangement.spacedBy(10.dp), content = content)
            }
        }
    }
}

/** They reach out a little, so that the last word ends where the text above does. */
@Composable
internal fun DialogButtons(content: @Composable FlowRowScope.() -> Unit) {
    FlowRow(
        Modifier.fillMaxWidth().layout { measurable, constraints ->
            val out = 12.dp.roundToPx()
            val placed = measurable.measure(constraints.copy(minWidth = 0, maxWidth = constraints.maxWidth + out))
            layout(constraints.maxWidth, placed.height) { placed.placeRelative(constraints.maxWidth + out - placed.width, 0) }
        },
        horizontalArrangement = Arrangement.spacedBy(4.dp, Alignment.End), content = content,
    )
}

/**
 * Blurs what is behind the window this is shown in, from Android 12 and only while the system allows it: it does not when
 * saving power. Without it the page is just dimmed.
 */
@Composable
internal fun BlurBehind(dim: Boolean = true) {
    val view = LocalView.current
    val radius = with(LocalDensity.current) { 14.dp.roundToPx() }
    val scrim = MaterialTheme.colorScheme.scrim.alpha
    DisposableEffect(view) {
        val window = generateSequence(view.parent) { it.parent }.filterIsInstance<DialogWindowProvider>().firstOrNull()?.window
            ?: (view as? DialogWindowProvider)?.window
        if (window != null) {
            if (dim) window.setDimAmount(scrim)
            val manager = view.context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && manager.isCrossWindowBlurEnabled) {
                window.addFlags(WindowManager.LayoutParams.FLAG_BLUR_BEHIND)
                window.attributes = window.attributes.apply { blurBehindRadius = radius }
            }
        }
        onDispose { }
    }
}

/** What can be done, in the size of a row: a menu is a list as well. */
@Composable
internal fun MenuItem(
    text: @Composable () -> Unit,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    leadingIcon: @Composable (() -> Unit)? = null,
    enabled: Boolean = true,
    /** What [modifier] keeps free at the sides, so that all of a menu starts at one line. */
    inset: Dp = 0.dp,
) = DropdownMenuItem({ ProvideTextStyle(MaterialTheme.typography.bodyLarge, text) }, onClick, modifier,
    leadingIcon = leadingIcon?.let { { Box(Modifier.size(RowIcon), propagateMinConstraints = true) { it() } } }, enabled = enabled,
    contentPadding = PaddingValues(horizontal = 12.dp - inset))

/** Between the groups of a menu. The line of a page would not be seen on the ground of a menu. */
@Composable
internal fun MenuLine() = HorizontalDivider(Modifier.padding(vertical = 4.dp), color = MaterialTheme.colorScheme.onSurface.copy(alpha = .12f))
