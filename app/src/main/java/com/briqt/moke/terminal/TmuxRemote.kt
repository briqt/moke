package com.briqt.moke.terminal

import com.briqt.moke.core.uniffi.tmuxParseShellCwd
import com.briqt.moke.core.uniffi.tmuxPlanCapability
import com.briqt.moke.core.uniffi.tmuxPlanLaunch
import com.briqt.moke.core.uniffi.tmuxPlanOpen
import com.briqt.moke.core.uniffi.tmuxPlanRestore
import com.briqt.moke.core.uniffi.tmuxPlanShellCwd

/** Convert the core's rejected plans to the existing invalid-argument contract. */
object TmuxRemote {
    fun capabilityCommand(): String = tmuxPlanCapability()

    fun launch(nonce: String, originalCommand: String?): String =
        requireNotNull(tmuxPlanLaunch(nonce, originalCommand))

    fun shellCwd(nonce: String): String = requireNotNull(tmuxPlanShellCwd(nonce))

    fun open(target: TmuxSessionRef, takeOver: Boolean = false, term: String? = null, clipboardOverride: Boolean = false): String =
        requireNotNull(tmuxPlanOpen(target.core(), takeOver, term, clipboardOverride))

    fun restore(name: String, term: String? = null, socketPath: String? = null, clipboardOverride: Boolean = false): String =
        requireNotNull(tmuxPlanRestore(name, term, socketPath, clipboardOverride))

    fun parseShellCwd(output: String, expectedNonce: String, expectedOwner: TmuxOwnerProof? = null): String? =
        tmuxParseShellCwd(output, expectedNonce, expectedOwner?.core())
}
