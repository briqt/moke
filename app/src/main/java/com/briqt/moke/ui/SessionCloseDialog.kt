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
import com.briqt.moke.terminal.ref
import com.briqt.moke.terminal.sameInstance
import kotlinx.coroutines.launch

private fun liveOtherClients(state: TmuxUiState, target: SessionCloseTarget): Int {
    val selected = target.selection ?: return target.otherClients
    val snapshot = state.snapshot?.takeIf { it.verified && it.scope == selected.scope } ?: return target.otherClients
    val server = snapshot.observation.server?.takeIf { it == selected.session.server } ?: return target.otherClients
    val row = snapshot.observation.sessions.singleOrNull { it.ref(server).sameInstance(selected.session) }
        ?: return target.otherClients
    return (row.clients - 1).coerceAtLeast(0)
}

/** This choice layer is the confirmation. Its frozen end target never follows a later client switch. */
@OptIn(ExperimentalLayoutApi::class, ExperimentalMaterial3Api::class)
@Composable
internal fun SessionCloseDialog(
    target: SessionCloseTarget,
    state: TmuxUiState,
    onDisconnect: () -> Unit,
    onEnd: suspend (TmuxSelection, Boolean) -> Boolean,
    onDismiss: () -> Unit,
    onRefresh: (() -> Unit)? = null,
) {
    val selection = target.selection
    val otherClients = liveOtherClients(state, target)
    val startImmediately = target.autoEnd && selection != null
    var submitting by remember(target) { mutableStateOf(startImmediately) }
    var autoEndStopped by remember(target) { mutableStateOf(false) }
    var manualFailed by remember(target) { mutableStateOf(false) }
    val cancelFocus = remember(target) { FocusRequester() }
    val scope = rememberCoroutineScope()

    LaunchedEffect(target, autoEndStopped, otherClients) {
        if (autoEndStopped && otherClients > 0) autoEndStopped = false
    }

    suspend fun runEnd(selected: TmuxSelection, onlyIfAlone: Boolean) {
        try {
            completeTmuxUiAction(
                action = { onEnd(selected, onlyIfAlone) },
                onSuccess = onDisconnect,
                onFailure = {
                    if (onlyIfAlone) autoEndStopped = true else manualFailed = true
                },
            )
        } finally {
            submitting = false
        }
    }

    LaunchedEffect(target) {
        if (startImmediately) {
            runEnd(selection, onlyIfAlone = true)
        }
    }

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
            if (selection != null && otherClients > 0) {
                Text(
                    pluralStringResource(R.plurals.tmux_close_other_clients, otherClients, otherClients),
                    style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            if (manualFailed || (autoEndStopped && otherClients == 0) || state.message != null) {
                InfoNote(state.message ?: stringResource(R.string.tmux_action_failed), error = true, modifier = Modifier.padding(top = 4.dp))
            }
        }
        DialogButtons {
            TextButton(onClick = onDismiss, enabled = !submitting, modifier = Modifier.focusRequester(cancelFocus)) {
                Text(stringResource(R.string.action_cancel))
            }
            // Request inside the dialog composition once Cancel is enabled.
            LaunchedEffect(target, submitting) { if (!submitting) cancelFocus.requestFocus() }
            val showRefresh = target.unknown || (selection != null && !submitting && (!state.canManage || state.message != null))
            if (showRefresh) {
                TextButton(
                    onClick = {
                        autoEndStopped = false
                        manualFailed = false
                        onRefresh?.invoke()
                    },
                    enabled = onRefresh != null && !submitting && !state.busy && !state.refreshing,
                ) {
                    Text(stringResource(R.string.action_refresh))
                }
            }
            if (selection != null) TextButton(
                enabled = !submitting && state.canManage,
                colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error),
                onClick = {
                    if (!submitting) {
                        submitting = true
                        autoEndStopped = false
                        manualFailed = false
                        scope.launch { runEnd(selection, onlyIfAlone = false) }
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
