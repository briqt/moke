package com.briqt.moke.terminal

import com.briqt.moke.core.uniffi.tmuxServerWitnessed

/** Configuration scope is not proof of a remote server or a live client. */
data class TmuxScope(
    val targetStamp: String,
    val connectionId: String,
    val networkEpoch: Long = 0L,
)

data class TmuxServerId(
    val pid: Long,
    val started: Long,
    val socketPath: String,
    val bootId: String = "",
    val startedTicks: Long = 0L,
    val socketDevice: Long = 0L,
    val socketInode: Long = 0L,
) {
    // Positive: Linux start ticks. Negative: Darwin epoch microseconds. Never interchangeable.
    val witnessed: Boolean get() = tmuxServerWitnessed(core())
}

data class TmuxSessionRef(
    val server: TmuxServerId,
    val id: String,
    val created: Long,
    val name: String,
)

fun TmuxSession.ref(server: TmuxServerId) = TmuxSessionRef(server, id, created, name)

data class TmuxClientId(val pid: Long, val created: Long, val tty: String)
/**
 * All fields come from one list-clients format evaluation for this actual client. [command] is the pane's
 * foreground program; [inMode] marks a pane showing a mode such as scrollback instead of that program;
 * [windowPanes] counts the panes of the client's current window.
 */
data class TmuxPane(
    val id: String,
    val title: String,
    val path: String?,
    val command: String? = null,
    val inMode: Boolean = false,
    val windowPanes: Int = 0,
) {
    /** Whether the pane shows its shell itself: not a mode, and not another program such as a remote login. */
    val showsShell: Boolean
        get() = !inMode && command?.removePrefix("-")?.substringAfterLast('/') in SHELLS

    /**
     * Whether output on the screen can be taken as written under [path]: the pane is the only one in its
     * window, so everything on the screen is its output, and it shows its shell.
     */
    val vouchesForOutput: Boolean get() = showsShell && windowPanes == 1

    private companion object {
        val SHELLS = setOf(
            "sh", "ash", "bash", "dash", "ksh", "mksh", "oksh", "pdksh", "yash", "zsh", "fish", "csh", "tcsh",
            "nu", "elvish", "xonsh", "pwsh",
        )
    }
}
data class TmuxClient(
    val identity: TmuxClientId,
    val sessionId: String,
    val sessionCreated: Long? = null,
    val pane: TmuxPane? = null,
)

data class TmuxPaneSnapshot(val binding: TmuxBinding, val generation: Long, val pane: TmuxPane)

/** A nonce is checked against a live owner, its birth identity and control TTY. */
data class TmuxOwnerProof(
    val nonce: String,
    val pid: Long,
    val uid: Long,
    val startedTicks: Long,
    val tty: String,
)

internal val tmuxTtyPattern = Regex("(?:/dev/pts/[0-9]+|/dev/ttys[0-9]+)")
internal fun tmuxBirthMatchesTty(birth: Long, tty: String): Boolean =
    tmuxTtyPattern.matches(tty) && when {
        birth > 0 -> tty.startsWith("/dev/pts/")
        birth in -9_007_199_254_740_991L..-1L -> tty.startsWith("/dev/ttys")
        else -> false
    }

/** Unsupported is a known platform limitation; Failure is not evidence of absence. */
sealed interface TmuxObserverCapability {
    data object Supported : TmuxObserverCapability
    data object Unsupported : TmuxObserverCapability
    data object Failure : TmuxObserverCapability
}

enum class TmuxProbeKind { READY, NO_SERVER, NOT_INSTALLED, PENDING, UNKNOWN, ERROR, UNSUPPORTED }

data class TmuxObservation(
    val kind: TmuxProbeKind,
    val owner: TmuxOwnerProof? = null,
    val server: TmuxServerId? = null,
    val sessions: List<TmuxSession> = emptyList(),
    val clients: List<TmuxClient> = emptyList(),
    val term: String? = null,
    val error: String? = null,
    val peerBootId: String? = null,
    val defaultSocketPath: String? = null,
)

data class TmuxSnapshot(
    val scope: TmuxScope,
    val generation: Long,
    val observation: TmuxObservation,
    val verified: Boolean = false,
) {
    fun selection(session: TmuxSession): TmuxSelection? {
        val server = observation.server ?: return null
        if (!verified || !server.witnessed || observation.sessions.none { it.id == session.id && it.created == session.created }) return null
        return TmuxSelection(scope, generation, session.ref(server))
    }
}

data class TmuxSelection(
    val scope: TmuxScope,
    val generation: Long,
    val session: TmuxSessionRef,
    val expectedClient: TmuxClientId? = null,
)

fun TmuxUiState.selectionFor(session: TmuxSession): TmuxSelection? {
    val selected = snapshot?.selection(session) ?: return null
    val current = currentBinding
    return if (current != null && current.session.sameInstance(selected.session)) selected.copy(expectedClient = current.client) else selected
}

fun TmuxSessionRef.sameInstance(other: TmuxSessionRef): Boolean =
    server == other.server && id == other.id && created == other.created

data class TmuxBinding(
    val scope: TmuxScope,
    val owner: TmuxOwnerProof,
    val client: TmuxClientId,
    val session: TmuxSessionRef,
) {
    val server: TmuxServerId get() = session.server
}

sealed interface TmuxPresence {
    data object Pending : TmuxPresence
    data class Shell(val owner: TmuxOwnerProof) : TmuxPresence
    data class Attached(val binding: TmuxBinding) : TmuxPresence
    data class Unknown(val reason: TmuxUnknownReason = TmuxUnknownReason.UNAVAILABLE) : TmuxPresence
    data class Ended(val lastBinding: TmuxBinding? = null, val remoteEnded: Boolean = false) : TmuxPresence
}

enum class TmuxUnknownReason { UNAVAILABLE, UNSUPPORTED, STALE, AMBIGUOUS, TARGET_CHANGED, RECONNECT_REQUIRED }

/** Open and restore never create a replacement for a missing remote session. */
sealed interface TmuxIntent {
    data object None : TmuxIntent
    data class Restore(val name: String, val socketPath: String? = null) : TmuxIntent
    data class Open(val target: TmuxSessionRef, val takeOver: Boolean = false) : TmuxIntent
}

fun TmuxIntent.forReconnect(binding: TmuxBinding?): TmuxIntent = when {
    binding != null -> TmuxIntent.Open(binding.session)
    this is TmuxIntent.Open -> copy(takeOver = false)
    else -> this
}

enum class TmuxOperationCode { OK, STALE, EXISTS, FAILED, UNKNOWN }

data class TmuxOperationResult(
    val code: TmuxOperationCode,
    val output: String = "",
    val created: TmuxSessionRef? = null,
) {
    val ok: Boolean get() = code == TmuxOperationCode.OK
}

/** All commands remain pinned to this transport's authenticated destination. */
interface TmuxConnection {
    val tmuxNonce: String?
    val tmuxOwnerRequired: Boolean
    /** Null means preflight has not completed (or no owner carrier was requested). */
    val tmuxObserverCapability: TmuxObserverCapability? get() = null
    fun execTmuxOperation(command: String): String?
}
