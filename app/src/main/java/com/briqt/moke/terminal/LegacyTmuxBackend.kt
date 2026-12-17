package com.briqt.moke.terminal

import android.content.Context
import com.briqt.moke.R
import com.briqt.moke.data.HostStore
import com.briqt.moke.data.KeyStore
import com.briqt.moke.data.NetworkStore
import com.briqt.moke.data.Route
import com.briqt.moke.data.SessionPersistence
import com.briqt.moke.data.SettingsStore
import com.briqt.moke.data.StoreFailure
import com.briqt.moke.data.StoreResult
import com.briqt.moke.data.resolveRouteSummaries
import com.briqt.moke.data.storeFailureMessage
import com.briqt.moke.data.summaries
import com.briqt.moke.localized
import com.briqt.moke.net.refusalText
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.shareIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** The coordinator and all external publications share one private flow. */
internal class LegacySessionTmux(
    private val session: TermSession,
    @Volatile var ticket: Long = 0L,
    initial: TmuxUiState = TmuxUiState(),
    problemText: (TmuxProblem) -> String,
) : SessionTmux {
    private val mutableState = MutableStateFlow(initial)
    override val state = mutableState.asStateFlow()
    private val term = MutableStateFlow<String?>(null)
    override val negotiatedTerm = term.asStateFlow()

    private val transport = session.transport
    val coordinator = TmuxCoordinator(
        scope = session.scopeKey,
        intent = session.tmuxIntent,
        bridge = object : TmuxCoordinator.Bridge {
            override suspend fun observe(command: String): String? = withContext(Dispatchers.IO) {
                transport.exec(command)
            }
            override suspend fun operation(command: String): String? = withContext(Dispatchers.IO) {
                (transport as? TmuxConnection)?.execTmuxOperation(command)
            }
        },
        ownerNonce = { (transport as? TmuxConnection)?.tmuxNonce },
        requireOwner = (transport as? TmuxConnection)?.tmuxOwnerRequired == true,
        dataReady = { session.dataReady.value },
        dataAlive = { session.alive.value },
        state = mutableState,
        message = problemText,
        observerCapability = { (transport as? TmuxConnection)?.tmuxObserverCapability },
        onPublished = session::notePaneState,
    )

    override fun dataEnded() = coordinator.dataEnded()
    override fun reconnectIntent() = coordinator.reconnectIntent()
    override suspend fun refresh() = coordinator.refresh()
    override suspend fun freshPane() = coordinator.freshPane()

    suspend fun refreshTerm() {
        refresh()
        term.value = state.value.snapshot?.observation?.term
    }

    fun inheritTerm(source: TermSession) {
        term.value = source.negotiatedTerm.value
    }

    fun updateRoute(matches: Boolean, registered: Boolean) {
        mutableState.update { old ->
            val observesTarget = session.usesMosh || session.host.persistence == SessionPersistence.TMUX ||
                session.tmuxIntent != TmuxIntent.None || old.snapshot != null || old.lastBinding != null
            old.copy(
                targetChanged = old.targetChanged || (!matches && observesTarget && transport !is RefusedTransport),
                canStartNewConnection = matches && !old.targetChanged && registered,
            )
        }
        session.notePaneState(state.value)
    }

    fun invalidate() {
        mutableState.update { it.copy(targetChanged = true, canStartNewConnection = false) }
        session.notePaneState(state.value)
    }

    fun message(value: String?, expected: TmuxBinding? = null) {
        mutableState.update { if (expected == null || it.currentBinding == expected) it.copy(message = value) else it }
    }
}

internal class LegacyTmuxBackend(
    private val sessions: SessionManager,
    private val appContext: Context,
    private val hostStore: HostStore,
    networkStore: NetworkStore,
    keyStore: KeyStore,
    settingsStore: SettingsStore,
    private val storeMutex: Mutex,
    private val initialState: (TmuxScope) -> TmuxUiState = { TmuxUiState() },
) : TmuxBackend {
    private val tmuxOpening = ConcurrentHashMap<String, Mutex>()
    private val choiceTickets = TmuxChoiceTickets()
    private val trackerScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val tmuxJobs = ConcurrentHashMap<String, Job>()
    // Decode one snapshot for all live sessions. A later session starts with fresh store values.
    private val configurations = combine(hostStore.summaries, networkStore.summaries, keyStore.summaries, ::Triple)
        .shareIn(trackerScope, SharingStarted.WhileSubscribed(replayExpirationMillis = 0), replay = 1)
    private val scrollSetup = settingsStore.tmuxScrollSetup
        .shareIn(trackerScope, SharingStarted.WhileSubscribed(replayExpirationMillis = 0), replay = 1)

    override fun bind(session: TermSession, ticket: Long): SessionTmux =
        LegacySessionTmux(session, ticket, initialState(session.scopeKey), appContext::tmuxProblemText)

    // All sessions in this manager are bound by this backend.
    private val TermSession.legacy get() = tmux as LegacySessionTmux

    override fun ready(session: TermSession, observe: Boolean) {
        if (observe) trackerScope.launch(Dispatchers.Main.immediate) { session.legacy.refreshTerm() }
    }

    override fun close(session: TermSession) {
        session.legacy.coordinator.close()
        tmuxJobs.remove(session.id)?.cancel()
        tmuxOpening.remove(session.id)
    }

    override fun invalidateNetwork(id: String) {
        sessions.sessions.value.filter { it.network?.id == id }.forEach { session ->
            choiceTickets.invalidate(session.host.id, session.legacy.ticket)
            session.legacy.invalidate()
            if (!session.dataReady.value) sessions.close(session.id)
        }
    }

    override suspend fun issue(hostId: String): Long = choiceTickets.issue(hostId)

    private fun isCurrentTmuxChoice(ts: TermSession) = choiceTickets.isCurrent(ts.host.id, ts.legacy.ticket)

    private fun updateTmuxRoute(ts: TermSession, route: Route) {
        ts.legacy.updateRoute(sessions.routeMatches(ts, route), sessions.get(ts.id) === ts)
    }

    override fun registered(ts: TermSession) {
        if (ts.transport is RefusedTransport) return
        tmuxJobs[ts.id] = trackerScope.launch {
            val tracker = SessionTmuxTracker(ts.scopeKey) { state, binding -> setupScroll(ts, state, binding) }
            val routeFlow = configurations.map { (hosts, networks, keys) -> resolveRouteSummaries(ts.host.id, hosts, networks, keys) }
            combine(ts.tmuxState, routeFlow, scrollSetup, ::Triple).collect { (state, route, setup) ->
                if (sessions.get(ts.id) !== ts) return@collect
                updateTmuxRoute(ts, route)
                val binding = tracker.observe(state, setup) ?: return@collect
                rememberTmux(ts, binding)
            }
        }
    }

    private suspend fun setupScroll(ts: TermSession, state: TmuxUiState, binding: TmuxBinding) {
        val selection = state.snapshot?.selection(state.sessions.singleOrNull {
            it.id == binding.session.id && it.created == binding.session.created
        } ?: return)?.copy(expectedClient = binding.client)
        if (selection != null && ts.legacy.coordinator.validateSelection(selection, requireCurrent = true)) {
            val result = withContext(Dispatchers.IO) {
                val connection = ts.transport as? TmuxConnection
                if (connection == null) null else runCatching {
                    connection.execTmuxOperation(TmuxRemote.guardPeer(
                        connection.tmuxNonce, connection.tmuxOwnerRequired, binding.server.bootId,
                        TmuxRemote.scrollSetup(binding.session),
                    ))?.let(TmuxRemote::parseOperation)
                }.getOrNull()
            }
            if (result?.ok != true && sessions.get(ts.id) === ts) {
                val message = appContext.localized(when (result?.code) {
                    TmuxOperationCode.STALE -> R.string.tmux_session_changed
                    TmuxOperationCode.FAILED -> R.string.tmux_action_failed
                    else -> R.string.tmux_result_unknown
                })
                ts.legacy.message(message, binding)
            }
        }
    }

    private suspend fun rememberTmux(ts: TermSession, binding: TmuxBinding) {
        storeMutex.withLock {
            val latest = sessions.storedRouteOf(ts.host.id)
            if (!isCurrentTmuxChoice(ts) || sessions.get(ts.id) !== ts ||
                ts.tmuxState.value.currentBinding != binding || !sessions.routeMatches(ts, latest) ||
                ts.host.persistence != SessionPersistence.TMUX) return@withLock
            val saved = (latest as Route.Ok).host
            if (saved.tmuxSessionName == binding.session.name && saved.tmuxTargetStamp == ts.scopeKey.targetStamp) return@withLock
            val result = hostStore.rememberTmux(ts.host, binding.session.name, ts.scopeKey.targetStamp)
            if (result is StoreResult.Failed && result.reason !in setOf(StoreFailure.CONFLICT, StoreFailure.MISSING)) {
                ts.legacy.message(appContext.localized(storeFailureMessage(result.reason)))
            }
        }
    }

    /** A candidate is not returned to the UI until its coordinator freshly validates its client. */
    private fun findReusable(hostId: String, targetStamp: String, target: TmuxSessionRef): TermSession? =
        sessions.sessions.value.firstOrNull { candidate ->
            TmuxLaunchPolicy.canReuse(hostId, targetStamp, target, candidate.host.id,
                candidate.alive.value, candidate.tmuxState.value)
        }

    override suspend fun refresh(ts: TermSession) {
        if (sessions.get(ts.id) !== ts || !ts.dataReady.value) return
        updateTmuxRoute(ts, sessions.storedRouteOf(ts.host.id))
        ts.legacy.refreshTerm()
    }

    /** A newly edited target must never inherit an old list, even when its host ID is unchanged. */
    private suspend fun routeForTmuxOpen(ts: TermSession): Route.Ok? {
        val route = sessions.storedRouteOf(ts.host.id)
        updateTmuxRoute(ts, route)
        if (route !is Route.Ok || !sessions.routeMatches(ts, route) || ts.tmuxState.value.targetChanged) {
            ts.legacy.message(route.refusalText(appContext) ?: appContext.localized(R.string.tmux_target_changed))
            return null
        }
        return route
    }

    override suspend fun rename(ts: TermSession, selection: TmuxSelection, name: String): Boolean {
        if (sessions.get(ts.id) !== ts || !ts.legacy.coordinator.rename(selection, name)) return false
        sessions.sessions.value.filter { it.scopeKey.targetStamp == ts.scopeKey.targetStamp }.forEach {
            it.legacy.coordinator.renamed(selection.session, name)
        }
        // A non-current row may be the saved preference, but must not replace a newer selection.
        storeMutex.withLock {
            if (!isCurrentTmuxChoice(ts) || !sessions.routeMatches(ts, sessions.storedRouteOf(ts.host.id))) return@withLock
            hostStore.update(ts.host.id) { host ->
                if (host.tmuxTargetStamp == ts.scopeKey.targetStamp && host.tmuxSessionName == selection.session.name)
                    host.copy(tmuxSessionName = name) else host
            }
        }
        return true
    }

    override suspend fun detach(ts: TermSession, selection: TmuxSelection): Boolean =
        sessions.get(ts.id) === ts && ts.legacy.coordinator.detach(selection)

    override suspend fun kill(ts: TermSession, selection: TmuxSelection): Boolean =
        sessions.get(ts.id) === ts && ts.legacy.coordinator.kill(selection)

    override suspend fun endCurrent(ts: TermSession, selection: TmuxSelection): Boolean {
        if (selection.expectedClient == null || sessions.get(ts.id) !== ts ||
            !ts.legacy.coordinator.validateSelection(selection, requireCurrent = true)) return false
        return ts.legacy.coordinator.kill(selection)
    }

    private suspend fun <T> withTmuxOpening(ts: TermSession, action: suspend () -> T?): T? {
        if (sessions.get(ts.id) !== ts) return null
        val lock = tmuxOpening.getOrPut(ts.id) { Mutex() }
        if (!lock.tryLock()) return null
        try { return action() } finally { lock.unlock() }
    }

    override suspend fun select(source: TermSession, target: TmuxSelection, detachOthers: Boolean): String? =
        withTmuxOpening(source) {
            val epoch = issue(source.host.id)
            val route = routeForTmuxOpen(source) ?: return@withTmuxOpening null
            if (!source.legacy.coordinator.validateSelection(target)) return@withTmuxOpening null
            if (!detachOthers) {
                val candidate = findReusable(source.host.id, source.scopeKey.targetStamp, target.session)
                val state = candidate?.tmuxState?.value
                val row = state?.sessions?.singleOrNull { it.id == target.session.id && it.created == target.session.created }
                val selection = row?.let { state.selectionFor(it) }
                if (candidate != null && selection != null &&
                    candidate.legacy.coordinator.validateSelection(selection, requireCurrent = true)) {
                    val accepted = storeMutex.withLock {
                        if (sessions.get(source.id) !== source || sessions.get(candidate.id) !== candidate ||
                            routeForTmuxOpen(source) == null) false else {
                            choiceTickets.claim(candidate.host.id, epoch) { candidate.legacy.ticket = epoch }
                            true
                        }
                    }
                    if (!accepted) return@withTmuxOpening null
                    rememberCurrentTmux(candidate)
                    return@withTmuxOpening candidate.id
                }
            }
            openTmuxTarget(source, route, target.session, epoch, detachOthers)?.id
        }

    private suspend fun openTmuxTarget(source: TermSession, route: Route.Ok, target: TmuxSessionRef,
        epoch: Long, detachOthers: Boolean = false): TermSession? = storeMutex.withLock {
        if (sessions.get(source.id) !== source || routeForTmuxOpen(source) == null) return@withLock null
        sessions.openTmux(
            source, target, route.jump, route.network, detachOthers = detachOthers,
            host = route.host, rememberEpoch = epoch,
        ).also { it.legacy.inheritTerm(source) }
    }

    private suspend fun rememberCurrentTmux(ts: TermSession) {
        val binding = ts.tmuxState.value.currentBinding ?: return
        storeMutex.withLock {
            if (sessions.get(ts.id) === ts && isCurrentTmuxChoice(ts) && sessions.routeMatches(ts, sessions.storedRouteOf(ts.host.id)) &&
                ts.tmuxState.value.snapshot?.verified == true && ts.tmuxState.value.currentBinding == binding &&
                ts.host.persistence == SessionPersistence.TMUX) {
                hostStore.rememberTmux(ts.host, binding.session.name, ts.scopeKey.targetStamp)
            }
        }
    }

    /** Strict creation and attachment share one frozen Route; a concurrent edit cannot redirect it. */
    override suspend fun create(source: TermSession, name: String): String? = withTmuxOpening(source) {
        val epoch = issue(source.host.id)
        val route = routeForTmuxOpen(source) ?: return@withTmuxOpening null
        val sourceState = source.tmuxState.value
        val ended = !source.alive.value || sourceState.restoreMissing || sourceState.presence is TmuxPresence.Ended
        var temporary: TermSession? = null
        try {
            val creator = if (!ended) source else storeMutex.withLock {
                if (sessions.get(source.id) !== source || routeForTmuxOpen(source) == null) return@withTmuxOpening null
                sessions.open(
                    host = route.host.copy(persistence = SessionPersistence.NONE, forwardPorts = ""),
                    jumpHost = route.jump, network = route.network, observeTmux = true, ephemeral = true,
                    sshInsteadOfMosh = source.sshInsteadOfMosh,
                    startupCommand = "sh -c 'while IFS= read -r moke_unused; do :; done'",
                ).also { temporary = it; it.session.updateSize(80, 24, 0, 0) }
            }
            if (!awaitTmuxReady(creator)) {
                source.legacy.message(creator.tmuxState.value.message ?: appContext.localized(R.string.tmux_control_unavailable))
                return@withTmuxOpening null
            }
            val created = creator.legacy.coordinator.create(name)
            if (created == null) {
                source.legacy.message(creator.tmuxState.value.message)
                return@withTmuxOpening null
            }
            openTmuxTarget(source, route, created, epoch)?.id
        } finally {
            temporary?.let { sessions.close(it.id) }
        }
    }

    private suspend fun awaitTmuxReady(ts: TermSession): Boolean {
        val ready = withTimeoutOrNull(180_000) {
            combine(ts.dataReady, ts.alive, sessions.sessions) { up, alive, list ->
                up || !alive || list.none { it === ts }
            }.first { it }
            ts.dataReady.value && ts.alive.value && sessions.get(ts.id) === ts
        } == true
        if (!ready) return false
        for (wait in listOf(0L, 1_000L, 2_000L, 4_000L, 8_000L)) {
            if (wait > 0) delay(wait)
            if (sessions.get(ts.id) !== ts || !ts.alive.value) return false
            val state = ts.tmux.refresh()
            if (state.snapshot?.verified == true || state.currentBinding != null) return true
            if (state.phase == TmuxPhase.NOT_INSTALLED || state.restoreMissing || state.targetChanged) return false
        }
        return false
    }
}

/** One scroll setup attempt per witnessed instance, including attempts with a missing reply. */
internal class SessionTmuxTracker(
    private val scope: TmuxScope,
    private val setupScroll: suspend (TmuxUiState, TmuxBinding) -> Unit,
) {
    private var scrollTarget: TmuxSessionRef? = null

    suspend fun observe(state: TmuxUiState, setup: Boolean): TmuxBinding? {
        val binding = state.currentBinding ?: return null
        if (binding.scope != scope || state.snapshot?.verified != true) return null
        if (setup && scrollTarget?.sameInstance(binding.session) != true) {
            scrollTarget = binding.session
            setupScroll(state, binding)
        }
        return binding
    }
}

private fun Context.tmuxProblemText(problem: TmuxProblem): String = localized(when (problem) {
    TmuxProblem.CONNECTION_ENDED -> R.string.tmux_disconnected
    TmuxProblem.PROBE_UNAVAILABLE -> R.string.tmux_control_unavailable
    TmuxProblem.PLATFORM_UNSUPPORTED -> R.string.tmux_detection_unsupported
    TmuxProblem.OWNER_UNAVAILABLE -> R.string.tmux_owner_unavailable
    TmuxProblem.INVALID_RESPONSE -> R.string.tmux_invalid_response
    TmuxProblem.IDENTITY_UNKNOWN -> R.string.tmux_current_unknown
    TmuxProblem.TARGET_CHANGED -> R.string.tmux_target_changed
    TmuxProblem.OBJECT_CHANGED -> R.string.tmux_session_changed
    TmuxProblem.ACTION_FAILED -> R.string.tmux_action_failed
    TmuxProblem.RESULT_UNKNOWN -> R.string.tmux_result_unknown
    TmuxProblem.NAME_EXISTS -> R.string.tmux_name_exists
    TmuxProblem.NOT_INSTALLED -> R.string.tmux_not_installed
    TmuxProblem.REMOTE_ENDED -> R.string.tmux_remote_ended
})
