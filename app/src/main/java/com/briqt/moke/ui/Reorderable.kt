package com.briqt.moke.ui

import androidx.compose.foundation.gestures.detectDragGesturesAfterLongPress
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.itemsIndexed
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.toOffset
import androidx.compose.ui.unit.toSize
import androidx.compose.ui.zIndex

/** 一个分组：稳定的组键 + 组内有序条目。 */
data class ReorderGroup<T>(val key: String, val items: List<T>, val label: String = key)

/** The least width of a row, at the usual size of type: what is wider than two of them has two columns. */
private const val COLUMN = 340

/**
 * 可折叠、长按拖动重排的分组列表，宽度够就分成几列。
 *
 *  - 长按 [header] 提供的 `handle` 拖动 → 调整分组之间的顺序（整块移动，松手回调 [onReorderGroups] 交新组键序）。
 *  - 长按 [itemContent] 提供的 `handle` 拖动 → 只在本组内重排（松手回调 [onReorderItems] 交该组新条目序）。
 *  - 长按条目后原地松手（没移出触摸容差）→ [onItemHold]，行用它弹出菜单，与桌面图标的长按一致。
 *  - 没有 [header] 时不画组头；[collapsed] 内的组只有组头。
 *
 * 被拖项的中心进到哪一格就换到那一格，松手前只改内部副本，不落库。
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
    itemContent: @Composable (item: T, dragging: Boolean, handle: Modifier) -> Unit,
) {
    val grid = rememberLazyGridState()
    var working by remember { mutableStateOf(groups) }
    var dragged by remember { mutableStateOf<String?>(null) }
    var offset by remember { mutableStateOf(Offset.Zero) }
    // The gesture outlives recompositions.
    val reorderGroups by rememberUpdatedState(onReorderGroups)
    val reorderItems by rememberUpdatedState(onReorderItems)
    val hold by rememberUpdatedState(onItemHold)

    // 外部数据变化时同步，拖动中不打断。
    LaunchedEffect(groups, dragged) { if (dragged == null) working = groups }

    /** [places] are the keys of what [key] can change places with, in the group [of]. */
    fun handle(key: String, of: String, places: () -> List<String>, move: (from: Int, to: Int) -> Unit, drop: (moved: Boolean) -> Unit) =
        Modifier.pointerInput(key, of) {
            var travel = 0f
            fun end() { dragged = null; offset = Offset.Zero }
            detectDragGesturesAfterLongPress(
                onDragStart = { dragged = key; offset = Offset.Zero; travel = 0f },
                onDragEnd = { drop(travel >= viewConfiguration.touchSlop); end() },
                onDragCancel = { end() },
                onDrag = { change, amount ->
                    change.consume()
                    travel += amount.getDistance()
                    val shown = grid.layoutInfo
                    // With nothing beside it a row only goes up and down.
                    offset += if (shown.maxSpan > 1 && !isHeaderKey(key)) amount else Offset(0f, amount.y)
                    val own = shown.visibleItemsInfo.firstOrNull { it.key == key } ?: return@detectDragGesturesAfterLongPress
                    val middle = Rect(own.offset.toOffset() + offset, own.size.toSize()).center
                    val order = places()
                    val target = shown.visibleItemsInfo.firstOrNull {
                        it.key != key && it.key in order && Rect(it.offset.toOffset(), it.size.toSize()).contains(middle)
                    } ?: return@detectDragGesturesAfterLongPress
                    move(order.indexOf(key), order.indexOf(target.key))
                    // 换格后它落在 target 的位置，位移跟着校正，仍在手指下。
                    offset += (own.offset - target.offset).toOffset()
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
        working.forEach { group ->
            if (header != null) {
                val key = headerKeyOf(group.key)
                item(key = key, span = { GridItemSpan(maxLineSpan) }) {
                    Box(lifted(key)) {
                        header(group, key == dragged, handle(
                            key, group.key,
                            places = { working.map { headerKeyOf(it.key) } },
                            move = { from, to -> working = working.moved(from, to) },
                            drop = { reorderGroups(working.map { it.key }) },
                        ))
                    }
                }
            }
            if (group.key !in collapsed) itemsIndexed(group.items, key = { _, item -> itemKey(item) }) { index, item ->
                val key = itemKey(item)
                fun siblings() = working.first { it.key == group.key }.items
                Box(lifted(key).then(if (aside) Modifier.padding(start = 4.dp, end = 4.dp, bottom = 8.dp) else Modifier)) {
                    // Beside each other they do not make up one group.
                    Segment(if (aside) 0 else index, if (aside) 1 else group.items.size) {
                        itemContent(item, key == dragged, handle(
                            key, group.key,
                            places = { siblings().map(itemKey) },
                            move = { from, to ->
                                working = working.map { if (it.key == group.key) it.copy(items = it.items.moved(from, to)) else it }
                            },
                            drop = { moved -> if (moved) reorderItems(group.key, siblings()) else hold(item) },
                        ))
                    }
                }
            }
        }
    }
}

private fun <T> List<T>.moved(from: Int, to: Int): List<T> = toMutableList().apply { add(to, removeAt(from)) }

// 分组头的稳定键：带控制符前缀，绝不与条目键（主机 id 的 UUID）冲突，且可进 Bundle。
private const val GROUP_HEADER_PREFIX = "\u0000moke-hdr\u0000"
private fun headerKeyOf(group: String): String = GROUP_HEADER_PREFIX + group
private fun isHeaderKey(key: String): Boolean = key.startsWith(GROUP_HEADER_PREFIX)
