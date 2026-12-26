package com.briqt.moke.ui

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.unit.Constraints

/** Measure the complete footer before assigning the remaining height to the first, terminal child. */
@Composable
internal fun TerminalContentLayout(
    modifier: Modifier = Modifier,
    minimumTerminalHeight: () -> Int,
    onBudget: (TerminalInputBudget) -> Unit,
    content: @Composable () -> Unit,
) {
    Layout(content = content, modifier = modifier) { measurables, constraints ->
        val footerConstraints = constraints.copy(minHeight = 0, maxHeight = Constraints.Infinity)
        val footers = measurables.drop(1).map { it.measure(footerConstraints) }
        val reserved = footers.sumOf { it.height }
        val height = if (constraints.hasBoundedHeight) constraints.maxHeight else reserved + minimumTerminalHeight()
        val budget = TerminalInputBudget(height, reserved, minimumTerminalHeight())
        val terminal = measurables.firstOrNull()?.measure(Constraints.fixed(constraints.maxWidth, budget.terminalHeight))
        layout(constraints.maxWidth, height) {
            terminal?.placeRelative(0, 0)
            var top = budget.terminalHeight
            footers.forEach {
                it.placeRelative(0, top)
                top += it.height
            }
            // Publish geometry only. The screen's effect performs asynchronous IME requests.
            onBudget(budget)
        }
    }
}

/**
 * Extra space below bottom controls for the home-swipe zone when the system leaves no
 * navigation-bar height of its own; while the keyboard is up it takes the bottom edge.
 */
internal fun homeGestureSpacePx(navBottom: Int, imeBottom: Int, gestureBottom: Int, keyMarginPx: Int): Int =
    if (navBottom > 0) 0 else (gestureBottom - imeBottom - keyMarginPx).coerceAtLeast(0)

/** Total bottom inset taken by system bars, IME and optional home-gesture clearance. */
internal fun terminalBottomInsetPx(
    navBottom: Int,
    imeBottom: Int,
    gestureBottom: Int,
    keyMarginPx: Int,
    hasFooter: Boolean,
): Int = maxOf(navBottom, imeBottom) + if (hasFooter) {
    homeGestureSpacePx(navBottom, imeBottom, gestureBottom, keyMarginPx)
} else 0

/**
 * In low landscape windows, hide the top bar only once the opening keyboard covers at least the
 * bar's own height (or its full target when smaller), so opening never briefly grows the terminal;
 * when closing, target drops to 0 and the bar returns in the same layout pass as the target resize.
 */
internal fun showTerminalTopBar(
    low: Boolean,
    imeBottom: Int,
    imeTargetBottom: Int,
    barHeightPx: Int,
): Boolean = !(low && imeTargetBottom > 0 && imeBottom >= minOf(barHeightPx, imeTargetBottom))

/**
 * Extra height reserved for the terminal canvas while the IME is closing so it resizes once to
 * its target height instead of stepping on each animation frame. Opening and steady state return 0.
 */
internal fun closingImeExtraHeightPx(
    visibleHeight: Int,
    navBottom: Int,
    imeBottom: Int,
    imeTargetBottom: Int,
    gestureBottom: Int,
    keyMarginPx: Int,
    hasFooter: Boolean,
): Int {
    if (visibleHeight <= 0) return 0
    val current = terminalBottomInsetPx(navBottom, imeBottom, gestureBottom, keyMarginPx, hasFooter)
    val target = terminalBottomInsetPx(navBottom, imeTargetBottom, gestureBottom, keyMarginPx, hasFooter)
    return (current - target).coerceAtLeast(0)
}
