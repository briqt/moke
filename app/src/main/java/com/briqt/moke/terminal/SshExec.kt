package com.briqt.moke.terminal

/**
 * Bounded, non-PTY, single-shot remote command channel on an authenticated connection.
 * One channel runs at most one command and is released by [close]. Nothing here retries:
 * a failed or timed-out run does not prove the command did not execute remotely.
 */
internal interface SshExecChannel : AutoCloseable {
    /** Starts [command], waits up to [timeoutSeconds] for the channel to close, then reads bounded output. */
    fun run(command: String, timeoutSeconds: Long, readStderr: Boolean = false): SshExecOutcome
}

/** Opens one [SshExecChannel]; each call opens a fresh channel. */
internal fun interface SshExec {
    fun open(): SshExecChannel
}

internal sealed interface SshExecOutcome {
    /** Still open when the wait ended. Output is not read and nothing counts as success. */
    data object StillOpen : SshExecOutcome

    /**
     * Closed within the wait. [exitStatus] is null when the server reported none. [stdout] and [stderr]
     * are null when they exceed [SSH_EXEC_OUTPUT_LIMIT] bytes or are not strict UTF-8; [stderr] is also
     * null when it was not requested.
     */
    data class Closed(val exitStatus: Int?, val stdout: String?, val stderr: String?) : SshExecOutcome
}

internal const val SSH_EXEC_OUTPUT_LIMIT = 262_144
