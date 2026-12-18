package com.briqt.moke.terminal

import android.content.Context
import com.briqt.moke.core.uniffi.TmuxAction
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
import com.briqt.moke.data.resolveRouteSummaries
import com.briqt.moke.data.summaries
import com.briqt.moke.net.refusalText
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.shareIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

internal typealias TmuxFactory = (SessionManager, Context, HostStore, NetworkStore, KeyStore, SettingsStore, Mutex) -> TmuxBackend

internal interface TmuxCommands {
    val native: Boolean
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
    protected val storeMutex: Mutex,
) {
    protected val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    protected val links = ConcurrentHashMap<CoreScope, RustTmuxSession>()
    protected abstract val serial: TmuxCommands
    protected val memory by lazy { TmuxMemory(hosts, networks, keys, storeMutex, sessions::networkEpoch) }
    private val sharing = SharingStarted.WhileSubscribed(replayExpirationMillis = 0)
    private val configs = combine(hosts.summaries, networks.summaries, keys.summaries, ::Triple)
        .shareIn(scope, sharing, replay = 1)
    private val scroll = settings.tmuxScrollSetup.shareIn(scope, sharing, replay = 1)

    fun bind(session: TermSession, ticket: Long) = RustTmuxSession(session, ticket, serial, context)

    fun beforePublish(ts: TermSession) {
        if (!ts.tmux.supported) return
        val link = ts.tmux
        links[link.key] = link
        val registration = serial.post(TmuxInput.Register(link.registration()))
        if (serial.native && ts.transport is KernelSshTransport) ts.transport.registration = registration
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
                    storeMutex.withLock { updateRoute(link) }
                }
            }
            if (serial.native) {
                scroll.collect { serial.fact(TmuxInput.Request(link.key, TmuxAction.Track(it))) }
                return@launch
            }
            val observed = link.state.map { state ->
                (state.snapshot != null) to state.currentBinding?.takeIf { state.snapshot?.verified == true }
            }.distinctUntilChanged()
            combine(observed, scroll) { evidence, enabled -> evidence to enabled }.distinctUntilChanged()
                .collect { (evidence, enabled) ->
                    if (evidence.first && evidence.second == null && !link.state.value.targetChanged) {
                        storeMutex.withLock { updateRoute(link) }
                    }
                    if (evidence.second != null) {
                        serial.fact(TmuxInput.Request(link.key, TmuxAction.Track(enabled)))
                    }
                }
        }
    }

    protected fun Route.Ok.checkedRoute() = TmuxRoute(
        TmuxTargetStamp.of(host, jump, network), sessions.networkEpoch(network?.id),
    )

    protected suspend fun updateRoute(link: RustTmuxSession): Route.Ok? {
        val route = sessions.storedRouteOf(link.session.host.id)
        val ok = route as? Route.Ok
        val current = ok?.checkedRoute()
        link.refusal = route.refusalText(context)
        serial.fact(TmuxInput.RouteChanged(link.key, current?.stamp, current?.epoch ?: 0L))
        return ok
    }

    fun orderChanged(ids: List<String>) {
        if (links.isNotEmpty()) serial.post(TmuxInput.SessionOrder(ids))
    }

    fun ready(session: TermSession) {
        if (!serial.native || session.usesMosh) links[session.scopeKey.core()]?.ready()
    }

    fun close(session: TermSession) {
        val key = session.scopeKey.core()
        val link = links[key] ?: return
        link.tracker?.cancel()
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            serial.fact(TmuxInput.Close(key))
            links.remove(key, link)
        }
    }

    fun invalidateNetwork(id: String) {
        if (links.isNotEmpty()) serial.post(TmuxInput.NetworkInvalidated(id))
    }

    suspend fun issue(hostId: String) = requireNotNull(serial.fact(TmuxInput.Issue(hostId)).ticket).toLong()

    suspend fun refresh(ts: TermSession) {
        if (sessions.get(ts.id) !== ts || !ts.dataReady.value) return
        val link = links[ts.scopeKey.core()] ?: return
        if (!link.supported) return
        storeMutex.withLock { updateRoute(link) }
        serial.request(link.key, TmuxAction.Refresh, waiterOnly = true)
    }

    private suspend fun submit(ts: TermSession, action: TmuxAction): TmuxOutcome {
        if (sessions.get(ts.id) !== ts || ts.host.isTelnet || ts.isClosedByUser) return TmuxOutcome.Rejected
        val link = links[ts.scopeKey.core()] ?: return TmuxOutcome.Rejected
        // A request on a connecting source can otherwise wait for a terminal
        // that cannot come up. Live choices take their ticket before any I/O.
        if (action is TmuxAction.Create && ts.alive.value && !ts.dataReady.value) {
            val route = storeMutex.withLock { updateRoute(link) }
            if (route == null && !link.state.value.targetChanged) return TmuxOutcome.Rejected
        }
        return serial.request(link.key, action)
    }

    private suspend fun manage(ts: TermSession, action: TmuxAction) =
        (submit(ts, action) as? TmuxOutcome.Success)?.value == true

    suspend fun rename(ts: TermSession, selection: TmuxSelection, name: String) =
        manage(ts, TmuxAction.Rename(selection.core(), name))

    suspend fun detach(ts: TermSession, selection: TmuxSelection) =
        manage(ts, TmuxAction.Detach(selection.core()))

    suspend fun kill(ts: TermSession, selection: TmuxSelection) =
        manage(ts, TmuxAction.Kill(selection.core()))

    suspend fun endCurrent(ts: TermSession, selection: TmuxSelection) =
        manage(ts, TmuxAction.EndCurrent(selection.core()))

    suspend fun select(source: TermSession, target: TmuxSelection, detachOthers: Boolean) =
        (submit(source, TmuxAction.Select(target.core(), detachOthers)) as? TmuxOutcome.Session)?.connectionId

    suspend fun create(source: TermSession, name: String) =
        (submit(source, TmuxAction.Create(name)) as? TmuxOutcome.Session)?.connectionId
}
