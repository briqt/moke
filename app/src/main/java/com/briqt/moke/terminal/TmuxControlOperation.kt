package com.briqt.moke.terminal

import com.briqt.moke.core.uniffi.TmuxProbeCapability
import com.briqt.moke.core.uniffi.tmuxProbeCapability
import com.briqt.moke.data.ConnectionBinding

/** A mutation owns its SSH connection; closing the data channel cannot discard its reply. */
internal fun execTmuxOwned(
    connector: SshConnector,
    binding: ConnectionBinding,
    command: String,
    dialHost: String? = null,
): String? = connector.connectExec(binding, dialHost = dialHost).use { connected ->
    execTmuxChannel(connected.exec, command)
}

/** No PTY, no retry, and no success from partial output, nonzero status or a missing close. */
internal fun execTmuxChannel(exec: SshExec, command: String): String? = exec.open().use { channel ->
    when (val outcome = channel.run(command, timeoutSeconds = 10)) {
        SshExecOutcome.StillOpen -> null
        is SshExecOutcome.Closed -> outcome.stdout.takeIf { outcome.exitStatus == 0 }
    }
}

internal fun supportsTmuxObserver(exec: SshExec): TmuxObserverCapability = runCatching {
    val output = execTmuxChannel(exec, TmuxRemote.capabilityCommand())
        ?: return@runCatching TmuxObserverCapability.Failure
    parseTmuxObserverCapability(output)
}.getOrDefault(TmuxObserverCapability.Failure)

/** Truncation or conflicting records are Failure, never Unsupported. */
internal fun parseTmuxObserverCapability(output: String): TmuxObserverCapability = when (tmuxProbeCapability(output)) {
    TmuxProbeCapability.SUPPORTED -> TmuxObserverCapability.Supported
    TmuxProbeCapability.UNSUPPORTED -> TmuxObserverCapability.Unsupported
    TmuxProbeCapability.FAILURE -> TmuxObserverCapability.Failure
}

internal data class TmuxStartup(
    val command: String?,
    val nonce: String? = null,
    val capability: TmuxObserverCapability? = null,
)

/** Ordinary SSH, including Windows and host-configured commands, never gets a POSIX wrapper. */
internal fun sshTmuxStartup(
    startupCommand: String?,
    effectiveStartup: String?,
    observerNonce: String?,
    scripts: TmuxScripts?,
    observeDefaultShell: Boolean = false,
    capability: () -> TmuxObserverCapability,
): TmuxStartup = tmuxStartup(
    effectiveStartup, observerNonce.takeIf { observeDefaultShell || !startupCommand.isNullOrBlank() }, scripts, capability,
)

/** Mosh also uses the default-shell carrier. Failure must preserve the original nullable command. */
internal fun tmuxStartup(
    effectiveStartup: String?,
    observerNonce: String?,
    scripts: TmuxScripts?,
    capability: () -> TmuxObserverCapability,
): TmuxStartup {
    if (observerNonce == null || scripts == null) return TmuxStartup(effectiveStartup)
    return runCatching {
        val result = capability()
        if (result == TmuxObserverCapability.Supported)
            TmuxStartup(TmuxRemote.launch(scripts, observerNonce, effectiveStartup), observerNonce, result)
        else TmuxStartup(effectiveStartup, capability = result)
    }.getOrElse { TmuxStartup(effectiveStartup, capability = TmuxObserverCapability.Failure) }
}
