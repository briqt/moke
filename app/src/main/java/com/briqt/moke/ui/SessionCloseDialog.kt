package com.briqt.moke.ui

import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.heading
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.briqt.moke.R
import com.briqt.moke.terminal.TmuxSelection
import com.briqt.moke.terminal.TmuxUiState
import kotlinx.coroutines.launch

/** This choice layer is the confirmation. Its frozen end target never follows a later client switch. */
@OptIn(ExperimentalLayoutApi::class, ExperimentalMaterial3Api::class)
@Composable
internal fun SessionCloseDialog(
    target: SessionCloseTarget,
    state: TmuxUiState,
    onDisconnect: () -> Unit,
    onEnd: suspend (TmuxSelection) -> Boolean,
    onDismiss: () -> Unit,
    onRefresh: (() -> Unit)? = null,
) {
    var submitting by remember(target) { mutableStateOf(false) }
    var failed by remember(target) { mutableStateOf(false) }
    val cancelFocus = remember(target) { FocusRequester() }
    val scope = rememberCoroutineScope()
    val selection = target.selection
    DialogSurface(onDismissRequest = { if (!submitting) onDismiss() }) {
        Text(stringResource(R.string.close_connection), style = MaterialTheme.typography.titleMedium, modifier = Modifier.semantics { heading() })
        Column(
            Modifier.fillMaxWidth().weight(1f, fill = false).verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Text(stringResource(R.string.tmux_target, target.targetLabel), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Text(selection?.session?.name ?: target.title, style = MaterialTheme.typography.bodyLarge)
            Text(
                stringResource(when {
                    selection != null -> R.string.tmux_close_message
                    target.unknown -> R.string.tmux_close_unknown
                    else -> R.string.session_close_plain_message
                }),
                style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            if (selection != null && target.otherClients > 0) {
                Text(
                    pluralStringResource(R.plurals.tmux_close_other_clients, target.otherClients, target.otherClients),
                    style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            if (failed || state.message != null) {
                InfoNote(state.message ?: stringResource(R.string.tmux_action_failed), error = true, modifier = Modifier.padding(top = 4.dp))
            }
        }
        DialogButtons {
            TextButton(onClick = onDismiss, enabled = !submitting, modifier = Modifier.focusRequester(cancelFocus)) {
                Text(stringResource(R.string.action_cancel))
            }
            // Request inside the dialog composition, after the Cancel focus node is attached.
            LaunchedEffect(target) { cancelFocus.requestFocus() }
            if (selection == null && target.unknown) {
                TextButton(onClick = { onRefresh?.invoke() }, enabled = onRefresh != null && !submitting && !state.busy) {
                    Text(stringResource(R.string.action_refresh))
                }
            }
            if (selection != null) TextButton(
                enabled = !submitting && state.canManage,
                colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error),
                onClick = {
                    if (!submitting) {
                        submitting = true
                        failed = false
                        scope.launch {
                            try {
                                completeTmuxUiAction({ onEnd(selection) }, onDisconnect, { failed = true })
                            } finally { submitting = false }
                        }
                    }
                },
            ) {
                Text(stringResource(if (submitting) R.string.action_working else R.string.tmux_kill))
            }
            // What leaves the most intact is the one that stands out.
            if (selection != null) MokeButton(onClick = onDisconnect, enabled = !submitting, tonal = true) { Text(stringResource(R.string.session_disconnect)) }
            else TextButton(
                onClick = onDisconnect,
                enabled = !submitting,
                colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error),
            ) { Text(stringResource(R.string.close_connection)) }
        }
    }
}
