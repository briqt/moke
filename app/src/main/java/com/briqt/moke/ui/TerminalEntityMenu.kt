package com.briqt.moke.ui

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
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
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import com.briqt.moke.R
import com.briqt.moke.core.uniffi.TextAction
import com.briqt.moke.core.uniffi.TextEntity
import com.briqt.moke.core.uniffi.TextHit
import com.briqt.moke.terminal.linkChoices
import com.briqt.moke.terminal.needsChoice
import com.briqt.moke.ui.theme.MokeDimens
import com.briqt.moke.ui.theme.MokeShapes

/** The full target the menu shows on top: the chosen address, or the absolute file a path resolves to. */
internal fun entityMenuTitle(hit: TextHit, choice: Int): String = when (hit.entity) {
    TextEntity.URL -> hit.linkChoices.getOrNull(choice)?.url ?: hit.copyText
    else -> hit.path?.resolved ?: hit.copyText
}

/** Menu buttons in order. Paste stays on the selection's own floating bar. */
internal fun entityMenuActions(hit: TextHit, choice: Int, alive: Boolean): List<TextAction> = when (hit.entity) {
    TextEntity.URL -> hit.linkChoices.getOrNull(choice)?.actions.orEmpty().filter {
        it == TextAction.OPEN || it == TextAction.COPY_LINK || it == TextAction.SHARE ||
            (it == TextAction.FORWARD_OPEN && alive)
    }
    TextEntity.ABSOLUTE_PATH, TextEntity.RELATIVE_PATH -> hit.actions.filter {
        it == TextAction.PREVIEW || it == TextAction.COPY
    }
    TextEntity.TEXT -> emptyList()
}

/**
 * The initial choice: none for a link joined by inference or possibly cut at the edge, so nothing is acted on
 * before the user has read which address they want.
 */
internal fun entityMenuInitialChoice(hit: TextHit): Int = if (hit.needsChoice) -1 else 0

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

/** Labels of the address choices: the whole address, then each shorter address by the rows it spans. */
@Composable
private fun linkChoiceLabels(hit: TextHit): List<String> =
    listOf(stringResource(if (hit.inferred) R.string.link_choice_whole else R.string.link_choice_as_shown)) +
        hit.candidates.map {
            val rows = it.spans.size
            if (rows <= 1) stringResource(R.string.link_choice_first_line)
            else pluralStringResource(R.plurals.link_choice_first_rows, rows, rows)
        }

/**
 * Menu for a recognized link or path: the complete target on one line (middle elided; long-press shows all of
 * it), and its actions. A link whose rows were joined by inference is shown in full with the joins marked,
 * and offers the whole address and the address up to each join; a link that may be cut at the edge is shown
 * in full with a note. Neither is chosen in advance. A path that can be previewed also names the connection
 * the preview reads from.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun EntityActionMenu(
    hit: TextHit,
    alive: Boolean,
    directoryUnknown: Boolean,
    onAction: (TextAction, Int) -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
    previewTarget: String? = null,
) {
    var choice by remember(hit) { mutableIntStateOf(entityMenuInitialChoice(hit)) }
    var expanded by remember(hit) { mutableStateOf(hit.needsChoice) }
    val choices = hit.linkChoices
    Surface(
        color = MaterialTheme.colorScheme.inverseSurface.copy(alpha = 0.95f),
        contentColor = MaterialTheme.colorScheme.inverseOnSurface,
        shape = MokeShapes.floating,
        modifier = modifier.widthIn(max = MokeDimens.terminalControlsMaxWidth).fillMaxWidth(),
    ) {
        Column(modifier = Modifier.padding(start = 12.dp, end = 2.dp, top = 8.dp)) {
            Row(verticalAlignment = Alignment.Top, modifier = Modifier.padding(end = 10.dp)) {
                Icon(
                    if (hit.entity == TextEntity.URL) Icons.Filled.Link else Icons.Filled.Description,
                    contentDescription = null,
                    modifier = Modifier.size(18.dp),
                )
                val title = entityMenuText(
                    hit, choice,
                    SpanStyle(
                        background = MaterialTheme.colorScheme.inversePrimary.copy(alpha = 0.35f),
                        textDecoration = TextDecoration.Underline,
                    ),
                )
                val textModifier = Modifier.weight(1f).padding(start = 8.dp)
                    .combinedClickable(onClick = { expanded = !expanded }, onLongClick = { expanded = !expanded })
                if (expanded) {
                    Text(
                        title,
                        style = MaterialTheme.typography.bodySmall,
                        modifier = textModifier.heightIn(max = 160.dp).verticalScroll(rememberScrollState()),
                    )
                } else {
                    Text(
                        title,
                        style = MaterialTheme.typography.bodySmall,
                        maxLines = 1,
                        overflow = TextOverflow.MiddleEllipsis,
                        modifier = textModifier,
                    )
                }
            }
            if (previewTarget != null && TextAction.PREVIEW in entityMenuActions(hit, 0, alive)) {
                Text(
                    stringResource(R.string.path_preview_target, previewTarget),
                    style = MaterialTheme.typography.labelSmall,
                    modifier = Modifier.padding(start = 26.dp, top = 2.dp),
                )
            }
            if (directoryUnknown) {
                Text(
                    stringResource(R.string.path_directory_unknown),
                    style = MaterialTheme.typography.labelSmall,
                    modifier = Modifier.padding(start = 26.dp, top = 2.dp),
                )
            }
            if (hit.needsChoice) {
                if (hit.inferred) {
                    Text(
                        stringResource(R.string.link_join_hint),
                        style = MaterialTheme.typography.labelSmall,
                        modifier = Modifier.padding(start = 26.dp, top = 2.dp),
                    )
                }
                if (hit.mayBeCut) {
                    Text(
                        stringResource(R.string.link_cut_hint),
                        style = MaterialTheme.typography.labelSmall,
                        modifier = Modifier.padding(start = 26.dp, top = 2.dp),
                    )
                }
                Row(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.padding(start = 26.dp, top = 4.dp, end = 10.dp).horizontalScroll(rememberScrollState()),
                ) {
                    val chipColors = FilterChipDefaults.filterChipColors(
                        labelColor = MaterialTheme.colorScheme.inverseOnSurface,
                        selectedContainerColor = MaterialTheme.colorScheme.inversePrimary,
                    )
                    linkChoiceLabels(hit).take(choices.size).forEachIndexed { index, label ->
                        FilterChip(
                            selected = choice == index,
                            onClick = { choice = index },
                            label = { Text(label) },
                            colors = chipColors,
                        )
                    }
                }
            }
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.End,
                modifier = Modifier.fillMaxWidth(),
            ) {
                val color = MaterialTheme.colorScheme.inversePrimary
                for (action in entityMenuActions(hit, choice.coerceAtLeast(0), alive)) {
                    val label = when (action) {
                        TextAction.OPEN -> R.string.link_open
                        TextAction.FORWARD_OPEN -> R.string.link_forward_open
                        TextAction.PREVIEW -> R.string.viewer_mode_preview
                        TextAction.SHARE -> R.string.selection_share
                        else -> R.string.copy_text
                    }
                    TextButton(onClick = { onAction(action, choice) }, enabled = choice >= 0) {
                        Text(stringResource(label), color = if (choice >= 0) color else color.copy(alpha = 0.38f))
                    }
                }
                IconButton(onClick = onDismiss) {
                    Icon(Icons.Filled.Close, contentDescription = stringResource(R.string.action_close), modifier = Modifier.size(18.dp))
                }
            }
        }
    }
}
