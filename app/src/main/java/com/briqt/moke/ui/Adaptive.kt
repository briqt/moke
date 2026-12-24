package com.briqt.moke.ui

import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.calculateEndPadding
import androidx.compose.foundation.layout.calculateStartPadding
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imeAnimationTarget
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.briqt.moke.ui.theme.MokeDimens
import kotlin.math.roundToInt

enum class HomeNavMode {
    Bottom,
    CollapsedRail,
    ExpandedRail,
}

@Immutable
data class WindowAdaptiveSpec(
    val widthDp: Int,
    val heightDp: Int,
    val homeNavMode: HomeNavMode,
    val constrainReadableWidth: Boolean,
    val twoPaneAppearance: Boolean,
    val wideTerminalOverlay: Boolean,
)

internal fun windowAdaptiveSpec(widthDp: Int, heightDp: Int): WindowAdaptiveSpec {
    val w = widthDp.coerceAtLeast(0)
    val h = heightDp.coerceAtLeast(0)
    val navMode = when {
        w < 600 -> HomeNavMode.Bottom
        w >= 840 && h >= 480 -> HomeNavMode.ExpandedRail
        else -> HomeNavMode.CollapsedRail
    }
    return WindowAdaptiveSpec(
        widthDp = w,
        heightDp = h,
        homeNavMode = navMode,
        constrainReadableWidth = w >= 600,
        twoPaneAppearance = w >= 720 && w > h,
        wideTerminalOverlay = w >= 600,
    )
}

@Composable
fun rememberWindowAdaptiveSpec(): WindowAdaptiveSpec {
    val containerSize = LocalWindowInfo.current.containerSize
    val density = LocalDensity.current
    val widthDp = with(density) { containerSize.width.toDp().value.roundToInt() }
    val heightDp = with(density) { containerSize.height.toDp().value.roundToInt() }
    return remember(widthDp, heightDp) { windowAdaptiveSpec(widthDp, heightDp) }
}

/** Text so large that what fits side by side at the usual sizes goes one below the other. */
@Composable
internal fun largeText(): Boolean = LocalDensity.current.fontScale > 1.3f

/**
 * Full-width wrapper keeping list item touch alignment anchored across the viewport while
 * constraining visible content to [maxWidth] centered horizontally.
 */
@Composable
fun CenteredItem(
    modifier: Modifier = Modifier,
    maxWidth: Dp = MokeDimens.contentMaxWidth,
    content: @Composable BoxScope.() -> Unit,
) {
    Box(
        modifier = modifier.fillMaxWidth(),
        contentAlignment = Alignment.TopCenter,
    ) {
        Box(
            modifier = Modifier
                .widthIn(max = maxWidth)
                .fillMaxWidth(),
            content = content,
        )
    }
}

/**
 * Full-bleed vertical scroll container (so edge scrollbars and side-margin swipe work across the
 * whole width) with an inner column constrained to [maxWidth] and centered horizontally.
 */
@Composable
fun CenteredScrollColumn(
    modifier: Modifier = Modifier,
    contentPadding: PaddingValues = PaddingValues(0.dp),
    extraContainerModifier: Modifier = Modifier,
    innerPadding: PaddingValues = RowsPadding,
    maxWidth: Dp = MokeDimens.contentMaxWidth,
    verticalArrangement: Arrangement.Vertical = Arrangement.Top,
    scrollState: ScrollState = rememberScrollState(),
    content: @Composable ColumnScope.() -> Unit,
) {
    val direction = LocalLayoutDirection.current
    Column(
        modifier = modifier
            .fillMaxSize()
            .padding(
                start = contentPadding.calculateStartPadding(direction), top = contentPadding.calculateTopPadding(),
                end = contentPadding.calculateEndPadding(direction),
            )
            .imePadding()
            .then(extraContainerModifier)
            .verticalScroll(scrollState),
    ) {
        Column(
            modifier = Modifier
                .align(Alignment.CenterHorizontally)
                .widthIn(max = maxWidth)
                .fillMaxWidth()
                // What the system bar covers can be scrolled out from under it.
                .padding(bottom = contentPadding.calculateBottomPadding())
                .padding(innerPadding),
            verticalArrangement = verticalArrangement,
            content = content,
        )
    }
}

/** How much of the end of a list lies under the system bar or, where nothing gives way to it, the keyboard. */
@OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
@Composable
internal fun listEnd(padding: PaddingValues = PaddingValues()): Dp =
    maxOf(padding.calculateBottomPadding(), WindowInsets.imeAnimationTarget.asPaddingValues().calculateBottomPadding())

/** So low a window, a phone on its side, that what is not needed to use a panel leaves its height to the list. */
@Composable
internal fun lowWindow(): Boolean = LocalWindowInfo.current.containerDpSize.height < 480.dp
