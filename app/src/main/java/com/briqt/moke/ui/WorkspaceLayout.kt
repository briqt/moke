package com.briqt.moke.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.LinearOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.draggable
import androidx.compose.foundation.gestures.rememberDraggableState
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBars
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationRail
import androidx.compose.material3.NavigationRailItem
import androidx.compose.material3.NavigationRailItemDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import com.briqt.moke.R
import com.briqt.moke.ui.theme.MokeDimens
import com.briqt.moke.ui.theme.MokeIcons
import com.briqt.moke.ui.theme.extra

private val SideMin = 260.dp
private const val FilesWidth = 320

/**
 * Puts the pages of an [PaneLayout] next to each other. [middle] is always composed from the same place, so opening and
 * closing the sides, or turning the device, never builds a terminal anew.
 */
@Composable
internal fun WorkspaceLayout(
    arrangement: PaneLayout,
    rail: @Composable () -> Unit,
    list: @Composable () -> Unit,
    middle: @Composable () -> Unit,
    side: @Composable () -> Unit,
    filesList: @Composable () -> Unit,
    /** Without this, a side that is laid over is not drawn here: a phone shows it as a sheet. */
    sideOver: Boolean,
    onDismissOver: () -> Unit,
) {
    val start = WindowInsets.safeDrawing.only(WindowInsetsSides.Start)
    val end = WindowInsets.safeDrawing.only(WindowInsetsSides.End)
    val byRail = arrangement.nav == Nav.RAIL
    val byList = arrangement.list == Place.BESIDE || arrangement.filesList
    var width by remember { mutableFloatStateOf(WorkspaceRoom.SIDE.toFloat()) }
    Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)) {
        Row(Modifier.fillMaxSize()) {
            if (byRail) rail()
            if (byList) Box(Modifier.width((if (arrangement.filesList) FilesWidth else WorkspaceRoom.LIST).dp).fillMaxHeight().consumeWindowInsets(start).consumeWindowInsets(end).endHairline()) {
                if (arrangement.filesList) filesList() else list()
            }
            if (arrangement.list == Place.WHOLE) Box(Modifier.weight(1f).then(if (byRail) Modifier.consumeWindowInsets(start) else Modifier)) { list() }
            if (arrangement.middle) Box(
                Modifier.weight(1f).fillMaxHeight()
                    .then(if (byRail || byList) Modifier.consumeWindowInsets(start) else Modifier)
                    .then(if (arrangement.side == Place.BESIDE) Modifier.consumeWindowInsets(end) else Modifier),
            ) { middle() }
            if (arrangement.side == Place.BESIDE) Box(Modifier.width(width.dp).fillMaxHeight().consumeWindowInsets(start)) {
                Box(Modifier.fillMaxSize().startHairline()) { side() }
            }
            if (arrangement.side == Place.WHOLE) Box(Modifier.weight(1f).fillMaxHeight()) { side() }
        }
        // Over both of what it parts, or half of it could not be touched.
        if (arrangement.side == Place.BESIDE) Divider(width.dp, onDrag = { width = (width - it).coerceIn(SideMin.value, 2 * WorkspaceRoom.SIDE.toFloat()) }, onLetGo = {
            if (width <= SideMin.value) { width = WorkspaceRoom.SIDE.toFloat(); onDismissOver() }
        })
        val beside = if (byRail) Modifier.windowInsetsPadding(railInsets()).padding(start = WorkspaceRoom.RAIL.dp) else Modifier
        Over(arrangement.list == Place.OVER, onDismissOver, beside, WorkspaceRoom.LIST.dp, atEnd = false) { list() }
        Over(sideOver && arrangement.side == Place.OVER, onDismissOver, Modifier, if (byRail) WorkspaceRoom.SIDE.dp else 340.dp, atEnd = true) { side() }
    }
}

/** Dragged to widen the side, or all the way to close it. */
@Composable
private fun BoxScope.Divider(fromEnd: Dp, onDrag: (Float) -> Unit, onLetGo: () -> Unit) {
    val density = LocalDensity.current
    val sign = if (LocalLayoutDirection.current == LayoutDirection.Rtl) -1 else 1
    Box(
        Modifier.align(Alignment.CenterEnd).offset(x = 24.dp - fromEnd).size(48.dp, 72.dp)
            .draggable(rememberDraggableState { onDrag(sign * it / density.density) }, Orientation.Horizontal, onDragStopped = { onLetGo() }),
        contentAlignment = Alignment.Center,
    ) { Box(Modifier.size(4.dp, 40.dp).background(MaterialTheme.colorScheme.outline, RoundedCornerShape(2.dp))) }
}

@Composable
private fun BoxScope.Over(visible: Boolean, onDismiss: () -> Unit, beside: Modifier, width: Dp, atEnd: Boolean, content: @Composable () -> Unit) {
    val insets = WindowInsets.safeDrawing.only(if (atEnd) WindowInsetsSides.Start else WindowInsetsSides.Start + WindowInsetsSides.End)
    val dismiss = stringResource(R.string.action_close)
    // Taken before what the page below does with it.
    if (visible) androidx.activity.compose.BackHandler(onBack = onDismiss)
    AnimatedVisibility(visible, beside, enter = fadeIn(tween(160)), exit = fadeOut(tween(120))) {
        Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.scrim)
            .semantics { contentDescription = dismiss }
            .clickable(remember { MutableInteractionSource() }, indication = null, onClick = onDismiss))
    }
    val sign = if (atEnd == (LocalLayoutDirection.current == LayoutDirection.Ltr)) 1 else -1
    AnimatedVisibility(
        visible,
        Modifier.align(if (atEnd) Alignment.CenterEnd else Alignment.CenterStart).then(beside),
        enter = slideInHorizontally(tween(200, easing = LinearOutSlowInEasing)) { sign * it / 3 } + fadeIn(tween(120)),
        exit = slideOutHorizontally(tween(140)) { sign * it / 3 } + fadeOut(tween(120)),
    ) {
        Box(
            Modifier.width(width).fillMaxHeight().background(MaterialTheme.colorScheme.background)
                .then(if (atEnd) Modifier.startHairline() else Modifier.endHairline())
                .consumeWindowInsets(insets),
        ) { content() }
    }
}

/** One drawing for each, chosen or not: some have no filled form, and that of others is another shape. */
internal data class NavEntry(
    val tab: HomeTab,
    val icon: androidx.compose.ui.graphics.vector.ImageVector,
    val label: String,
    val count: Int? = null,
    /** What the dot on the icon, or the colour of the count, stands for; neither without it. */
    val news: String? = null,
)

/** Hosts and sessions at the top, the settings at the bottom, and above them the button that keeps the list open. */
@Composable
internal fun WorkspaceRail(
    entries: List<NavEntry>, selected: HomeTab, onSelect: (HomeTab) -> Unit, listOpen: Boolean?, onToggleList: () -> Unit,
    /** Whether there is a place for the button, also while there is nothing to open. */
    corner: Boolean,
) {
    Column(
        Modifier.background(MaterialTheme.extra.ground).endHairline().fillMaxHeight()
            .windowInsetsPadding(railInsets()).width(WorkspaceRoom.RAIL.dp)
            .windowInsetsPadding(WindowInsets.systemBars.only(WindowInsetsSides.Vertical)),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        if (corner) {
            Box(Modifier.height(MokeDimens.topBarHeight), contentAlignment = Alignment.Center) {
                if (listOpen != null) CornerButton(listOpen, atEnd = false, onToggleList)
            }
            Spacer(Modifier.height(8.dp))
        }
        NavigationRail(
            modifier = Modifier.weight(1f),
            containerColor = MaterialTheme.extra.ground,
            windowInsets = WindowInsets(0),
        ) {
            Column(Modifier.weight(1f).padding(bottom = 4.dp), verticalArrangement = Arrangement.spacedBy(6.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                entries.forEach { entry ->
                    if (entry.tab == HomeTab.Settings) Spacer(Modifier.weight(1f))
                    NavigationRailItem(
                        selected = selected == entry.tab,
                        onClick = { onSelect(entry.tab) },
                        icon = { NavIcon(entry) },
                        modifier = Modifier.describeNews(entry),
                        label = { Text(entry.label, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.labelMedium) },
                        colors = NavigationRailItemDefaults.colors(
                            selectedIconColor = MaterialTheme.colorScheme.onSurface,
                            selectedTextColor = MaterialTheme.colorScheme.onSurface,
                            indicatorColor = MaterialTheme.colorScheme.secondaryContainer,
                            unselectedIconColor = MaterialTheme.colorScheme.onSurfaceVariant,
                            unselectedTextColor = MaterialTheme.colorScheme.onSurfaceVariant,
                        ),
                    )
                }
            }
        }
    }
}

/** What the rail keeps clear of, over its own ground. */
@Composable
private fun railInsets() = WindowInsets.displayCutout.union(WindowInsets.systemBars).only(WindowInsetsSides.Start)

internal fun Modifier.describeNews(entry: NavEntry): Modifier =
    if (entry.news == null) this else semantics { stateDescription = entry.news }

internal fun panelIcon(open: Boolean, atEnd: Boolean) = when {
    atEnd -> if (open) MokeIcons.PanelRightFill else MokeIcons.PanelRight
    else -> if (open) MokeIcons.PanelLeftFill else MokeIcons.PanelLeft
}

/** The same shape on both sides: a line when shut, filled on its side when open. */
@Composable
internal fun CornerButton(open: Boolean, atEnd: Boolean, onClick: () -> Unit) {
    val label = stringResource(when {
        atEnd -> R.string.panel_close
        open -> R.string.list_close
        else -> R.string.list_open
    })
    CompositionLocalProvider(LocalContentColor provides if (open) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant) {
        IconButton(onClick = onClick) { Icon(panelIcon(open, atEnd), contentDescription = label) }
    }
}
