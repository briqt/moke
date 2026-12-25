package com.briqt.moke.terminal

import android.content.Context
import com.briqt.moke.R
import com.briqt.moke.localized
import com.briqt.moke.core.uniffi.TmuxPaneSample
import com.briqt.moke.core.uniffi.TmuxView
import com.briqt.moke.core.uniffi.TmuxProblem
import com.briqt.moke.core.uniffi.RemoteCloseAction as CoreRemoteCloseAction
import com.briqt.moke.core.uniffi.SessionTmuxPresence
import com.briqt.moke.core.uniffi.SessionTmuxState
import com.briqt.moke.data.RemoteCloseAction
import com.briqt.moke.core.uniffi.TmuxWireClient
import com.briqt.moke.core.uniffi.TmuxWireClientId
import com.briqt.moke.core.uniffi.TmuxWireKind
import com.briqt.moke.core.uniffi.TmuxWireObservation
import com.briqt.moke.core.uniffi.TmuxWireOwner
import com.briqt.moke.core.uniffi.TmuxWirePane
import com.briqt.moke.core.uniffi.TmuxWireServer
import com.briqt.moke.core.uniffi.TmuxWireSession
import com.briqt.moke.core.uniffi.TmuxBinding as CoreBinding
import com.briqt.moke.core.uniffi.TmuxIntent as CoreIntent
import com.briqt.moke.core.uniffi.TmuxScope as CoreScope
import com.briqt.moke.core.uniffi.TmuxSelection as CoreSelection
import com.briqt.moke.core.uniffi.TmuxSessionRef as CoreSessionRef
import com.briqt.moke.core.uniffi.TmuxSnapshot as CoreSnapshot

// type: mapping between the app's tmux identity values and the core's records

internal fun TmuxServerId.core() = TmuxWireServer(pid, started, socketPath, bootId, startedTicks, socketDevice, socketInode)
internal fun TmuxWireServer.id() = TmuxServerId(pid, started, socketPath, bootId, startedTicks, socketDevice, socketInode)
internal fun TmuxSession.core() = TmuxWireSession(id, name, windows, clients, created, doing)
internal fun TmuxWireSession.session() = TmuxSession(id, name, windows, clients, created, doing)
internal fun TmuxOwnerProof.core() = TmuxWireOwner(nonce, pid, uid, startedTicks, tty)
internal fun TmuxWireOwner.proof() = TmuxOwnerProof(nonce, pid, uid, startedTicks, tty)
internal fun TmuxClientId.core() = TmuxWireClientId(pid, created, tty)
internal fun TmuxWireClientId.clientId() = TmuxClientId(pid, created, tty)
internal fun TmuxPane.core() = TmuxWirePane(id, title, path, command, inMode, windowPanes.coerceAtLeast(0).toUInt())
internal fun TmuxWirePane.pane() = TmuxPane(id, title, path, command, inMode, windowPanes.coerceAtMost(Int.MAX_VALUE.toUInt()).toInt())
internal fun TmuxClient.core() = TmuxWireClient(identity.core(), sessionId, sessionCreated, pane?.core())
internal fun TmuxWireClient.client() = TmuxClient(identity.clientId(), sessionId, sessionCreated, pane?.pane())

internal fun TmuxObservation.core() = TmuxWireObservation(
    TmuxWireKind.valueOf(kind.name), owner?.core(), server?.core(), sessions.map { it.core() },
    clients.map { it.core() }, term, error, peerBootId, defaultSocketPath,
)

internal fun TmuxWireObservation.observation() = TmuxObservation(
    TmuxProbeKind.valueOf(kind.name), owner?.proof(), server?.id(), sessions.map { it.session() },
    clients.map { it.client() }, term, error, peerBootId, defaultSocketPath,
)

internal fun TmuxScope.core() = CoreScope(targetStamp, connectionId, networkEpoch)
internal fun TmuxSessionRef.core() = CoreSessionRef(server.core(), id, created, name)
internal fun CoreSessionRef.ref() = TmuxSessionRef(server.id(), id, created, name)
internal fun TmuxBinding.core() = CoreBinding(scope.core(), owner.core(), client.core(), session.core())
internal fun TmuxSnapshot.core() = CoreSnapshot(scope.core(), generation, observation.core(), verified)
internal fun TmuxSelection.core() = CoreSelection(scope.core(), generation, session.core(), expectedClient?.core())
internal fun TmuxIntent.core(): CoreIntent = when (this) {
    TmuxIntent.None -> CoreIntent.None
    is TmuxIntent.Restore -> CoreIntent.Restore(name, socketPath)
    is TmuxIntent.Open -> CoreIntent.Open(target.core(), takeOver)
}
internal fun CoreScope.scope() = TmuxScope(targetStamp, connectionId, networkEpoch)
internal fun CoreSelection.selection() = TmuxSelection(scope.scope(), generation, session.ref(), expectedClient?.clientId())

internal fun TmuxPresence.core(): SessionTmuxPresence = when (this) {
    TmuxPresence.Pending -> SessionTmuxPresence.Pending
    is TmuxPresence.Shell -> SessionTmuxPresence.Shell
    is TmuxPresence.Attached -> SessionTmuxPresence.Attached(binding.core())
    is TmuxPresence.Unknown -> SessionTmuxPresence.Unknown
    is TmuxPresence.Ended -> SessionTmuxPresence.Ended(lastBinding?.core(), remoteEnded)
}

/** Only the fields title and close decisions read; messages and busy flags stay in the app. */
internal fun TmuxUiState.core() = SessionTmuxState(
    snapshot?.core(), presence.core(), lastBinding?.core(), sessions.map { it.core() }, restoreMissing, targetChanged,
    notInstalled = presence == TmuxPresence.Unknown(TmuxUnknownReason.NOT_INSTALLED),
    canManage = canManage,
)

internal fun RemoteCloseAction.core(): CoreRemoteCloseAction = when (this) {
    RemoteCloseAction.ASK -> CoreRemoteCloseAction.ASK
    RemoteCloseAction.DISCONNECT -> CoreRemoteCloseAction.DISCONNECT
    RemoteCloseAction.END -> CoreRemoteCloseAction.END
}

internal fun CoreBinding.binding() = TmuxBinding(scope.scope(), owner.proof(), client.clientId(), session.ref())
internal fun TmuxPaneSample.sample() = TmuxPaneSnapshot(binding.binding(), generation, pane.pane())
internal fun CoreIntent.intent(): TmuxIntent = when (this) {
    CoreIntent.None -> TmuxIntent.None
    is CoreIntent.Open -> TmuxIntent.Open(target.ref(), takeOver)
    is CoreIntent.Restore -> TmuxIntent.Restore(name, socketPath)
}

internal fun TmuxView.ui(context: Context, refusal: String? = null): TmuxUiState {
    val frame = snapshot?.let { TmuxSnapshot(it.scope.scope(), it.generation, it.observation.observation(), it.verified) }
    val presence = when (val status = presence) {
        SessionTmuxPresence.Pending -> TmuxPresence.Pending
        SessionTmuxPresence.Shell -> TmuxPresence.Shell(requireNotNull(frame?.observation?.owner))
        SessionTmuxPresence.Unknown -> TmuxPresence.Unknown(
            reason?.let { TmuxUnknownReason.valueOf(it.name) } ?: TmuxUnknownReason.UNAVAILABLE,
        )
        is SessionTmuxPresence.Attached -> TmuxPresence.Attached(status.binding.binding())
        is SessionTmuxPresence.Ended -> TmuxPresence.Ended(status.lastBinding?.binding(), status.remoteEnded)
    }
    val message = when (val code = problem) {
        null -> null
        TmuxProblem.TARGET_CHANGED -> refusal ?: context.tmuxProblemText(code)
        else -> context.tmuxProblemText(code)
    }
    return TmuxUiState(
        phase = TmuxPhase.valueOf(phase.name), sessions = frame?.observation?.sessions.orEmpty(),
        busy = busy, refreshing = refreshing, message = message, snapshot = frame, presence = presence,
        lastBinding = lastBinding?.binding(), restoreMissing = restoreMissing,
        targetChanged = targetChanged, canStartNewConnection = canOpen,
        currentPane = pane?.sample(), canManage = canManage, canCreate = canCreate,
    )
}

private fun Context.tmuxProblemText(problem: TmuxProblem): String = localized(when (problem) {
    TmuxProblem.REMEMBER_UNREADABLE -> R.string.store_failure_unreadable
    TmuxProblem.REMEMBER_ENCRYPTION -> R.string.store_failure_encryption
    TmuxProblem.REMEMBER_INVALID -> R.string.store_failure_invalid
    TmuxProblem.REMEMBER_IO -> R.string.store_failure_io
    TmuxProblem.CONNECTION_ENDED -> R.string.tmux_disconnected
    TmuxProblem.PROBE_UNAVAILABLE -> R.string.tmux_control_unavailable
    TmuxProblem.PLATFORM_UNSUPPORTED -> R.string.tmux_detection_unsupported
    TmuxProblem.OWNER_UNAVAILABLE -> R.string.tmux_owner_unavailable
    TmuxProblem.INVALID_RESPONSE -> R.string.tmux_invalid_response
    TmuxProblem.IDENTITY_UNKNOWN -> R.string.tmux_current_unknown
    TmuxProblem.TARGET_CHANGED -> R.string.tmux_target_changed
    TmuxProblem.OBJECT_CHANGED -> R.string.tmux_session_changed
    TmuxProblem.ACTION_FAILED -> R.string.tmux_action_failed
    TmuxProblem.RESULT_UNKNOWN -> R.string.tmux_result_unknown
    TmuxProblem.NAME_EXISTS -> R.string.tmux_name_exists
    TmuxProblem.NOT_INSTALLED -> R.string.tmux_not_installed
    TmuxProblem.OUTDATED -> R.string.tmux_outdated
    TmuxProblem.REMOTE_ENDED -> R.string.tmux_remote_ended
    TmuxProblem.OTHER_SERVER -> R.string.session_other_server
})
