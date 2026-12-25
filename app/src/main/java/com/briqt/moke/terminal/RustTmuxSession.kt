package com.briqt.moke.terminal

import android.content.Context
import com.briqt.moke.core.uniffi.TmuxAction
import com.briqt.moke.core.uniffi.TmuxCapability
import com.briqt.moke.core.uniffi.TmuxInput
import com.briqt.moke.core.uniffi.TmuxOutcome
import com.briqt.moke.core.uniffi.TmuxReady
import com.briqt.moke.core.uniffi.TmuxRegistration
import com.briqt.moke.core.uniffi.TmuxView
import com.briqt.moke.data.SessionPersistence
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

/** A read-only projection for one terminal. */
internal class RustTmuxSession(
    val session: TermSession,
    private val ticket: Long,
    private val commands: TmuxCommands,
    private val context: Context,
) {
    val key = session.scopeKey.core()
    val supported = !session.host.isTelnet && session.transport !is RefusedTransport
    private val view = MutableStateFlow(TmuxUiState())
    private val settled = MutableStateFlow(TmuxUiState())
    /** Changes with every read. Whatever is chosen or anchored needs to know which one it goes by. */
    val state = view.asStateFlow()
    /** Follows [state], but changes only with what was found. For what is always on show. */
    val shown = settled.asStateFlow()
    /** When the list was last read, to tell which of several connections to a host knows best. */
    @Volatile var readAt = 0L
        private set
    private fun update(next: TmuxUiState) {
        if (next.snapshot?.generation != view.value.snapshot?.generation) readAt = System.nanoTime()
        view.value = next
        settled.value = next.settled()
    }
    @Volatile var tracker: Job? = null
    @Volatile var refusal: String? = null

    fun registration() = TmuxRegistration(
        key, session.host.id, session.network?.id, session.tmuxIntent.core(), null, ticket.toULong(),
        supported && session.host.persistence == SessionPersistence.TMUX,
        supported && session.usesMosh, session.sshInsteadOfMosh,
    )

    fun ready() {
        val transport = session.transport as? TmuxConnection
        val capability = when (transport?.tmuxObserverCapability) {
            TmuxObserverCapability.Supported -> TmuxCapability.SUPPORTED
            TmuxObserverCapability.Unsupported -> TmuxCapability.UNSUPPORTED
            TmuxObserverCapability.Failure -> TmuxCapability.FAILURE
            null -> null
        }
        commands.post(TmuxInput.Ready(key, TmuxReady(transport?.tmuxNonce, transport?.tmuxOwnerRequired == true, capability)))
    }

    fun publish(value: TmuxView) {
        update(value.ui(context, refusal))
    }

    fun dataEnded() {
        if (session.isClosedByUser) return
        if (session.transport is RefusedTransport) {
            update(state.value.copy(phase = TmuxPhase.ERROR, presence = TmuxPresence.Ended()))
        } else if (supported && !session.tmuxReportedByKernel) {
            commands.post(TmuxInput.Eof(key))
        }
    }

    suspend fun reconnectIntent(): TmuxIntent =
        commands.reconnectIntent(key)?.intent() ?: TmuxIntent.None

    suspend fun refresh(): TmuxUiState {
        if (!supported) return state.value
        val result = commands.request(key, TmuxAction.Refresh) as? TmuxOutcome.Refreshed
        return (result?.state ?: commands.snapshot(key))?.ui(context, refusal) ?: state.value
    }

    suspend fun freshPane(): TmuxPaneSnapshot? {
        if (!supported) return null
        return (commands.request(key, TmuxAction.FreshPane) as? TmuxOutcome.Pane)?.sample?.sample()
    }

    // Each visible composition owns a separate lease, including during overlap
    // between the session list and a terminal, or between two activity visits.
    private data class Interest(val panel: Boolean, val unknown: Boolean)
    private val visible = mutableMapOf<Any, Interest>()

    fun visibility(owner: Any, visible: Boolean, panel: Boolean = false, unknown: Boolean = false) {
        if (!supported || session.isClosedByUser) return
        if (visible) this.visible[owner] = Interest(panel, unknown) else this.visible.remove(owner)
        val all = this.visible.values
        commands.post(TmuxInput.Visibility(key, all.isNotEmpty(), all.any { it.panel }, all.any { it.unknown }))
    }
}
