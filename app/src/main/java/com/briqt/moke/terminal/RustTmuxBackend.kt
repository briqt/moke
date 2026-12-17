package com.briqt.moke.terminal

import android.content.Context
import android.util.Log
import com.briqt.moke.core.uniffi.TmuxAction
import com.briqt.moke.core.uniffi.TmuxEffect
import com.briqt.moke.core.uniffi.TmuxInput
import com.briqt.moke.core.uniffi.TmuxMutation
import com.briqt.moke.core.uniffi.TmuxOutcome
import com.briqt.moke.core.uniffi.TmuxRoute
import com.briqt.moke.core.uniffi.TmuxScope as CoreScope
import com.briqt.moke.core.uniffi.TmuxStep
import com.briqt.moke.core.uniffi.tmuxReadCommand
import com.briqt.moke.core.uniffi.tmuxWriteCommand
import com.briqt.moke.data.HostStore
import com.briqt.moke.data.KeyStore
import com.briqt.moke.data.NetworkStore
import com.briqt.moke.data.Route
import com.briqt.moke.data.SessionPersistence
import com.briqt.moke.data.SettingsStore
import com.briqt.moke.data.TmuxTargetStamp
import com.briqt.moke.data.resolveRouteSummaries
import com.briqt.moke.data.summaries
import com.briqt.moke.net.refusalText
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.shareIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

internal class RustTmuxBackend(
    private val sessions: SessionManager,
    private val context: Context,
    hosts: HostStore,
    networks: NetworkStore,
    keys: KeyStore,
    settings: SettingsStore,
    private val storeMutex: Mutex,
) : TmuxBackend {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val links = ConcurrentHashMap<CoreScope, RustTmuxSession>()
    private val serial = TmuxSerial(scope, ::publish, ::execute)
    private val memory = TmuxMemory(serial, hosts, networks, keys, storeMutex, sessions::networkEpoch)
    private val sharing = SharingStarted.WhileSubscribed(replayExpirationMillis = 0)
    private val configs = combine(hosts.summaries, networks.summaries, keys.summaries, ::Triple)
        .shareIn(scope, sharing, replay = 1)
    private val scroll = settings.tmuxScrollSetup.shareIn(scope, sharing, replay = 1)

    override fun bind(session: TermSession, ticket: Long) = RustTmuxSession(session, ticket, serial, context)

    override fun beforePublish(ts: TermSession) {
        if (ts.transport is RefusedTransport) return
        val link = ts.tmux as RustTmuxSession
        links[link.key] = link
        serial.post(TmuxInput.Register(link.registration()))
    }

    override fun registered(ts: TermSession) {
        if (ts.host.isTelnet) return
        val link = ts.tmux as RustTmuxSession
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
            if (!link.supported) return@launch
            val observed = link.state.map { state ->
                (state.snapshot != null) to state.currentBinding?.takeIf { state.snapshot?.verified == true }
            }.distinctUntilChanged()
            combine(observed, scroll) { evidence, enabled -> evidence to enabled }.distinctUntilChanged()
                .collect { (evidence, enabled) ->
                    if (evidence.first && evidence.second == null && !link.state.value.targetChanged) {
                        storeMutex.withLock { updateRoute(link) }
                    }
                    if (evidence.second != null) {
                        serial.send(TmuxInput.Request(link.key, TmuxAction.Track(enabled)))
                    }
                }
        }
    }

    private fun Route.Ok.checkedRoute() = TmuxRoute(
        TmuxTargetStamp.of(host, jump, network), sessions.networkEpoch(network?.id),
    )

    private suspend fun updateRoute(link: RustTmuxSession): Route.Ok? {
        val route = sessions.storedRouteOf(link.session.host.id)
        val ok = route as? Route.Ok
        if (link.session.transport is RefusedTransport) {
            val ts = link.session
            val matches = sessions.get(ts.id) === ts && !ts.isClosedByUser && sessions.routeMatches(ts, route)
            link.recoveryRoute(matches)
            return ok.takeIf { matches }
        }
        val current = ok?.checkedRoute()
        link.refusal = route.refusalText(context)
        serial.send(TmuxInput.RouteChanged(link.key, current?.stamp, current?.epoch ?: 0L))
        return ok
    }

    override fun orderChanged(ids: List<String>) {
        serial.post(TmuxInput.SessionOrder(ids))
    }

    override fun ready(session: TermSession, observe: Boolean) {
        links[session.scopeKey.core()]?.ready()
    }

    override fun close(session: TermSession) {
        val link = session.tmux as RustTmuxSession
        link.tracker?.cancel()
        if (session.transport is RefusedTransport) {
            link.recoveryObserver?.let { sessions.dispose(it, notifyBackend = true) }
            return
        }
        val key = link.key
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            serial.send(TmuxInput.Close(key))
            links.remove(key, link)
        }
    }

    override fun invalidateNetwork(id: String) {
        serial.post(TmuxInput.NetworkInvalidated(id))
    }

    override suspend fun issue(hostId: String) = requireNotNull(serial.send(TmuxInput.Issue(hostId)).ticket).toLong()

    override suspend fun refresh(ts: TermSession) {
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

    override suspend fun rename(ts: TermSession, selection: TmuxSelection, name: String) =
        manage(ts, TmuxAction.Rename(selection.core(), name))

    override suspend fun detach(ts: TermSession, selection: TmuxSelection) =
        manage(ts, TmuxAction.Detach(selection.core()))

    override suspend fun kill(ts: TermSession, selection: TmuxSelection) =
        manage(ts, TmuxAction.Kill(selection.core()))

    override suspend fun endCurrent(ts: TermSession, selection: TmuxSelection) =
        manage(ts, TmuxAction.EndCurrent(selection.core()))

    override suspend fun select(source: TermSession, target: TmuxSelection, detachOthers: Boolean) =
        (submit(source, TmuxAction.Select(target.core(), detachOthers)) as? TmuxOutcome.Session)?.connectionId

    override suspend fun create(source: TermSession, name: String): String? {
        val action = TmuxAction.Create(name)
        val outcome = if (source.transport is RefusedTransport) {
            createAfterRefusal(source, action)
        } else submit(source, action)
        return (outcome as? TmuxOutcome.Session)?.connectionId
    }

    // A refused terminal has no peer to register. Only an explicit create can
    // start a new observer, which owns the normal hub request until settlement.
    private suspend fun createAfterRefusal(source: TermSession, action: TmuxAction.Create) =
        withContext(Dispatchers.Main.immediate) {
            val link = source.tmux as RustTmuxSession
            val observer = storeMutex.withLock {
                if (source.host.isTelnet || link.state.value.presence !is TmuxPresence.Ended ||
                    link.recoveryObserver != null) return@withContext TmuxOutcome.Rejected
                val route = updateRoute(link) ?: return@withContext TmuxOutcome.Rejected
                newObserver(route, source.sshInsteadOfMosh)
            }
            link.recovery(observer)
            var failure: String? = null
            try {
                beforePublish(observer)
                val pending = async(start = CoroutineStart.UNDISPATCHED) {
                    serial.request(observer.scopeKey.core(), action)
                }
                observer.session.updateSize(80, 24, 0, 0)
                val outcome = pending.await()
                if ((outcome as? TmuxOutcome.Session)?.connectionId == null) {
                    failure = observer.tmuxState.value.message ?: context.tmuxProblemText(TmuxProblem.PROBE_UNAVAILABLE)
                }
                outcome
            } finally {
                sessions.dispose(observer, notifyBackend = true)
                link.recovery(null, failure)
            }
        }

    private fun publish(effect: TmuxEffect) {
        when (effect) {
            is TmuxEffect.PanePublished -> links[effect.scope]?.session?.notePaneSample(effect.sample?.sample())
            is TmuxEffect.Published -> links[effect.state.scope]?.publish(effect.state)
            else -> error("Unexpected publication")
        }
    }

    private suspend fun execute(effect: TmuxEffect, source: CoreScope?) {
        try {
            when (effect) {
                is TmuxEffect.Observe -> bridge(effect.step, false, false) { tmuxReadCommand(effect.plan) }
                is TmuxEffect.Operate -> bridge(effect.step, true, effect.plan.mutation is TmuxMutation.Create) {
                    tmuxWriteCommand(effect.plan)
                }
                is TmuxEffect.Reuse -> storeMutex.withLock { claimRoute(effect.step, effect.source) }
                is TmuxEffect.OpenTemp -> open(effect, effect.step)
                is TmuxEffect.OpenSession -> open(effect, effect.step)
                is TmuxEffect.DisposeTemp -> dispose(effect.scope)
                is TmuxEffect.CloseSession -> dispose(effect.scope)
                is TmuxEffect.RememberPrepare -> memory.remember(effect.evidence, links[effect.evidence.step.scope]?.session?.host)
                else -> error("Unexpected terminal work")
            }
        } catch (failure: Exception) {
            // A plan that could not be rendered still needs to release its slot.
            val step = effect.stepOrNull()
            if (step != null && source != null) serial.send(TmuxInput.Cancelled(source, step.opId, false))
            Log.w("Tmux", "Terminal work failed: " + failure.javaClass.simpleName)
        }
    }

    /** Every Reuse and Open must receive a Claim, even with a missing route.
     * A rejected claim releases the pending step under the same store mutex. */
    private suspend fun claimRoute(step: TmuxStep, source: CoreScope): Route.Ok? {
        val link = links[source]?.takeUnless { it.session.isClosedByUser }
        val route = try {
            link?.let { sessions.storedRouteOf(it.session.host.id) }
        } catch (_: Exception) {
            null
        }
        val current = (route as? Route.Ok)?.checkedRoute()
        if (link != null && (current?.stamp != source.targetStamp || current.epoch != source.networkEpoch)) {
            link.refusal = route?.refusalText(context)
            serial.send(TmuxInput.RouteChanged(source, current?.stamp, current?.epoch ?: 0L))
        }
        val accepted = serial.send(TmuxInput.Claim(step, current)).accepted
        return (route as? Route.Ok).takeIf { accepted }
    }

    private suspend fun bridge(step: TmuxStep, write: Boolean, create: Boolean, render: () -> String?) =
        withContext(Dispatchers.IO) {
            val ts = links[step.scope]?.session ?: return@withContext
            val command = requireNotNull(tmuxNative(render))
            val accepted = if (create) storeMutex.withLock { claimRoute(step, step.scope) != null }
                else serial.send(TmuxInput.Claim(step, null)).accepted
            if (!accepted) return@withContext
            var output: String? = null
            try {
                output = if (write) (ts.transport as? TmuxConnection)?.execTmuxOperation(command)
                    else ts.transport.exec(command)
            } catch (_: Exception) {
                // A partial reply or a lost connection cannot prove success.
            } finally {
                withContext(NonCancellable) {
                    serial.prepare(step, output)?.let { serial.apply(it) }
                }
            }
        }

    private suspend fun dispose(key: CoreScope) = withContext(Dispatchers.Main.immediate) {
        val link = links.remove(key) ?: return@withContext
        link.tracker?.cancel()
        sessions.dispose(link.session)
    }

    private suspend fun open(effect: TmuxEffect, step: TmuxStep) = withContext(Dispatchers.Main.immediate) {
        storeMutex.withLock {
            val route = claimRoute(step, step.scope) ?: return@withLock
            if (effect is TmuxEffect.OpenTemp) {
                openTemporary(effect, route)
            } else if (effect is TmuxEffect.OpenSession) {
                var destination: TermSession? = null
                try {
                    destination = sessions.open(
                        host = route.host, jumpHost = route.jump, network = route.network,
                        tmuxIntent = TmuxIntent.Open(effect.target.ref(), effect.takeOver),
                        rememberEpoch = effect.ticket.toLong(), sshInsteadOfMosh = effect.sshFallback,
                    )
                } finally {
                    // A late rejected Opened leaves the new session available in the background.
                    serial.send(TmuxInput.Opened(step, destination?.id))
                }
            }
        }
    }

    private fun newObserver(route: Route.Ok, sshFallback: Boolean) = sessions.open(
        host = route.host.copy(persistence = SessionPersistence.NONE, forwardPorts = ""),
        jumpHost = route.jump, network = route.network, observeTmux = true,
        sshInsteadOfMosh = sshFallback, ephemeral = true, suppressLogin = true,
        startupCommand = "sh -c 'while IFS= read -r moke_unused; do :; done'",
        temporaryObserver = true,
    )

    private suspend fun openTemporary(effect: TmuxEffect.OpenTemp, route: Route.Ok) {
        var temporary: TermSession? = null
        var transferred = false
        try {
            temporary = newObserver(route, effect.sshFallback)
        } finally {
            val link = temporary?.tmux as? RustTmuxSession
            if (link != null) links[link.key] = link
            try {
                transferred = serial.send(TmuxInput.TempOpened(effect.step, link?.registration())).accepted
            } finally {
                if (!transferred && link != null) dispose(link.key)
            }
        }
        if (transferred && !temporary.isClosedByUser) temporary.session.updateSize(effect.columns.toInt(), effect.rows.toInt(), 0, 0)
    }
}
