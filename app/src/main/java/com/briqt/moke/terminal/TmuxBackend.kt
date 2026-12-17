package com.briqt.moke.terminal

import kotlinx.coroutines.flow.StateFlow

/** One owner for the lifetime of the session manager. */
internal interface TmuxBackend {
    fun bind(session: TermSession, ticket: Long): SessionTmux
    fun beforePublish(ts: TermSession) {}
    fun registered(ts: TermSession)
    fun orderChanged(ids: List<String>) {}
    fun ready(session: TermSession, observe: Boolean)
    fun close(session: TermSession)
    fun invalidateNetwork(id: String)
    suspend fun issue(hostId: String): Long

    suspend fun refresh(ts: TermSession)
    suspend fun rename(ts: TermSession, selection: TmuxSelection, name: String): Boolean
    suspend fun detach(ts: TermSession, selection: TmuxSelection): Boolean
    suspend fun kill(ts: TermSession, selection: TmuxSelection): Boolean
    suspend fun endCurrent(ts: TermSession, selection: TmuxSelection): Boolean
    suspend fun select(source: TermSession, target: TmuxSelection, detachOthers: Boolean): String?
    suspend fun create(source: TermSession, name: String): String?
}

/** Connection-local consumers never receive a mutable state or a coordinator. */
internal interface SessionTmux {
    val state: StateFlow<TmuxUiState>
    val negotiatedTerm: StateFlow<String?>
    val managesPolling: Boolean get() = false
    fun visibility(owner: Any, visible: Boolean, panel: Boolean = false, unknown: Boolean = false) {}
    fun dataEnded()
    fun reconnectIntent(): TmuxIntent
    suspend fun refresh(): TmuxUiState
    suspend fun freshPane(): TmuxPaneSnapshot?
}
