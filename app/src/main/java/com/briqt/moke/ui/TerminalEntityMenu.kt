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
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Description
import androidx.compose.material.icons.filled.Link
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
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
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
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
import com.briqt.moke.ui.theme.mokeFieldBorderColor

/** The full target the menu shows on top: the chosen address, or the absolute file a path resolves to. */
internal fun entityMenuTitle(hit: TextHit, choice: Int): String = when (hit.entity) {
    TextEntity.URL -> hit.linkChoices.getOrNull(choice)?.url ?: hit.copyText
    else -> hit.path?.resolved ?: hit.copyText
}

/** Menu actions offered for [choice]; copy-only links omit Share. */
internal fun entityMenuActions(hit: TextHit, choice: Int, alive: Boolean): List<TextAction> = when (hit.entity) {
    TextEntity.URL -> {
        val offered = hit.linkChoices.getOrNull(choice)?.actions.orEmpty()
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

/**
 * Initial candidate index: `-1` (unselected) only when there are two or more inferred candidates to choose
 * between; `0` when there is a single target (where external open confirmation is handled in-place without
 * a fake single-choice chip or disabled copy button).
 */
internal fun entityMenuInitialChoice(hit: TextHit): Int =
    if (hit.entity == TextEntity.URL && hit.linkChoices.size >= 2) -1 else 0

/**
 * Instance-scoped UI state for one opened entity menu:
 * - Preserves [choice] and [confirmed] when scrolling or content-version updates shift [TextHit] via [syncHit];
 * - Resets cleanly whenever a fresh menu instance opens (even on the exact same stationary address).
 */
internal class EntityMenuSession(initialHit: TextHit) {
    var hit by mutableStateOf(initialHit)
        private set

    var choice by mutableIntStateOf(entityMenuInitialChoice(initialHit))
        private set

    var confirmed by mutableStateOf(false)
        private set

    val activeSpans: List<GridSpan>
        get() = hit.linkChoices.getOrNull(choice)?.spans ?: hit.spans

    fun selectChoice(index: Int) {
        val count = hit.linkChoices.size.coerceAtLeast(1)
        if (index in -1 until count) {
            choice = index
        }
    }

    fun confirmAddress() {
        confirmed = true
    }

    fun syncHit(refreshed: TextHit) {
        if (refreshed === hit) return
        val oldChoices = hit.linkChoices
        val newChoices = refreshed.linkChoices
        val equivalent = oldChoices.size == newChoices.size &&
            oldChoices.zip(newChoices).all { (a, b) ->
                a.url == b.url && a.forward == b.forward && a.actions == b.actions
            } &&
            hit.entity == refreshed.entity &&
            hit.mayBeCut == refreshed.mayBeCut &&
            hit.needsConfirm == refreshed.needsConfirm &&
            hit.inferred == refreshed.inferred
        hit = refreshed
        if (!equivalent) {
            choice = entityMenuInitialChoice(refreshed)
            confirmed = false
        } else if (choice >= newChoices.size && newChoices.isNotEmpty()) {
            choice = entityMenuInitialChoice(refreshed)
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
    val showSegmentedChoices: Boolean,
    val hintRes: Int?,
    val showConfirmToOpen: Boolean,
    val visibleActions: List<TextAction>,
    val actionChoiceIndex: Int,
)

/** Computes the exact visible controls of [EntityActionMenu] without fake single chips or disabled button rows. */
internal fun entityMenuPresentation(
    hit: TextHit,
    choice: Int,
    confirmed: Boolean,
    alive: Boolean,
): EntityMenuPresentation {
    val choices = hit.linkChoices
    val multiChoice = hit.entity == TextEntity.URL && choices.size >= 2
    if (multiChoice) {
        val actions = if (choice >= 0) orderedEntityButtons(entityMenuActions(hit, choice, alive)) else emptyList()
        return EntityMenuPresentation(
            showSegmentedChoices = true,
            hintRes = R.string.link_join_hint,
            showConfirmToOpen = false,
            visibleActions = actions,
            actionChoiceIndex = choice,
        )
    }
    val offered = entityMenuActions(hit, 0, alive)
    val canOpen = offered.any { it == TextAction.OPEN || it == TextAction.FORWARD_OPEN }
    val needsConfirm = hit.entity == TextEntity.URL && (hit.mayBeCut || hit.needsConfirm || hit.inferred)
    val hintRes = when {
        hit.entity != TextEntity.URL -> null
        hit.mayBeCut && !canOpen -> R.string.link_incomplete_copy_hint
        hit.mayBeCut -> R.string.link_cut_hint
        hit.needsConfirm || hit.inferred -> R.string.link_ambiguous_hint
        else -> null
    }
    val awaitingConfirm = needsConfirm && canOpen && !confirmed
    val visible = if (awaitingConfirm) {
        offered.filter { it == TextAction.COPY_LINK }
    } else {
        orderedEntityButtons(offered)
    }
    return EntityMenuPresentation(
        showSegmentedChoices = false,
        hintRes = hintRes,
        showConfirmToOpen = awaitingConfirm,
        visibleActions = visible,
        actionChoiceIndex = 0,
    )
}

/**
 * Whether [EntityActionMenu] should anchor near the top of the viewport so it does not cover a selection
 * or its handles in the lower portion of the visible terminal rows.
 */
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
 * The target text with every other row after an inferred row join marked, so the user can see where the rows
 * were put together.
 */
internal fun entityMenuText(hit: TextHit, choice: Int, joined: SpanStyle): AnnotatedString {
    val title = entityMenuTitle(hit, choice.coerceAtLeast(0))
    val joins = if (hit.entity == TextEntity.URL && hit.inferred) {
        hit.joins.map { it.toInt() }.filter { it in 1 until title.length }
    } else emptyList()
    if (joins.isEmpty()) return AnnotatedString(title)
    val bounds = listOf(0) + joins + title.length
    return buildAnnotatedString {
        bounds.zipWithNext().forEachIndexed { i, (start, end) ->
            if (i % 2 == 1) withStyle(joined) { append(title.substring(start, end)) } else append(title.substring(start, end))
        }
    }
}

/** Labels of multi-candidate inferred address choices: the whole address, then each shorter candidate by row count. */
@Composable
private fun linkChoiceLabels(hit: TextHit): List<String> =
    listOf(stringResource(R.string.link_choice_whole)) +
        hit.candidates.map {
            val rows = it.spans.size
            if (rows <= 1) stringResource(R.string.link_choice_first_line)
            else pluralStringResource(R.plurals.link_choice_first_rows, rows, rows)
        }

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun EntitySegmentedChoices(
    options: List<String>,
    selectedIndex: Int,
    onSelect: (Int) -> Unit,
    modifier: Modifier = Modifier,
) {
    val baseShape = RoundedCornerShape(10.dp)
    SingleChoiceSegmentedButtonRow(modifier = modifier.fillMaxWidth()) {
        options.forEachIndexed { index, text ->
            SegmentedButton(
                selected = selectedIndex == index,
                onClick = { onSelect(index) },
                modifier = Modifier.testTag("entity_menu_choice_$index"),
                shape = SegmentedButtonDefaults.itemShape(index = index, count = options.size, baseShape = baseShape),
                icon = {},
                border = SegmentedButtonDefaults.borderStroke(color = mokeFieldBorderColor()),
                colors = SegmentedButtonDefaults.colors(
                    activeContainerColor = MaterialTheme.colorScheme.secondaryContainer,
                    activeContentColor = MaterialTheme.colorScheme.onSecondaryContainer,
                    inactiveContainerColor = MaterialTheme.colorScheme.surface,
                    inactiveContentColor = MaterialTheme.colorScheme.onSurfaceVariant,
                ),
            ) {
                Text(text, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
    }
}

/**
 * Single floating ink card for a recognized link or path: opaque `surfaceContainerHigh` matching
 * `TerminalSearchBar`, complete monospace target with subtle seam underline on inferred joins,
 * top-right close button, integrated long-press Paste on the left, and zero fake chips or disabled buttons.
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
    onChoiceChanged: (Int) -> Unit = {},
    onInteract: () -> Unit = {},
) {
    val hit = session.hit
    val choice = session.choice
    val confirmed = session.confirmed
    val choices = hit.linkChoices
    val state = entityMenuPresentation(hit, choice, confirmed, alive)
    val showBottomRow = canPaste || state.visibleActions.isNotEmpty() || state.showConfirmToOpen
    val titleScroll = rememberScrollState()
    val cardFallbackScroll = rememberScrollState()

    LaunchedEffect(session, choice) {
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
                    val title = entityMenuText(
                        hit,
                        choice,
                        SpanStyle(
                            background = MaterialTheme.colorScheme.surfaceVariant,
                            textDecoration = TextDecoration.Underline,
                        ),
                    )
                    Text(
                        title,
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
                if (previewTarget != null && TextAction.PREVIEW in entityMenuActions(hit, 0, alive)) {
                    Text(
                        stringResource(R.string.path_preview_target, previewTarget),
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
                if (state.showSegmentedChoices) {
                    EntitySegmentedChoices(
                        options = linkChoiceLabels(hit).take(choices.size),
                        selectedIndex = choice,
                        onSelect = { index ->
                            session.selectChoice(index)
                            onInteract()
                            onChoiceChanged(index)
                        },
                        modifier = Modifier.padding(start = 26.dp, end = 6.dp, top = 6.dp),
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
                                    onClick = { onAction(action, state.actionChoiceIndex) },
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
                                    onClick = { onAction(action, state.actionChoiceIndex) },
                                    modifier = Modifier.testTag("entity_menu_action_${action.name}"),
                                ) {
                                    Text(stringResource(label), color = MaterialTheme.colorScheme.onSurface)
                                }
                            }
                        }
                        if (state.showConfirmToOpen) {
                            TextButton(
                                onClick = {
                                    session.confirmAddress()
                                    onInteract()
                                },
                                modifier = Modifier.testTag("entity_menu_confirm"),
                            ) {
                                Text(
                                    stringResource(R.string.link_confirm_open),
                                    color = MaterialTheme.colorScheme.onSurface,
                                    fontWeight = FontWeight.Medium,
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}
