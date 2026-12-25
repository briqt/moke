package com.briqt.moke.ui

import androidx.compose.foundation.gestures.detectDragGesturesAfterLongPress
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.itemsIndexed
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.toOffset
import androidx.compose.ui.unit.toSize
import androidx.compose.ui.zIndex
import com.briqt.moke.ui.theme.LocalRaised
import com.briqt.moke.ui.theme.MokeShapes

/** A group with a stable key, ordered items, and whether its own header row is drawn. */
data class ReorderGroup<T>(
    val key: String,
    val items: List<T>,
    val label: String = key,
    val showHeader: Boolean = true,
)

/** The least width of a row, at the usual size of type: what is wider than two of them has two columns. */
private const val COLUMN = 340
private val GroupGap = 8.dp
private val TwoColumnGroupBreak = 12.dp

/**
 * Collapsible, long-press reorderable grouped list that adapts to multiple columns when wide enough.
 *
 *  - Long-press and drag a group [header] to reorder groups ([onReorderGroups]).
 *  - Long-press and drag a headerless single-item group to reorder it among groups, or release in place for [onItemHold].
 *  - Long-press and drag an item inside a headered or ungrouped list to reorder within its group ([onReorderItems]),
 *    or release in place for [onItemHold].
 *  - Optional [attached] content stays bound to its item and is not draggable; optional [footer] content spans full
 *    width at the end of its group, forces the group header to show, and does not participate in reordering.
 */
@Composable
fun <T> ReorderableGroups(
    groups: List<ReorderGroup<T>>,
    itemKey: (T) -> String,
    onReorderItems: (group: String, items: List<T>) -> Unit,
    onItemHold: (T) -> Unit,
    contentPadding: PaddingValues,
    modifier: Modifier = Modifier,
    collapsed: Set<String> = emptySet(),
    onReorderGroups: (List<String>) -> Unit = {},
    header: (@Composable (group: ReorderGroup<T>, dragging: Boolean, handle: Modifier) -> Unit)? = null,
    footer: ((ReorderGroup<T>) -> (@Composable () -> Unit)?)? = null,
    attached: ((T) -> (@Composable () -> Unit)?)? = null,
    /** The item that is in sight from the start. */
    startAt: String? = null,
    itemContent: @Composable (item: T, dragging: Boolean, handle: Modifier) -> Unit,
) {
    val grid = rememberLazyGridState(remember {
        if (startAt == null) 0 else groups.indexInGrid(startAt, itemKey, collapsed, headed = header != null) { footer?.invoke(it) != null }
    })
    var working by remember { mutableStateOf(groups) }
    var dragged by remember { mutableStateOf<String?>(null) }
    var offset by remember { mutableStateOf(Offset.Zero) }
    // The gesture outlives recompositions.
    val reorderGroups by rememberUpdatedState(onReorderGroups)
    val reorderItems by rememberUpdatedState(onReorderItems)
    val hold by rememberUpdatedState(onItemHold)
    val currentItemKey by rememberUpdatedState(itemKey)
    val currentFooter by rememberUpdatedState(footer)
    val raised = LocalRaised.current

    // Sync external updates while idle so an active drag is never interrupted.
    LaunchedEffect(groups, dragged) { if (dragged == null) working = groups }

    fun groupHasHeader(group: ReorderGroup<T>): Boolean =
        header != null && (group.showHeader || currentFooter?.invoke(group) != null)

    fun groupAnchor(group: ReorderGroup<T>): String? =
        group.dragAnchor(currentItemKey, groupHasHeader(group))

    /** [places] are the keys that [key] may swap with in [of]. */
    fun handle(
        key: String,
        of: String,
        groupDrag: Boolean,
        fullWidth: Boolean,
        places: () -> List<String>,
        move: (fromKey: String, toKey: String) -> Unit,
        drop: (moved: Boolean, startOrder: List<String>) -> Unit,
    ) = Modifier.pointerInput(key, of, groupDrag, fullWidth) {
        var travel = 0f
        var startOrder = emptyList<String>()
        fun end() { dragged = null; offset = Offset.Zero }
        detectDragGesturesAfterLongPress(
            onDragStart = {
                dragged = key
                offset = Offset.Zero
                travel = 0f
                startOrder = working.map { it.key }
            },
            onDragEnd = { drop(travel >= viewConfiguration.touchSlop, startOrder); end() },
            onDragCancel = { end() },
            onDrag = { change, amount ->
                change.consume()
                travel += amount.getDistance()
                val shown = grid.layoutInfo
                val moveX = shown.maxSpan > 1 && !fullWidth
                // Full-width rows and single-column rows only move vertically.
                offset += if (moveX) amount else Offset(0f, amount.y)
                val own = shown.visibleItemsInfo.firstOrNull { it.key == key } ?: return@detectDragGesturesAfterLongPress
                val middle = Rect(own.offset.toOffset() + offset, own.size.toSize()).center
                val order = places()
                val target = shown.visibleItemsInfo.firstOrNull { info ->
                    if (info.key == key || info.key !in order) return@firstOrNull false
                    val rect = Rect(info.offset.toOffset(), info.size.toSize())
                    if (fullWidth) middle.y >= rect.top && middle.y < rect.bottom else rect.contains(middle)
                } ?: return@detectDragGesturesAfterLongPress
                move(key, target.key as String)
                // Re-anchor under the finger after swapping slots.
                offset += if (moveX) (own.offset - target.offset).toOffset()
                    else Offset(0f, (own.offset.y - target.offset.y).toFloat())
            },
        )
    }

    val aside by remember { derivedStateOf { grid.layoutInfo.maxSpan > 1 } }
    val lifted = { key: String ->
        if (key == dragged) Modifier.zIndex(1f).graphicsLayer { translationX = offset.x; translationY = offset.y } else Modifier
    }
    LazyVerticalGrid(
        columns = GridCells.Adaptive((COLUMN * LocalDensity.current.fontScale).dp),
        state = grid,
        modifier = modifier,
        contentPadding = contentPadding,
    ) {
        working.forEachIndexed { groupIndex, group ->
            val groupFooter = footer?.invoke(group)
            val showsHeader = header != null && (group.showHeader || groupFooter != null)
            val isCollapsed = showsHeader && group.key in collapsed
            if (!aside && raised && groupIndex > 0 && !showsHeader) {
                item(key = breakKeyOf(group.key), span = { GridItemSpan(maxLineSpan) }) {
                    HorizontalDivider(
                        modifier = Modifier.padding(horizontal = RowPad, vertical = 6.dp),
                        color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.12f),
                    )
                }
            }
            if (showsHeader) {
                val key = headerKeyOf(group.key)
                item(key = key, span = { GridItemSpan(maxLineSpan) }) {
                    Box(lifted(key)) {
                        checkNotNull(header)(group, key == dragged, handle(
                            key = key,
                            of = group.key,
                            groupDrag = true,
                            fullWidth = true,
                            places = { working.mapNotNull(::groupAnchor) },
                            move = { fromKey, toKey ->
                                working = working.moveGroupByAnchor(fromKey, toKey, ::groupAnchor)
                            },
                            drop = { moved, startOrder ->
                                val next = working.map { it.key }
                                if (moved && next != startOrder) reorderGroups(next)
                            },
                        ))
                    }
                }
            }
            if (!isCollapsed) {
                itemsIndexed(group.items, key = { _, item -> itemKey(item) }) { index, item ->
                    val key = itemKey(item)
                    val dragsAsGroup = header != null && !showsHeader && group.items.size == 1
                    val itemAttached = attached?.invoke(item)
                    fun siblings() = working.first { it.key == group.key }.items
                    val dragHandle = if (dragsAsGroup) {
                        handle(
                            key = key,
                            of = group.key,
                            groupDrag = true,
                            fullWidth = false,
                            places = { working.mapNotNull(::groupAnchor) },
                            move = { fromKey, toKey ->
                                working = working.moveGroupByAnchor(fromKey, toKey, ::groupAnchor)
                            },
                            drop = { moved, startOrder ->
                                if (moved) {
                                    val next = working.map { it.key }
                                    if (next != startOrder) reorderGroups(next)
                                } else {
                                    hold(item)
                                }
                            },
                        )
                    } else {
                        handle(
                            key = key,
                            of = group.key,
                            groupDrag = false,
                            fullWidth = false,
                            places = { siblings().map(currentItemKey) },
                            move = { fromKey, toKey ->
                                working = working.map { g ->
                                    if (g.key != group.key) g else {
                                        val from = g.items.indexOfFirst { currentItemKey(it) == fromKey }
                                        val to = g.items.indexOfFirst { currentItemKey(it) == toKey }
                                        if (from >= 0 && to >= 0 && from != to) g.copy(items = g.items.moved(from, to)) else g
                                    }
                                }
                            },
                            drop = { moved, _ -> if (moved) reorderItems(group.key, siblings()) else hold(item) },
                        )
                    }
                    val outerGap = when {
                        aside -> Modifier.padding(start = 4.dp, end = 4.dp, bottom = 8.dp)
                        !raised && groupIndex > 0 && !showsHeader && index == 0 -> Modifier.padding(top = GroupGap)
                        else -> Modifier
                    }
                    val first = aside || index == 0
                    val last = aside || (index == group.items.lastIndex && groupFooter == null)
                    Box(outerGap.then(lifted(key))) {
                        if (itemAttached == null) {
                            SegmentSlot(first = first, last = last) {
                                itemContent(item, key == dragged, dragHandle)
                            }
                        } else {
                            Column(
                                modifier = Modifier.padding(top = if (first) 0.dp else SegmentGap),
                                verticalArrangement = Arrangement.spacedBy(SegmentGap),
                            ) {
                                CompositionLocalProvider(LocalSegment provides segmentShape(first = first, last = false)) {
                                    itemContent(item, key == dragged, dragHandle)
                                }
                                Box(Modifier.fillMaxWidth().clip(segmentShape(first = false, last = last))) {
                                    CompositionLocalProvider(LocalSegment provides MokeShapes.xs) {
                                        itemAttached()
                                    }
                                }
                            }
                        }
                    }
                }
                if (groupFooter != null) {
                    item(key = footerKeyOf(group.key), span = { GridItemSpan(maxLineSpan) }) {
                        val boxMod = if (aside) {
                            Modifier.padding(start = 4.dp, end = 4.dp, bottom = 8.dp)
                                .fillMaxWidth()
                                .clip(segmentShape(first = true, last = true))
                        } else {
                            Modifier.padding(top = SegmentGap)
                                .fillMaxWidth()
                                .clip(segmentShape(first = false, last = true))
                        }
                        Box(boxMod) {
                            CompositionLocalProvider(LocalSegment provides MokeShapes.xs) {
                                groupFooter()
                            }
                        }
                    }
                }
                if (aside && showsHeader) {
                    val next = working.getOrNull(groupIndex + 1)
                    if (next != null && !groupHasHeader(next)) {
                        item(key = breakKeyOf(group.key), span = { GridItemSpan(maxLineSpan) }) {
                            Spacer(Modifier.height(TwoColumnGroupBreak))
                        }
                    }
                }
            }
        }
    }
}

/** Drag anchor of a group: its header key when shown, or its sole item key when headerless. */
internal fun <T> ReorderGroup<T>.dragAnchor(
    itemKey: (T) -> String,
    showsHeader: Boolean = showHeader,
): String? = when {
    showsHeader -> headerKeyOf(key)
    items.size == 1 -> itemKey(items.first())
    else -> null
}

/** Moves the group owning [fromAnchor] to the position of the group owning [toAnchor]. */
internal fun <T> List<ReorderGroup<T>>.moveGroupByAnchor(
    fromAnchor: String,
    toAnchor: String,
    anchorOf: (ReorderGroup<T>) -> String?,
): List<ReorderGroup<T>> {
    val from = indexOfFirst { anchorOf(it) == fromAnchor }
    val to = indexOfFirst { anchorOf(it) == toAnchor }
    return if (from >= 0 && to >= 0 && from != to) moved(from, to) else this
}

/** Where [item] comes in the one column of a sheet, less one, so that it is seen that there is more before it. */
internal fun <T> List<ReorderGroup<T>>.indexInGrid(
    item: String, itemKey: (T) -> String, collapsed: Set<String>, headed: Boolean, hasFooter: (ReorderGroup<T>) -> Boolean,
): Int {
    var before = 0
    forEachIndexed { index, group ->
        val foot = hasFooter(group)
        val head = headed && (group.showHeader || foot)
        // Its header, or the line that parts it from the group before.
        if (head || index > 0) before++
        if (!head || group.key !in collapsed) {
            val at = group.items.indexOfFirst { itemKey(it) == item }
            if (at >= 0) return (before + at - 1).coerceAtLeast(0)
            before += group.items.size + if (foot) 1 else 0
        }
    }
    return 0
}

private fun <T> List<T>.moved(from: Int, to: Int): List<T> = toMutableList().apply { add(to, removeAt(from)) }

// Control-prefixed grid keys never collide with UUID item keys and remain Bundle-safe.
private const val GROUP_HEADER_PREFIX = "\u0000moke-hdr\u0000"
private const val GROUP_FOOTER_PREFIX = "\u0000moke-ftr\u0000"
private const val GROUP_BREAK_PREFIX = "\u0000moke-brk\u0000"
internal fun headerKeyOf(group: String): String = GROUP_HEADER_PREFIX + group
private fun footerKeyOf(group: String): String = GROUP_FOOTER_PREFIX + group
private fun breakKeyOf(group: String): String = GROUP_BREAK_PREFIX + group
