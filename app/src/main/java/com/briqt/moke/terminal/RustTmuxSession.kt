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
import kotlinx.coroutines.flow.update

/** A read-only projection for one terminal. */
internal class RustTmuxSession(
    val session: TermSession,
    private val ticket: Long,
    private val serial: TmuxSerial,
    private val context: Context,
) : SessionTmux {
    val key = session.scopeKey.core()
    val supported = !session.host.isTelnet && session.transport !is RefusedTransport
    private val view = MutableStateFlow(TmuxUiState())
    override val state = view.asStateFlow()
    private val term = MutableStateFlow<String?>(null)
    override val negotiatedTerm = term.asStateFlow()
    override val managesPolling = true
    @Volatile var tracker: Job? = null
    @Volatile var refusal: String? = null

    // Only the main thread creates or disposes a recovery observer.
    var recoveryObserver: TermSession? = null
        private set

    fun recoveryRoute(matches: Boolean) {
        view.update { it.copy(canStartNewConnection = matches) }
    }

    fun recovery(observer: TermSession?, message: String? = null) {
        recoveryObserver = observer
        view.update { it.copy(busy = observer != null, message = message) }
    }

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
        serial.post(TmuxInput.Ready(key, TmuxReady(transport?.tmuxNonce, transport?.tmuxOwnerRequired == true, capability)))
    }

    fun publish(value: TmuxView) {
        view.value = value.ui(context, refusal)
        term.value = value.snapshot?.observation?.term
    }

    override fun dataEnded() {
        if (session.isClosedByUser) return
        if (session.transport is RefusedTransport) {
            view.update { it.copy(phase = TmuxPhase.ERROR, presence = TmuxPresence.Ended()) }
        } else {
            serial.post(TmuxInput.Eof(key))
        }
    }

    override fun reconnectIntent(): TmuxIntent =
        serial.reconnectIntent(key)?.intent() ?: session.tmuxIntent.forReconnect(state.value.lastBinding)

    override suspend fun refresh(): TmuxUiState {
        if (!supported) return state.value
        val result = serial.request(key, TmuxAction.Refresh) as? TmuxOutcome.Refreshed
        return (result?.state ?: serial.snapshot(key))?.ui(context, refusal) ?: state.value
    }

    override suspend fun freshPane(): TmuxPaneSnapshot? {
        if (!supported) return null
        return (serial.request(key, TmuxAction.FreshPane) as? TmuxOutcome.Pane)?.sample?.sample()
    }

    // Each visible composition owns a separate lease, including during overlap
    // between the session list and a terminal, or between two activity visits.
    private data class Interest(val panel: Boolean, val unknown: Boolean)
    private val visible = mutableMapOf<Any, Interest>()

    override fun visibility(owner: Any, visible: Boolean, panel: Boolean, unknown: Boolean) {
        if (!supported || session.isClosedByUser) return
        if (visible) this.visible[owner] = Interest(panel, unknown) else this.visible.remove(owner)
        val all = this.visible.values
        serial.post(TmuxInput.Visibility(key, all.isNotEmpty(), all.any { it.panel }, all.any { it.unknown }))
    }
}
