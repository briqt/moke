package com.briqt.moke.terminal

internal fun runTmuxCommand(exec: SshExec, command: String): SshExecOutcome =
    exec.open().use { it.run(command, timeoutSeconds = 10) }

/** No PTY, no retry, and no success from partial output, nonzero status or a missing close. */
internal fun SshExecOutcome.tmuxOutput(): String? = when (this) {
    SshExecOutcome.StillOpen -> null
    is SshExecOutcome.Closed -> stdout.takeIf { exitStatus == 0 }
}

internal fun execTmuxChannel(exec: SshExec, command: String): String? =
    runTmuxCommand(exec, command).tmuxOutput()
