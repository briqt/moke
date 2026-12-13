package com.briqt.moke.ui

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.combinedClickable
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
 * The initial choice: none for a link joined by inference, so nothing is acted on before the user has read
 * which address they want.
 */
internal fun entityMenuInitialChoice(hit: TextHit): Int = if (hit.inferred) -1 else 0

/**
 * The target text with the part that follows an inferred row join marked, so the user can see where the
 * rows were put together.
 */
internal fun entityMenuText(hit: TextHit, choice: Int, joined: SpanStyle): AnnotatedString {
    val title = entityMenuTitle(hit, choice.coerceAtLeast(0))
    val at = hit.joinAt?.toInt()?.takeIf { choice <= 0 && hit.inferred && it in 1 until title.length }
        ?: return AnnotatedString(title)
    return buildAnnotatedString {
        append(title.substring(0, at))
        withStyle(joined) { append(title.substring(at)) }
    }
}

/**
 * Menu for a recognized link or path: the complete target on one line (middle elided; long-press shows all of
 * it), and its actions. A link whose rows were joined by inference is shown in full with the join marked,
 * and offers the whole address and its first row; neither is chosen in advance.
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
) {
    var choice by remember(hit) { mutableIntStateOf(entityMenuInitialChoice(hit)) }
    var expanded by remember(hit) { mutableStateOf(hit.inferred) }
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
            if (directoryUnknown) {
                Text(
                    stringResource(R.string.path_directory_unknown),
                    style = MaterialTheme.typography.labelSmall,
                    modifier = Modifier.padding(start = 26.dp, top = 2.dp),
                )
            }
            if (hit.inferred) {
                Text(
                    stringResource(R.string.link_join_hint),
                    style = MaterialTheme.typography.labelSmall,
                    modifier = Modifier.padding(start = 26.dp, top = 2.dp),
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.padding(start = 26.dp, top = 4.dp)) {
                    val chipColors = FilterChipDefaults.filterChipColors(
                        labelColor = MaterialTheme.colorScheme.inverseOnSurface,
                        selectedContainerColor = MaterialTheme.colorScheme.inversePrimary,
                    )
                    listOf(R.string.link_choice_whole, R.string.link_choice_first_line).take(choices.size).forEachIndexed { index, label ->
                        FilterChip(
                            selected = choice == index,
                            onClick = { choice = index },
                            label = { Text(stringResource(label)) },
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
