package com.briqt.moke.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.snapshotFlow
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import com.briqt.moke.data.SessionPersistence
import com.briqt.moke.terminal.TermSession
import com.briqt.moke.core.uniffi.SessionCloseAction
import com.briqt.moke.core.uniffi.sessionCloseAction as coreSessionCloseAction
import com.briqt.moke.core.uniffi.sessionCloseHidesMessage
import com.briqt.moke.core.uniffi.sessionCloseTarget
import com.briqt.moke.core.uniffi.tmuxCurrentSelection
import com.briqt.moke.core.uniffi.tmuxIsCurrentRow
import com.briqt.moke.data.RemoteCloseAction
import com.briqt.moke.terminal.TmuxPresence
import com.briqt.moke.terminal.TmuxIntent
import com.briqt.moke.terminal.TmuxSelection
import com.briqt.moke.terminal.TmuxSession
import com.briqt.moke.terminal.TmuxUiState
import com.briqt.moke.terminal.TmuxUnknownReason
import com.briqt.moke.terminal.TmuxPhase
import com.briqt.moke.terminal.core
import com.briqt.moke.terminal.selection
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/** Main-thread, sheet-local feedback follows only the explicit request, never the background read flag. */
internal class TmuxRefreshFeedback(private val scope: CoroutineScope) {
    private val _refreshing = MutableStateFlow(false)
    val refreshing: StateFlow<Boolean> = _refreshing.asStateFlow()
    private var waiter: Job? = null
    private var disposed = false

    fun refresh(request: () -> Job) {
        if (disposed || _refreshing.value) return
        _refreshing.value = true
        waiter = scope.launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                ensureActive()
                // A fast or coalesced request can already be complete. Do not await a future read.
                request().join()
            } finally {
                _refreshing.value = false
            }
        }
    }

    fun dispose() {
        disposed = true
        // The view-model request keeps its existing lifetime; only this sheet's waiter is cancelled.
        waiter?.cancel()
    }
}

/** Only an acknowledged success may close a choice/editor; cancellation is not a failed reply. */
internal suspend fun completeTmuxUiAction(
    action: suspend () -> Boolean,
    onSuccess: () -> Unit,
    onFailure: () -> Unit,
) {
    val succeeded = try {
        action()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        false
    }
    if (succeeded) onSuccess() else onFailure()
}

internal fun tmuxTargetLabel(protocol: String, username: String, host: String, port: Int, viaJump: String = ""): String = buildString {
    append(protocol)
    append(" · ")
    if (username.isNotBlank()) { append(username); append('@') }
    val address = if (':' in host && !host.startsWith('[')) "[$host]" else host
    append(address)
    val defaultPort = if (protocol == "Telnet") 23 else 22
    if (port != defaultPort) { append(':'); append(port) }
    if (viaJump.isNotBlank()) { append(" · "); append(viaJump) }
}

/** Presentation decisions use witnessed identities, never a title or remembered name. */
internal fun isCurrentTmuxRow(state: TmuxUiState, row: TmuxSession): Boolean =
    tmuxIsCurrentRow(state.core(), row.core())

/** Saved remote-session memory for the host-connect picker. */
internal data class LastOpenedRemote(
    val sessionName: String,
    val targetStamp: String,
    val currentTargetStamp: String,
)

/** One entry in the remote-session list after optional picker ordering. */
internal data class PickerRemoteRow(
    val session: TmuxSession,
    val place: RemotePlace,
    val lastOpened: Boolean,
)

/**
 * Orders remote sessions for the host-connect picker: when the remembered session still belongs to
 * the current connection target and is not already open on this device, it moves to the front with
 * a label. Everything else keeps tmux's order.
 */
internal fun orderPickerRemoteSessions(
    sessions: List<TmuxSession>,
    savedName: String,
    savedTargetStamp: String,
    currentTargetStamp: String,
    targetChanged: Boolean = false,
    place: (TmuxSession) -> RemotePlace = { RemotePlace() },
): List<PickerRemoteRow> {
    val remembered = savedName.takeIf {
        !targetChanged &&
            it.isNotBlank() &&
            savedTargetStamp.isNotBlank() &&
            savedTargetStamp == currentTargetStamp
    }
    val rows = sessions.map { session ->
        val p = place(session)
        PickerRemoteRow(
            session = session,
            place = p,
            lastOpened = remembered != null && !p.here && session.name == remembered,
        )
    }
    val promoted = rows.indexOfFirst { it.lastOpened }
    if (promoted <= 0) return rows
    return buildList(rows.size) {
        add(rows[promoted])
        rows.forEachIndexed { index, row -> if (index != promoted) add(row) }
    }
}

/** The current binding, only while the verified snapshot lists exactly that session object. */
internal fun currentTmuxSelection(state: TmuxUiState): TmuxSelection? =
    tmuxCurrentSelection(state.core())?.selection()

/** A known unsupported backend or missing lifetime carrier cannot recover through refresh. */
internal fun canRefreshTmuxObservation(state: TmuxUiState): Boolean =
    state.phase != TmuxPhase.ERROR || when ((state.presence as? TmuxPresence.Unknown)?.reason) {
        TmuxUnknownReason.UNSUPPORTED, TmuxUnknownReason.RECONNECT_REQUIRED -> false
        else -> true
    }

/** This requests observation, not proof that a tmux client exists. */
internal fun observesCurrentTmux(useMosh: Boolean, persistenceTmux: Boolean, intent: TmuxIntent): Boolean =
    useMosh || persistenceTmux || intent != TmuxIntent.None

/** Whether a session has to do with tmux: its host is set to use it, or it is seen to be in there right now. */
internal fun usesTmux(persistence: SessionPersistence, state: TmuxUiState): Boolean =
    persistence == SessionPersistence.TMUX || state.currentBinding != null

/** Captured when a close request is made; live refreshes must not retarget its destructive action. */
internal data class SessionCloseTarget(
    val title: String,
    val targetLabel: String,
    val selection: TmuxSelection?,
    val otherClients: Int,
    val unknown: Boolean,
    val autoEnd: Boolean = false,
)

internal fun freezeSessionCloseTarget(
    state: TmuxUiState,
    title: String,
    targetLabel: String,
    observeCurrent: Boolean = true,
    autoEnd: Boolean = false,
): SessionCloseTarget {
    val decision = sessionCloseTarget(state.core(), observeCurrent)
    return SessionCloseTarget(title, targetLabel, decision.selection?.selection(), decision.otherClients, decision.unknown, autoEnd)
}

internal fun sessionCloseAction(
    state: TmuxUiState,
    confirmClose: Boolean,
    remoteClose: RemoteCloseAction = RemoteCloseAction.ASK,
    observeCurrent: Boolean = true,
    alive: Boolean = true,
): SessionCloseAction = coreSessionCloseAction(state.core(), confirmClose, remoteClose.core(), observeCurrent, alive)

internal fun sessionClosePresentationState(
    state: TmuxUiState,
    target: SessionCloseTarget,
    observeCurrent: Boolean = true,
): TmuxUiState = if (sessionCloseHidesMessage(state.core(), target.selection != null, target.unknown, observeCurrent)) {
    state.copy(message = null)
} else state

internal enum class TerminalEndNotice { REMOTE_ENDED, TARGET_CHANGED, LEFT_TMUX, CONNECTION_FAILED, DISCONNECTED, CONNECTION_ENDED }

internal fun terminalEndNotice(state: TmuxUiState, alive: Boolean, connectFailed: Boolean, disconnected: Boolean = false): TerminalEndNotice? = when {
    state.targetChanged -> TerminalEndNotice.TARGET_CHANGED
    state.restoreMissing || (state.presence as? TmuxPresence.Ended)?.remoteEnded == true -> TerminalEndNotice.REMOTE_ENDED
    !alive && connectFailed -> TerminalEndNotice.CONNECTION_FAILED
    !alive && disconnected -> TerminalEndNotice.DISCONNECTED
    state.presence is TmuxPresence.Ended -> if (state.presence.lastBinding != null || state.lastBinding != null) {
        TerminalEndNotice.LEFT_TMUX
    } else TerminalEndNotice.CONNECTION_ENDED
    alive -> null
    else -> TerminalEndNotice.CONNECTION_ENDED
}

internal fun shouldRevealTerminalAfterTmuxAction(success: Boolean, state: TmuxUiState): Boolean =
    success && (state.presence is TmuxPresence.Ended || state.restoreMissing)

internal fun canReconnectFromNotice(notice: TerminalEndNotice): Boolean =
    notice != TerminalEndNotice.REMOTE_ENDED && notice != TerminalEndNotice.TARGET_CHANGED

/** Shared by every explicit create entry; a fresh permit never authorizes changing an old binding. */
internal fun canCreateTmuxFromEndNotice(state: TmuxUiState): Boolean =
    !state.busy && !state.targetChanged && (state.canCreate ||
        ((state.restoreMissing || state.presence is TmuxPresence.Ended) && state.canStartNewConnection))

/** A visit can overlap another screen showing the same connection. */
@Composable
internal fun TmuxVisibility(session: TermSession, panel: Boolean = false, unknown: Boolean = false) {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val interest by rememberUpdatedState(panel to unknown)
    LaunchedEffect(session, lifecycle) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            val owner = Any()
            try {
                snapshotFlow { interest }.collect { (open, pending) ->
                    session.tmux.visibility(owner, true, open, pending)
                }
            } finally {
                session.tmux.visibility(owner, false)
            }
        }
    }
}
