package com.briqt.moke.terminal

import com.briqt.moke.core.uniffi.tmuxParseObservation
import com.briqt.moke.core.uniffi.tmuxParseOperation
import com.briqt.moke.core.uniffi.tmuxParsePaneCwd
import com.briqt.moke.core.uniffi.tmuxParseShellCwd
import com.briqt.moke.core.uniffi.tmuxPlanCapability
import com.briqt.moke.core.uniffi.tmuxPlanCreate
import com.briqt.moke.core.uniffi.tmuxPlanDetach
import com.briqt.moke.core.uniffi.tmuxPlanGuardPeer
import com.briqt.moke.core.uniffi.tmuxPlanKill
import com.briqt.moke.core.uniffi.tmuxPlanLaunch
import com.briqt.moke.core.uniffi.tmuxPlanObserve
import com.briqt.moke.core.uniffi.tmuxPlanOpen
import com.briqt.moke.core.uniffi.tmuxPlanPaneCwd
import com.briqt.moke.core.uniffi.tmuxPlanRename
import com.briqt.moke.core.uniffi.tmuxPlanRestore
import com.briqt.moke.core.uniffi.tmuxPlanScrollSetup
import com.briqt.moke.core.uniffi.tmuxPlanShellCwd

/** Convert the core's rejected plans to the existing invalid-argument contract. */
object TmuxRemote {
    fun capabilityCommand(): String = tmuxPlanCapability()

    fun launch(nonce: String, originalCommand: String?): String =
        requireNotNull(tmuxPlanLaunch(nonce, originalCommand))

    fun observe(
        requestId: String,
        ownerNonce: String?,
        requireOwner: Boolean,
        socketPath: String? = null,
        previousServer: TmuxServerId? = null,
    ): String = requireNotNull(tmuxPlanObserve(requestId, ownerNonce, requireOwner, socketPath, previousServer?.core()))

    fun guardPeer(ownerNonce: String?, requireOwner: Boolean, peerBootId: String?, command: String): String =
        requireNotNull(tmuxPlanGuardPeer(ownerNonce, requireOwner, peerBootId, command))

    fun create(name: String, socketPath: String? = null): String = requireNotNull(tmuxPlanCreate(name, socketPath))

    fun rename(target: TmuxSessionRef, name: String): String = requireNotNull(tmuxPlanRename(target.core(), name))
    fun detach(target: TmuxSessionRef): String = requireNotNull(tmuxPlanDetach(target.core()))
    fun kill(target: TmuxSessionRef): String = requireNotNull(tmuxPlanKill(target.core()))
    fun scrollSetup(target: TmuxSessionRef): String = requireNotNull(tmuxPlanScrollSetup(target.core()))

    fun paneCwd(target: TmuxSessionRef, expectedClient: TmuxClientId): String =
        requireNotNull(tmuxPlanPaneCwd(target.core(), expectedClient.core()))

    fun shellCwd(nonce: String): String = requireNotNull(tmuxPlanShellCwd(nonce))

    fun open(target: TmuxSessionRef, takeOver: Boolean = false, term: String? = null, clipboardOverride: Boolean = false): String =
        requireNotNull(tmuxPlanOpen(target.core(), takeOver, term, clipboardOverride))

    fun restore(name: String, term: String? = null, socketPath: String? = null, clipboardOverride: Boolean = false): String =
        requireNotNull(tmuxPlanRestore(name, term, socketPath, clipboardOverride))

    fun parsePaneCwd(output: String): String? = tmuxParsePaneCwd(output)

    fun parseShellCwd(output: String, expectedNonce: String, expectedOwner: TmuxOwnerProof? = null): String? =
        tmuxParseShellCwd(output, expectedNonce, expectedOwner?.core())

    /** Frames are parsed whole in the core; `null` means the reply proves nothing. */
    fun parseObservation(output: String, requestId: String): TmuxObservation? =
        tmuxParseObservation(output, requestId)?.observation()

    fun parseOperation(output: String): TmuxOperationResult? =
        tmuxParseOperation(output)?.let { r ->
            TmuxOperationResult(TmuxOperationCode.valueOf(r.code.name), r.output,
                r.created?.let { created -> created.session().ref(requireNotNull(r.server).id()) })
        }
}
