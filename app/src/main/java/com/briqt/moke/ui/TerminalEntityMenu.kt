package com.briqt.moke.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Description
import androidx.compose.material.icons.filled.Link
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.briqt.moke.R
import com.briqt.moke.core.uniffi.GridSpan
import com.briqt.moke.core.uniffi.TextAction
import com.briqt.moke.core.uniffi.TextEntity
import com.briqt.moke.core.uniffi.TextHit
import com.briqt.moke.terminal.linkChoices
import com.briqt.moke.ui.theme.MokeDimens
import com.briqt.moke.ui.theme.MokeMono
import com.briqt.moke.ui.theme.MokeShapes

/** Whether [url] includes a path, query, or fragment delimiter after `://`, proving its host and port ended. */
internal fun urlAuthorityTerminated(url: String): Boolean {
    val afterScheme = url.substringAfter("://", missingDelimiterValue = "")
    return afterScheme.any { it == '/' || it == '?' || it == '#' }
}

/** The full target the menu shows on top: the recognized address, or the absolute file a path resolves to. */
internal fun entityMenuTitle(hit: TextHit, choice: Int = 0): String = when (hit.entity) {
    TextEntity.URL -> hit.linkChoices.getOrNull(choice)?.url ?: hit.url ?: hit.copyText
    else -> hit.path?.resolved ?: hit.copyText
}

/** Menu actions offered for [hit]; copy-only links omit Share. */
internal fun entityMenuActions(hit: TextHit, choice: Int = 0, alive: Boolean): List<TextAction> = when (hit.entity) {
    TextEntity.URL -> {
        val offered = hit.linkChoices.getOrNull(choice)?.actions ?: hit.actions
        val canOpen = TextAction.OPEN in offered || (alive && TextAction.FORWARD_OPEN in offered)
        offered.filter {
            it == TextAction.OPEN || it == TextAction.COPY_LINK ||
                (it == TextAction.FORWARD_OPEN && alive) ||
                (it == TextAction.SHARE && canOpen)
        }
    }
    TextEntity.ABSOLUTE_PATH, TextEntity.RELATIVE_PATH -> hit.actions.filter {
        it == TextAction.PREVIEW || it == TextAction.COPY
    }
    TextEntity.TEXT -> emptyList()
}

/** Every recognized entity defaults immediately to index `0` (the full recognized address or path). */
internal fun entityMenuInitialChoice(@Suppress("UNUSED_PARAMETER") hit: TextHit): Int = 0

/**
 * Instance-scoped UI state for one opened entity menu:
 * keeps [hit] and full per-row [activeSpans] synchronized across scrollback shifts via [syncHit].
 */
internal class EntityMenuSession(initialHit: TextHit) {
    var hit by mutableStateOf(initialHit)
        private set

    var choice by mutableIntStateOf(entityMenuInitialChoice(initialHit))
        private set

    val activeSpans: List<GridSpan>
        get() = hit.spans

    fun syncHit(refreshed: TextHit) {
        if (refreshed !== hit) {
            hit = refreshed
        }
    }
}

/** Orders visible entity buttons with secondary actions first and the primary open/preview action rightmost. */
private fun orderedEntityButtons(actions: List<TextAction>): List<TextAction> {
    val secondary = actions.filter {
        it == TextAction.COPY_LINK || it == TextAction.COPY || it == TextAction.SHARE
    }
    val primary = actions.filter {
        it == TextAction.OPEN || it == TextAction.FORWARD_OPEN || it == TextAction.PREVIEW
    }
    return secondary + primary
}

internal data class EntityMenuPresentation(
    val hintRes: Int?,
    val visibleActions: List<TextAction>,
)

/** Computes the exact visible controls of [EntityActionMenu]: optional 1-line truncation hint and direct action row. */
internal fun entityMenuPresentation(
    hit: TextHit,
    alive: Boolean,
): EntityMenuPresentation {
    val offered = entityMenuActions(hit, 0, alive)
    val canOpen = offered.any { it == TextAction.OPEN || it == TextAction.FORWARD_OPEN }
    val hintRes = when {
        hit.entity != TextEntity.URL || !hit.mayBeCut -> null
        !canOpen && !urlAuthorityTerminated(hit.url.orEmpty()) -> R.string.link_incomplete_copy_hint
        else -> R.string.link_cut_hint
    }
    return EntityMenuPresentation(
        hintRes = hintRes,
        visibleActions = orderedEntityButtons(offered),
    )
}

/**
 * Computes top clearance for [EntityActionMenu] when [searchOpen] is active, clamping against
 * [viewportHeight] so an ultra-short viewport (such as 96.dp with a 68.dp search bar) still leaves
 * ~74-78.dp of scrollable height for the floating menu card rather than collapsing it to 0.dp.
 */
internal fun entityMenuSearchClearance(
    searchOpen: Boolean,
    searchBarHeight: Dp,
    viewportHeight: Dp,
): Dp {
    if (!searchOpen) return 10.dp
    val raw = if (searchBarHeight > 0.dp) searchBarHeight + 20.dp else 78.dp
    if (viewportHeight <= 0.dp) return raw
    val maxClearance = (viewportHeight - 88.dp).coerceAtLeast(10.dp)
    return raw.coerceAtMost(maxClearance)
}

/**
 * Whether [EntityActionMenu] should anchor near the top of the viewport so it does not cover a selection
 * or its handles in the lower portion of the visible terminal rows.
 */
internal fun entityMenuAnchorsTop(spans: List<GridSpan>, topRow: Int, visibleRows: Int): Boolean {
    if (visibleRows <= 0 || spans.isEmpty()) return false
    val minScreenRow = spans.minOf { it.row - topRow }
    val maxScreenRow = spans.maxOf { it.row - topRow }
    val threshold = (visibleRows * 0.55f).toInt().coerceAtLeast(1)
    if (maxScreenRow < threshold || maxScreenRow >= visibleRows + 2) return false
    val spaceAbove = minScreenRow.coerceAtLeast(0)
    val spaceBelow = (visibleRows - 1 - maxScreenRow).coerceAtLeast(0)
    return spaceAbove >= spaceBelow
}

/**
 * Unified 2-row floating ink card for a recognized link or path: opaque `surfaceContainerHigh` matching
 * `TerminalSearchBar`, full scrollable plain monospace target, optional 1-line truncation or path subtitle,
 * top-right close button, integrated long-press Paste on the left, and direct 1-tap actions on the right.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun EntityActionMenu(
    session: EntityMenuSession,
    alive: Boolean,
    directoryUnknown: Boolean,
    onAction: (TextAction, Int) -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
    previewTarget: String? = null,
    canPaste: Boolean = false,
    announcesUpload: Boolean = false,
    onPaste: () -> Unit = {},
    @Suppress("UNUSED_PARAMETER") onChoiceChanged: (Int) -> Unit = {},
    onInteract: () -> Unit = {},
) {
    val hit = session.hit
    val state = entityMenuPresentation(hit, alive)
    val showBottomRow = canPaste || state.visibleActions.isNotEmpty()
    val titleScroll = rememberScrollState()
    val cardFallbackScroll = rememberScrollState()

    LaunchedEffect(session) {
        titleScroll.scrollTo(0)
        cardFallbackScroll.scrollTo(0)
    }
    LaunchedEffect(titleScroll.isScrollInProgress, cardFallbackScroll.isScrollInProgress) {
        if (titleScroll.isScrollInProgress || cardFallbackScroll.isScrollInProgress) {
            onInteract()
        }
    }

    BoxWithConstraints(
        modifier = modifier
            .widthIn(max = MokeDimens.terminalControlsMaxWidth)
            .fillMaxWidth(),
    ) {
        // Bound the URL text scroll box proportionally to available viewport height (never below 38.dp
        // and never above 136.dp) while allowing the outer card Column to scroll smoothly whenever total
        // content exceeds maxHeight. Neither the header/close row nor the action controls can collapse to 0.
        val urlMaxHeight = if (maxHeight.value.isFinite()) {
            (maxHeight * 0.42f).coerceIn(38.dp, 136.dp)
        } else {
            136.dp
        }
        Surface(
            color = MaterialTheme.colorScheme.surfaceContainerHigh,
            contentColor = MaterialTheme.colorScheme.onSurface,
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
            shape = MokeShapes.card,
            shadowElevation = 4.dp,
            modifier = Modifier
                .fillMaxWidth()
                .onFocusChanged { if (it.hasFocus) onInteract() }
                .pointerInput(Unit) {
                    awaitEachGesture {
                        awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                        onInteract()
                    }
                },
        ) {
            Column(
                modifier = Modifier
                    .verticalScroll(cardFallbackScroll)
                    .padding(
                        start = 12.dp,
                        end = 6.dp,
                        top = 6.dp,
                        bottom = if (showBottomRow) 4.dp else 10.dp,
                    ),
            ) {
                Row(
                    verticalAlignment = Alignment.Top,
                    modifier = Modifier.fillMaxWidth().heightIn(min = 36.dp),
                ) {
                    Icon(
                        if (hit.entity == TextEntity.URL) Icons.Filled.Link else Icons.Filled.Description,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(top = 7.dp).size(18.dp),
                    )
                    Text(
                        entityMenuTitle(hit),
                        fontFamily = MokeMono,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier
                            .weight(1f)
                            .padding(start = 8.dp, top = 5.dp, end = 4.dp)
                            .heightIn(min = 24.dp, max = urlMaxHeight)
                            .verticalScroll(titleScroll)
                            .testTag("entity_menu_title"),
                    )
                    IconButton(
                        onClick = onDismiss,
                        modifier = Modifier.size(32.dp).testTag("entity_menu_close"),
                    ) {
                        Icon(
                            Icons.Filled.Close,
                            contentDescription = stringResource(R.string.action_close),
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(18.dp),
                        )
                    }
                }
                if (!previewTarget.isNullOrEmpty() && TextAction.PREVIEW in state.visibleActions) {
                    Text(
                        previewTarget,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(start = 26.dp, end = 6.dp, top = 2.dp),
                    )
                }
                if (directoryUnknown) {
                    Text(
                        stringResource(R.string.path_directory_unknown),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(start = 26.dp, end = 6.dp, top = 2.dp),
                    )
                }
                if (state.hintRes != null) {
                    Text(
                        stringResource(state.hintRes),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(start = 26.dp, end = 6.dp, top = 2.dp),
                    )
                }
                if (showBottomRow) {
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(2.dp, Alignment.End),
                        itemVerticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.fillMaxWidth().padding(end = 4.dp, top = 2.dp),
                    ) {
                        if (canPaste) {
                            val pasteLabel = if (announcesUpload) R.string.attach_paste_upload else R.string.paste_text
                            TextButton(
                                onClick = onPaste,
                                modifier = Modifier.testTag("entity_menu_paste"),
                            ) {
                                Text(
                                    stringResource(pasteLabel),
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            Spacer(Modifier.weight(1f))
                        }
                        for (action in state.visibleActions) {
                            val label = when (action) {
                                TextAction.OPEN -> R.string.link_open
                                TextAction.FORWARD_OPEN -> R.string.link_forward_open
                                TextAction.PREVIEW -> R.string.viewer_mode_preview
                                TextAction.SHARE -> R.string.selection_share
                                else -> R.string.copy_text
                            }
                            val isPrimary = action == TextAction.OPEN ||
                                action == TextAction.FORWARD_OPEN ||
                                action == TextAction.PREVIEW
                            if (isPrimary) {
                                FilledTonalButton(
                                    onClick = { onAction(action, 0) },
                                    shape = MokeShapes.control,
                                    contentPadding = PaddingValues(horizontal = 14.dp, vertical = 6.dp),
                                    colors = ButtonDefaults.filledTonalButtonColors(
                                        containerColor = MaterialTheme.colorScheme.secondaryContainer,
                                        contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
                                    ),
                                    modifier = Modifier
                                        .padding(start = 2.dp)
                                        .testTag("entity_menu_action_${action.name}"),
                                ) {
                                    Text(stringResource(label))
                                }
                            } else {
                                TextButton(
                                    onClick = { onAction(action, 0) },
                                    modifier = Modifier.testTag("entity_menu_action_${action.name}"),
                                ) {
                                    Text(stringResource(label), color = MaterialTheme.colorScheme.onSurface)
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}
