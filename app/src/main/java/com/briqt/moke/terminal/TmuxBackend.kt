package com.briqt.moke.terminal

import android.content.Context
import com.briqt.moke.core.uniffi.TmuxAction
import com.briqt.moke.core.uniffi.TmuxClaimRoute
import com.briqt.moke.core.uniffi.TmuxInput
import com.briqt.moke.core.uniffi.TmuxOutcome
import com.briqt.moke.core.uniffi.TmuxReceipt
import com.briqt.moke.core.uniffi.TmuxRoute
import com.briqt.moke.core.uniffi.TmuxScope as CoreScope
import com.briqt.moke.data.HostStore
import com.briqt.moke.data.KeyStore
import com.briqt.moke.data.NetworkStore
import com.briqt.moke.data.Route
import com.briqt.moke.data.SettingsStore
import com.briqt.moke.data.TmuxTargetStamp
import com.briqt.moke.data.kernel.StoredRoute
import com.briqt.moke.data.resolveRouteSummaries
import com.briqt.moke.data.summaries
import com.briqt.moke.net.refusalText
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.shareIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

internal interface TmuxCommands {
    fun post(input: TmuxInput): Job
    suspend fun fact(input: TmuxInput): TmuxReceipt
    suspend fun request(source: CoreScope, action: TmuxAction, waiterOnly: Boolean = false): TmuxOutcome
    suspend fun snapshot(key: CoreScope): com.briqt.moke.core.uniffi.TmuxView?
    suspend fun reconnectIntent(key: CoreScope): com.briqt.moke.core.uniffi.TmuxIntent?
}

internal abstract class TmuxBackend(
    protected val sessions: SessionManager,
    protected val context: Context,
    hosts: HostStore,
    networks: NetworkStore,
    keys: KeyStore,
    settings: SettingsStore,
) : TmuxCommands {
    protected val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    protected val links = ConcurrentHashMap<CoreScope, RustTmuxSession>()
    private val publication = Mutex()
    private val sharing = SharingStarted.WhileSubscribed(replayExpirationMillis = 0)
    private val configs = combine(hosts.summaries, networks.summaries, keys.summaries, ::Triple)
        .shareIn(scope, sharing, replay = 1)
    private val scroll = settings.tmuxScrollSetup.shareIn(scope, sharing, replay = 1)

    fun bind(session: TermSession, ticket: Long) = RustTmuxSession(session, ticket, this, context)

    fun beforePublish(ts: TermSession) {
        if (!ts.tmux.supported) return
        val link = ts.tmux
        links[link.key] = link
        val registration = post(TmuxInput.Register(link.registration()))
        if (ts.transport is KernelTransport) ts.transport.registration = registration
    }

    fun registered(ts: TermSession) {
        val link = links[ts.scopeKey.core()] ?: return
        if (!link.supported) return
        link.tracker = scope.launch {
            launch {
                // A cached catalog may predate registration. Confirm a changed
                // target against storage before invalidating a live session.
                configs.map { (hosts, networks, keys) ->
                    resolveRouteSummaries(ts.host.id, hosts, networks, keys)
                }.distinctUntilChanged().collect {
                    updateRoute(link)
                }
            }
            scroll.collect { fact(TmuxInput.Request(link.key, TmuxAction.Track(it))) }
        }
    }

    internal suspend fun updateRoute(
        link: RustTmuxSession,
        read: suspend (String, Boolean) -> StoredRoute = sessions::storedRouteOf,
    ): Route.Ok? = withRoute(link, read) { route, _ -> route }

    /** Serialize route notifications with claims, never holding the publication
     * lock across a pending catalog read. Storage commits advance the lineage. */
    protected suspend fun <T> withRoute(
        link: RustTmuxSession,
        read: suspend (String, Boolean) -> StoredRoute = sessions::storedRouteOf,
        afterStale: Boolean = false,
        action: suspend (Route.Ok, TmuxClaimRoute) -> T,
    ): T? {
        val id = link.session.host.id
        fun live() = links[link.key] === link && !link.session.isClosedByUser
        suspend fun awaitSnapshot() = coroutineScope {
            val ready = async { read(id, true) }
            select {
                link.session.onUserClose { ready.cancel(); false }
                ready.onAwait { it.route != Route.Loading }
            }
        }
        if (afterStale && live() && !awaitSnapshot()) return null
        while (live()) {
            publication.withLock {
                val saved = read(id, false)
                if (!live() || saved.route is Route.Unreadable) return null
                if (saved.route != Route.Loading) {
                    val route = saved.route as? Route.Ok
                    val stamp = route?.let { TmuxTargetStamp.of(it.host, it.jump, it.network) }
                    link.refusal = saved.route.refusalText(context)
                    fact(TmuxInput.RouteChanged(link.key, stamp, saved.epoch))
                    if (route == null || stamp == null || !live()) return null
                    return action(route, TmuxClaimRoute(TmuxRoute(stamp, saved.epoch), saved.lineage))
                }
            }
            if (!awaitSnapshot()) return null
        }
        return null
    }

    fun orderChanged(ids: List<String>) {
        if (links.isNotEmpty()) post(TmuxInput.SessionOrder(ids))
    }

    fun ready(session: TermSession) {
        if (!session.tmuxReportedByKernel) links[session.scopeKey.core()]?.ready()
    }

    fun close(session: TermSession) {
        val key = session.scopeKey.core()
        val link = links[key] ?: return
        link.tracker?.cancel()
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            fact(TmuxInput.Close(key))
            links.remove(key, link)
        }
    }

    suspend fun issue(hostId: String) = requireNotNull(fact(TmuxInput.Issue(hostId)).ticket).toLong()

    suspend fun refresh(ts: TermSession) {
        if (sessions.get(ts.id) !== ts || !ts.dataReady.value) return
        val link = links[ts.scopeKey.core()] ?: return
        if (!link.supported) return
        updateRoute(link)
        request(link.key, TmuxAction.Refresh, waiterOnly = true)
    }

    private suspend fun submit(ts: TermSession, action: TmuxAction): TmuxOutcome {
        if (sessions.get(ts.id) !== ts || ts.host.isTelnet || ts.isClosedByUser) return TmuxOutcome.Rejected
        val link = links[ts.scopeKey.core()] ?: return TmuxOutcome.Rejected
        // A request on a connecting source can otherwise wait for a terminal
        // that cannot come up. Live choices take their ticket before any I/O.
        if (action is TmuxAction.Create && ts.alive.value && !ts.dataReady.value) {
            val route = updateRoute(link)
            if (route == null && !link.state.value.targetChanged) return TmuxOutcome.Rejected
        }
        return request(link.key, action)
    }

    private suspend fun manage(ts: TermSession, action: TmuxAction) =
        (submit(ts, action) as? TmuxOutcome.Success)?.value == true

    suspend fun rename(ts: TermSession, selection: TmuxSelection, name: String) =
        manage(ts, TmuxAction.Rename(selection.core(), name))

    suspend fun detach(ts: TermSession, selection: TmuxSelection) =
        manage(ts, TmuxAction.Detach(selection.core()))

    suspend fun kill(ts: TermSession, selection: TmuxSelection) =
        manage(ts, TmuxAction.Kill(selection.core()))

    suspend fun endCurrent(ts: TermSession, selection: TmuxSelection, onlyIfAlone: Boolean = false) =
        manage(ts, TmuxAction.EndCurrent(selection.core(), onlyIfAlone))

    suspend fun select(source: TermSession, target: TmuxSelection, detachOthers: Boolean) =
        (submit(source, TmuxAction.Select(target.core(), detachOthers)) as? TmuxOutcome.Session)?.connectionId

    suspend fun create(source: TermSession, name: String) =
        (submit(source, TmuxAction.Create(name)) as? TmuxOutcome.Session)?.connectionId
}
