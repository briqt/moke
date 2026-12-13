package com.briqt.moke.terminal

import com.briqt.moke.core.uniffi.SessionTmuxPresence
import com.briqt.moke.core.uniffi.SessionTmuxState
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
internal fun TmuxSession.core() = TmuxWireSession(id, name, windows, clients, created)
internal fun TmuxWireSession.session() = TmuxSession(id, name, windows, clients, created)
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
)
