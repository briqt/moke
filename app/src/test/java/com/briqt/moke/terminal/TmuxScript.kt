package com.briqt.moke.terminal

import com.briqt.moke.core.uniffi.tmuxParseObservation
import com.briqt.moke.core.uniffi.tmuxParseOperation
import com.briqt.moke.core.uniffi.tmuxParsePaneCwd
import com.briqt.moke.core.uniffi.tmuxPlanCreate
import com.briqt.moke.core.uniffi.tmuxPlanDetach
import com.briqt.moke.core.uniffi.tmuxPlanGuardPeer
import com.briqt.moke.core.uniffi.tmuxPlanKill
import com.briqt.moke.core.uniffi.tmuxPlanObserve
import com.briqt.moke.core.uniffi.tmuxPlanPaneCwd
import com.briqt.moke.core.uniffi.tmuxPlanRename
import com.briqt.moke.core.uniffi.tmuxPlanScrollSetup

/** Load the same embedded shell fragments for isolated interpreter tests. */
internal fun tmuxScript(name: String): String =
    requireNotNull(TmuxRemote::class.java.getResourceAsStream("/$name")).bufferedReader().use { it.readText() }

internal enum class TmuxOperationCode { OK, STALE, EXISTS, FAILED, UNKNOWN }

internal data class TmuxOperationResult(
    val code: TmuxOperationCode,
    val output: String = "",
    val created: TmuxSessionRef? = null,
) {
    val ok: Boolean get() = code == TmuxOperationCode.OK
}

internal fun TmuxRemote.observe(
    requestId: String,
    ownerNonce: String?,
    requireOwner: Boolean,
    socketPath: String? = null,
    previousServer: TmuxServerId? = null,
): String = requireNotNull(tmuxPlanObserve(requestId, ownerNonce, requireOwner, socketPath, previousServer?.core()))

internal fun TmuxRemote.guardPeer(ownerNonce: String?, requireOwner: Boolean, peerBootId: String?, command: String): String =
    requireNotNull(tmuxPlanGuardPeer(ownerNonce, requireOwner, peerBootId, command))

internal fun TmuxRemote.create(name: String, socketPath: String? = null): String = requireNotNull(tmuxPlanCreate(name, socketPath))

internal fun TmuxRemote.rename(target: TmuxSessionRef, name: String): String = requireNotNull(tmuxPlanRename(target.core(), name))
internal fun TmuxRemote.detach(target: TmuxSessionRef): String = requireNotNull(tmuxPlanDetach(target.core()))
internal fun TmuxRemote.kill(target: TmuxSessionRef): String = requireNotNull(tmuxPlanKill(target.core()))
internal fun TmuxRemote.scrollSetup(target: TmuxSessionRef): String = requireNotNull(tmuxPlanScrollSetup(target.core()))

internal fun TmuxRemote.paneCwd(target: TmuxSessionRef, expectedClient: TmuxClientId): String =
    requireNotNull(tmuxPlanPaneCwd(target.core(), expectedClient.core()))

internal fun TmuxRemote.parsePaneCwd(output: String): String? = tmuxParsePaneCwd(output)

/** Frames are parsed whole in the core; `null` means the reply proves nothing. */
internal fun TmuxRemote.parseObservation(output: String, requestId: String): TmuxObservation? =
    tmuxParseObservation(output, requestId)?.observation()

internal fun TmuxRemote.parseOperation(output: String): TmuxOperationResult? =
    tmuxParseOperation(output)?.let { r ->
        TmuxOperationResult(TmuxOperationCode.valueOf(r.code.name), r.output,
            r.created?.let { created -> created.session().ref(requireNotNull(r.server).id()) })
    }
