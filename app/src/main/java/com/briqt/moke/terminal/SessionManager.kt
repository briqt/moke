package com.briqt.moke.terminal

import android.content.Context
import android.os.SystemClock
import com.briqt.moke.R
import com.briqt.moke.core.uniffi.ReorderList
import com.briqt.moke.core.uniffi.SessionTitleEntry
import com.briqt.moke.core.uniffi.commitListOrder
import com.briqt.moke.data.ConnectionAccess
import com.briqt.moke.data.HostSummary
import com.briqt.moke.data.HostStore
import com.briqt.moke.data.KeyStore
import com.briqt.moke.data.NetworkSummary
import com.briqt.moke.data.NetworkStore
import com.briqt.moke.data.Route
import com.briqt.moke.data.SessionPersistence
import com.briqt.moke.data.SettingsStore
import com.briqt.moke.data.StoreFailure
import com.briqt.moke.data.StoreResult
import com.briqt.moke.data.TelnetBackspace
import com.briqt.moke.data.TelnetCharset
import com.briqt.moke.data.TmuxTargetStamp
import com.briqt.moke.data.summaries
import com.briqt.moke.data.resolveRouteSummaries
import com.briqt.moke.data.storeFailureMessage
import com.briqt.moke.localized
import com.briqt.moke.net.NetworkRecovery
import com.briqt.moke.net.RecoveryKind
import com.briqt.moke.terminal.attach.AttachmentInputTracker
import com.briqt.moke.terminal.attach.AttachmentStatus
import com.briqt.moke.terminal.attach.AttachmentUploads
import com.termux.terminal.TerminalSession
import com.termux.terminal.TerminalTransport
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.shareIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** The connection and scrollback outlive their currently attached Android view. */
class TermSession(
    val id: String,
    val host: HostSummary,
    val controller: TerminalController,
    val session: TerminalSession,
    val transport: TerminalTransport,
    val jumpHost: HostSummary?,
    val network: NetworkSummary?,
    val scopeKey: TmuxScope,
    val tmuxIntent: TmuxIntent,
    val title: StateFlow<String>,
    private val baseTitleState: MutableStateFlow<String>,
    val customTitle: MutableStateFlow<String?>,
    private val displayTitleState: MutableStateFlow<String>,
    val alive: StateFlow<Boolean>,
    val startedAt: Long,
    val scripts: TmuxScripts,
    problemText: (TmuxProblem) -> String,
    val copyMark: String? = null,
    @Volatile var rememberEpoch: Long = 0L,
    val customPrefix: MutableStateFlow<String?> = MutableStateFlow(null),
    val keepAliveEligible: Boolean = true,
    /** The host is set to mosh, but this session was opened over SSH because the server has no mosh-server. */
    val sshInsteadOfMosh: Boolean = false,
) {
    /** Latest batch of files pasted or shared into this session; null when nothing to show. */
    val attachments = MutableStateFlow<AttachmentStatus?>(null)
    internal val attachmentInputTracker = AttachmentInputTracker()
    private val userInputs = AtomicLong()
    /** Counts the user's own keyboard, extra-key, composer and paste input, never protocol replies. */
    val userInputCount: Long get() = userInputs.get()
    fun noteUserInput() { userInputs.incrementAndGet() }

    /** Whether this session's transport is mosh; [host] keeps the saved settings that bind authentication. */
    val usesMosh: Boolean get() = host.useMosh && !sshInsteadOfMosh
    /** Protocol label for this session, which may differ from the saved host after an SSH fallback. */
    val protocol: String get() = if (sshInsteadOfMosh) "SSH" else host.protocol

    private val metadata = SessionMetadata(scopeKey, SessionDirectoryTarget(scopeKey, host.host, host.displayName))
    val directory: StateFlow<SessionDirectory?> = metadata.directory
    val oscFileHint: StateFlow<String?> = metadata.oscFileHint
    init {
        controller.directoryReportFromTarget = metadata::fromTarget
    }
    private val automaticPrefixState = MutableStateFlow("")
    private val automaticTitleState = MutableStateFlow(host.displayName)
    val automaticPrefix: StateFlow<String> = automaticPrefixState.asStateFlow()
    val automaticTitle: StateFlow<String> = automaticTitleState.asStateFlow()
    val displayTitle: StateFlow<String> = displayTitleState.asStateFlow()
    val baseTitle: String get() = baseTitleState.value
    @Volatile var lastActivityAt: Long = startedAt
    val tmuxState = MutableStateFlow(TmuxUiState())
    val dataReady = MutableStateFlow(false)
    @Volatile internal var dataReadyAtElapsedMs: Long = -1L
    val negotiatedTerm = MutableStateFlow<String?>(null)
    val connectFailed = MutableStateFlow(false)
    val endedInBackground = MutableStateFlow(false)
    @Volatile private var closedByUser = false
    internal val isClosedByUser: Boolean get() = closedByUser
    internal fun markUserClosed() { closedByUser = true }
    val recovery = MutableStateFlow<NetworkRecovery?>(null)
    val loginNetwork = MutableStateFlow<NetworkSummary?>(null)
    private val telnetCharsetState = MutableStateFlow(host.telnetCharset)
    private val telnetBackspaceState = MutableStateFlow(host.telnetBackspace)
    val telnetCharset: StateFlow<TelnetCharset> = telnetCharsetState.asStateFlow()
    val telnetBackspace: StateFlow<TelnetBackspace> = telnetBackspaceState.asStateFlow()
    val forwards: PortForwards? = (transport as? ForwardCapable)?.let { PortForwards(it) }
    val tmuxCoordinator = TmuxCoordinator(
        scope = scopeKey,
        intent = tmuxIntent,
        scripts = scripts,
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
        dataReady = { dataReady.value },
        dataAlive = { alive.value },
        state = tmuxState,
        message = problemText,
        observerCapability = { (transport as? TmuxConnection)?.tmuxObserverCapability },
        onPublished = ::notePaneState,
    )

    /** Tells the terminal which pane directory, if any, a just published tmux state can vouch for. */
    internal fun notePaneState(state: TmuxUiState = tmuxState.value) {
        val observed = state.currentPane?.takeIf { it.binding.scope == scopeKey }
        attachmentInputTracker.observe(observed)
        controller.notePanePublished(TerminalDirectory.usablePaneKey(observed), observed?.generation ?: 0L)
    }

    fun setCustomTitle(title: String?) { customTitle.value = SessionTitlePolicy.userValue(title) }
    fun setCustomPrefix(prefix: String?) { customPrefix.value = SessionTitlePolicy.userValue(prefix) }
    fun setTitleOverrides(prefix: String?, title: String?) {
        setCustomPrefix(prefix)
        setCustomTitle(title)
    }

    fun setTelnetCharset(charset: TelnetCharset) {
        telnetCharsetState.value = charset
        (transport as? TelnetTransport)?.setCharset(charset)
    }

    fun setTelnetBackspace(backspace: TelnetBackspace) {
        telnetBackspaceState.value = backspace
        (transport as? TelnetTransport)?.setBackspace(backspace)
    }

    internal fun onDirectory(rawUri: String) {
        metadata.update(tmuxState.value, alive.value)
        metadata.onDirectory(rawUri)
    }
    internal fun endMetadata() { metadata.end() }
    internal fun refreshAutomaticTitle() {
        val tmux = tmuxState.value
        metadata.update(tmux, alive.value)
        automaticPrefixState.value = SessionTitlePolicy.automaticPrefix(scopeKey, tmux, alive.value)
        val pane = tmux.currentPane?.takeIf { alive.value && it.binding.scope == scopeKey }
        val fallback = SessionTitlePolicy.fallback(host.displayName, directory.value)
        baseTitleState.value = fallback
        automaticTitleState.value = SessionTitlePolicy.automaticTitle(usesMosh, pane?.pane?.title, title.value, fallback)
    }
    internal fun updateDisplayTitle(title: String) { displayTitleState.value = title }

    companion object {
        fun composeTitle(useMosh: Boolean, raw: String, custom: String?, base: String): String =
            SessionTitlePolicy.userValue(custom) ?: SessionTitlePolicy.oscTitle(useMosh, raw).ifEmpty { base }

        fun disambiguateTitle(base: String, custom: String?, mark: String?, hasCollision: Boolean): String =
            SessionTitlePolicy.mainTitle(base, custom, mark, hasCollision)
    }
}

/** Application-owned terminal connections, with no name/ID based guesses about their tmux client. */
class SessionManager(
    context: Context,
    private val hostStore: HostStore,
    private val networkStore: NetworkStore,
    private val keyStore: KeyStore,
    settingsStore: SettingsStore,
    private val storeMutex: Mutex,
) {
    private val appContext = context.applicationContext
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val scripts by lazy { TmuxScripts.load(appContext) }
    private val titleJobs = ConcurrentHashMap<String, Job>()
    private val networkEpochs = ConcurrentHashMap<String, AtomicLong>()
    internal val connectionAccess = ConnectionAccess(hostStore, networkStore, keyStore, storeMutex, ::networkEpoch)
    val attachmentUploads = AttachmentUploads(appContext, scope) { get(it.id) === it }
    private val choiceTickets = TmuxChoiceTickets()
    val tmuxMemoryMutex: Mutex get() = storeMutex
    private val trackerScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val tmuxJobs = ConcurrentHashMap<String, Job>()
    // Decode one snapshot for all live sessions. A later session starts with fresh store values.
    private val configurations = combine(hostStore.summaries, networkStore.summaries, keyStore.summaries, ::Triple)
        .shareIn(trackerScope, SharingStarted.WhileSubscribed(replayExpirationMillis = 0), replay = 1)
    private val scrollSetup = settingsStore.tmuxScrollSetup
        .shareIn(trackerScope, SharingStarted.WhileSubscribed(replayExpirationMillis = 0), replay = 1)
    private val _sessions = MutableStateFlow<List<TermSession>>(emptyList())
    val sessions: StateFlow<List<TermSession>> = _sessions.asStateFlow()

    fun open(
        host: HostSummary,
        jumpHost: HostSummary? = null,
        network: NetworkSummary? = null,
        refusal: String? = null,
        carryFrom: TermSession? = null,
        startupCommand: String? = null,
        tmuxIntent: TmuxIntent = TmuxIntent.None,
        rememberEpoch: Long = 0L,
        observeTmux: Boolean = false,
        ephemeral: Boolean = false,
        suppressLogin: Boolean = false,
        sshInsteadOfMosh: Boolean = false,
    ): TermSession {
        val fallbackToSsh = sshInsteadOfMosh && host.useMosh && !host.isTelnet
        val mosh = host.useMosh && !fallbackToSsh
        val id = UUID.randomUUID().toString()
        val nonce = id.replace("-", "")
        val actualIntent = if (refusal == null) tmuxIntent else TmuxIntent.None
        val command = if (refusal != null) null else startupCommand ?: when (actualIntent) {
            is TmuxIntent.Open -> TmuxRemote.open(actualIntent.target, actualIntent.takeOver, clipboardOverride = mosh)
            is TmuxIntent.Restore -> TmuxRemote.restore(actualIntent.name, socketPath = actualIntent.socketPath, clipboardOverride = mosh)
            TmuxIntent.None -> null
        }
        val scopeKey = TmuxScope(TmuxTargetStamp.of(host, jumpHost, network), id, networkEpoch(network?.id))
        val sameTarget = SessionTitlePolicy.sameTarget(carryFrom?.scopeKey, scopeKey,
            sourceTargetChanged = carryFrom?.tmuxState?.value?.targetChanged == true)
        val overrides = SessionTitlePolicy.inherit(carryFrom?.let {
            SessionTitleOverrides(it.customPrefix.value, it.customTitle.value)
        }, sameTarget)
        val base = host.displayName
        // New connections inherit user values only, never another terminal's OSC, directory or pane.
        val title = MutableStateFlow("")
        val custom = MutableStateFlow(overrides.title)
        val prefix = MutableStateFlow(overrides.prefix)
        val display = MutableStateFlow(SessionTitlePolicy.display(prefix.value, custom.value, "", base))
        val alive = MutableStateFlow(true)
        val keepAliveEligible = refusal == null && !ephemeral
        var created: TermSession? = null
        val controller = TerminalController(
            context = appContext,
            onFinished = { exitCode ->
                val session = created
                if (session != null && BackgroundKeepalive.shouldMarkEndedInBackground(
                        dataReady = session.dataReady.value,
                        closedByUser = session.isClosedByUser,
                        exitCode = exitCode,
                        appVisible = TerminalAlerts.appVisible,
                        dataReadyAtElapsedMs = session.dataReadyAtElapsedMs,
                        lastBackgroundedAtElapsedMs = TerminalAlerts.lastBackgroundedAtElapsedMs,
                        lastResumedAtElapsedMs = TerminalAlerts.lastResumedAtElapsedMs,
                        nowElapsedMs = SystemClock.elapsedRealtime(),
                    )
                ) {
                    session.endedInBackground.value = true
                }
                alive.value = false
                session?.endMetadata()
                session?.tmuxCoordinator?.dataEnded()
            },
            // An empty OSC clears the dynamic title; it must not freeze an obsolete fallback name.
            onTitle = { if (alive.value) title.value = it.orEmpty() },
            onDirectory = { created?.onDirectory(it) },
        )
        val onRecovery: (NetworkRecovery) -> Unit = { recovery ->
            created?.let {
                it.recovery.value = recovery
                it.loginNetwork.value = recovery.network.takeIf { recovery.kind == RecoveryKind.LOGIN_NETWORK }
            }
        }
        val observer = nonce.takeIf { !host.isTelnet && (mosh || actualIntent != TmuxIntent.None || observeTmux) }
        val transport = when {
            refusal != null -> RefusedTransport(refusal)
            host.isTelnet -> TelnetTransport(
                host = host, context = appContext, jumpHost = jumpHost, network = network,
                expectedEpoch = scopeKey.networkEpoch, access = connectionAccess, suppressLogin = suppressLogin, onRecovery = onRecovery,
            )
            mosh -> MoshTransport(
                host, appContext, jumpHost, command, network, onRecovery,
                expectedEpoch = scopeKey.networkEpoch, access = connectionAccess, suppressLogin = suppressLogin, observerNonce = observer, tmuxScripts = scripts,
            )
            else -> SshTransport(
                host = host, context = appContext, jumpHost = jumpHost, network = network,
                expectedEpoch = scopeKey.networkEpoch, access = connectionAccess, suppressLogin = suppressLogin, onRecovery = onRecovery, startupCommand = command,
                observerNonce = observer, tmuxScripts = scripts, observeDefaultShell = observeTmux,
            )
        }
        controller.engineId = id
        val session = TerminalSession(transport, 2000, controller, terminalEngineFactory)
        // mosh 只同步屏幕：留在主屏，让画过的内容沉进本地历史，滑动才看得到（见 setMokeIgnoreAltScreen）。
        if (mosh) session.setMokeIgnoreAltScreen(true)
        val ts = TermSession(
            id = id, host = host, controller = controller, session = session, transport = transport,
            jumpHost = jumpHost, network = network,
            scopeKey = scopeKey, sshInsteadOfMosh = fallbackToSsh,
            tmuxIntent = actualIntent, title = title.asStateFlow(), baseTitleState = MutableStateFlow(base),
            customTitle = custom, displayTitleState = display, alive = alive.asStateFlow(),
            startedAt = System.currentTimeMillis(), scripts = scripts,
            problemText = { appContext.tmuxProblemText(it) },
            copyMark = carryFrom?.takeIf { sameTarget }?.let { nextCopyMark(host.id) }, rememberEpoch = rememberEpoch,
            customPrefix = prefix, keepAliveEligible = keepAliveEligible,
        )
        created = ts
        session.sessionStatusText = object : TerminalSession.StatusText {
            override fun connectFailed(reason: String): String {
                ts.connectFailed.value = true
                if (ts.recovery.value == null) ts.recovery.value = NetworkRecovery(RecoveryKind.EDIT_HOST)
                return TerminalSession.statusText.connectFailed(reason)
            }
            override fun sessionEnded(exitCode: Int): String = TerminalSession.statusText.sessionEnded(exitCode)
        }
        val autoPorts = if (host.isTelnet) emptyList() else PortForwards.parsePorts(host.forwardPorts).ports
        val onUp: () -> Unit = {
            ts.dataReadyAtElapsedMs = SystemClock.elapsedRealtime()
            ts.dataReady.value = true
            if (observer != null) scope.launch {
                ts.tmuxCoordinator.refresh()
                ts.negotiatedTerm.value = ts.tmuxState.value.snapshot?.observation?.term
            }
            if (autoPorts.isNotEmpty()) scope.launch(Dispatchers.IO) {
                autoPorts.forEach { ts.forwards?.start(it) }
            }
        }
        when (transport) {
            is SshTransport -> transport.onEstablished = onUp
            is MoshTransport -> transport.onEstablished = onUp
            is TelnetTransport -> transport.onEstablished = onUp
        }
        controller.onAlert = { text, body -> TerminalAlerts.post(appContext, ts.id, ts.displayTitle.value, text, body) }
        controller.isForegroundVisible = { TerminalAlerts.appVisible && TerminalAlerts.visibleSessionId == ts.id }
        controller.canUploadAttachments = { attachmentUploads.canUpload(ts) }
        controller.onAttachments = { uris, announced -> attachmentUploads.offer(ts, uris, announced) }
        controller.onActivity = { ts.lastActivityAt = System.currentTimeMillis() }
        _sessions.update { it + ts }
        trackTmux(ts)
        if (ts.keepAliveEligible) {
            MokeSessionService.ensureRunning(appContext)
        }
        titleJobs[id] = merge(title.map { Unit }, custom.map { Unit }, prefix.map { Unit },
            ts.tmuxState.map { Unit }, alive.map { Unit }, ts.directory.map { Unit })
            .onEach { ts.refreshAutomaticTitle(); refreshDisplayTitles() }.launchIn(scope)
        refreshDisplayTitles()
        return ts
    }

    internal fun routeMatches(ts: TermSession, route: Route): Boolean = TmuxLaunchPolicy.matches(
        ts.scopeKey, route, networkEpoch((route as? Route.Ok)?.network?.id),
    )

    internal fun keepsSshFallback(ts: TermSession, route: Route): Boolean = TmuxLaunchPolicy.keepsSshFallback(
        ts.sshInsteadOfMosh, ts.scopeKey, route, networkEpoch((route as? Route.Ok)?.network?.id),
    )

    internal fun previewRoute(ts: TermSession, route: Route): Route.Ok? =
        (route as? Route.Ok)?.takeIf {
            get(ts.id) === ts && !ts.host.isTelnet && ts.transport !is RefusedTransport && routeMatches(ts, it)
        }

    internal fun updateTmuxRoute(ts: TermSession, route: Route) {
        val matches = routeMatches(ts, route)
        ts.tmuxState.update { old ->
            val observesTarget = ts.usesMosh || ts.host.persistence == SessionPersistence.TMUX ||
                ts.tmuxIntent != TmuxIntent.None || old.snapshot != null || old.lastBinding != null
            old.copy(
                targetChanged = old.targetChanged || (!matches && observesTarget && ts.transport !is RefusedTransport),
                canStartNewConnection = matches && !old.targetChanged && get(ts.id) === ts,
            )
        }
        ts.notePaneState()
    }

    internal suspend fun storedRouteOf(hostId: String): Route = withContext(Dispatchers.IO) {
        resolveRouteSummaries(hostId, hostStore.summaries.first(), networkStore.summaries.first(), keyStore.summaries.first())
    }

    private fun trackTmux(ts: TermSession) {
        tmuxJobs[ts.id] = trackerScope.launch {
            val tracker = SessionTmuxTracker(ts.scopeKey) { state, binding -> setupScroll(ts, state, binding) }
            val routeFlow = configurations.map { (hosts, networks, keys) -> resolveRouteSummaries(ts.host.id, hosts, networks, keys) }
            combine(ts.tmuxState, routeFlow, scrollSetup, ::Triple).collect { (state, route, setup) ->
                if (get(ts.id) !== ts) return@collect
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
        if (selection != null && ts.tmuxCoordinator.validateSelection(selection, requireCurrent = true)) {
            val result = withContext(Dispatchers.IO) {
                val connection = ts.transport as? TmuxConnection
                if (connection == null) null else runCatching {
                    connection.execTmuxOperation(TmuxRemote.guardPeer(
                        ts.scripts, connection.tmuxNonce, connection.tmuxOwnerRequired, binding.server.bootId,
                        TmuxRemote.scrollSetup(binding.session),
                    ))?.let(TmuxRemote::parseOperation)
                }.getOrNull()
            }
            if (result?.ok != true && get(ts.id) === ts) {
                val message = appContext.localized(when (result?.code) {
                    TmuxOperationCode.STALE -> R.string.tmux_session_changed
                    TmuxOperationCode.FAILED -> R.string.tmux_action_failed
                    else -> R.string.tmux_result_unknown
                })
                ts.tmuxState.update { if (it.currentBinding == binding) it.copy(message = message) else it }
            }
        }
    }

    private suspend fun rememberTmux(ts: TermSession, binding: TmuxBinding) {
        storeMutex.withLock {
            val latest = storedRouteOf(ts.host.id)
            if (!isCurrentTmuxChoice(ts) || get(ts.id) !== ts ||
                ts.tmuxState.value.currentBinding != binding || !routeMatches(ts, latest) ||
                ts.host.persistence != SessionPersistence.TMUX) return@withLock
            val saved = (latest as Route.Ok).host
            if (saved.tmuxSessionName == binding.session.name && saved.tmuxTargetStamp == ts.scopeKey.targetStamp) return@withLock
            val result = hostStore.rememberTmux(ts.host, binding.session.name, ts.scopeKey.targetStamp)
            if (result is StoreResult.Failed && result.reason !in setOf(StoreFailure.CONFLICT, StoreFailure.MISSING)) {
                ts.tmuxState.update { it.copy(message = appContext.localized(storeFailureMessage(result.reason))) }
            }
        }
    }

    /** A candidate is not returned to the UI until its coordinator freshly validates its client. */
    fun findReusable(hostId: String, targetStamp: String, target: TmuxSessionRef): TermSession? = _sessions.value.firstOrNull { candidate ->
        TmuxLaunchPolicy.canReuse(hostId, targetStamp, target, candidate.host.id,
            candidate.alive.value, candidate.tmuxState.value)
    }

    fun openTmux(
        source: TermSession,
        target: TmuxSessionRef,
        jumpHost: HostSummary? = null,
        network: NetworkSummary? = null,
        refusal: String? = null,
        detachOthers: Boolean = false,
        host: HostSummary = source.host,
        rememberEpoch: Long = 0L,
    ): TermSession = open(
        host = host, jumpHost = jumpHost, network = network, refusal = refusal,
        tmuxIntent = TmuxIntent.Open(target, detachOthers), rememberEpoch = rememberEpoch,
        sshInsteadOfMosh = source.sshInsteadOfMosh,
    ).also { it.negotiatedTerm.value = source.negotiatedTerm.value }

    /** Only metadata for the exact witnessed incarnation may be shared between local clients. */
    fun renamed(targetStamp: String, target: TmuxSessionRef, newName: String) {
        _sessions.value.filter { it.scopeKey.targetStamp == targetStamp }.forEach { local ->
            local.tmuxCoordinator.renamed(target, newName)
        }
    }

    fun nextTmuxChoice(hostId: String): Long = choiceTickets.issue(hostId)

    fun isCurrentTmuxChoice(session: TermSession): Boolean = choiceTickets.isCurrent(session.host.id, session.rememberEpoch)

    fun claimTmuxChoice(session: TermSession, epoch: Long): Boolean = choiceTickets.claim(session.host.id, epoch) {
        session.rememberEpoch = epoch
    }

    fun networkEpoch(id: String?): Long = id?.let { networkEpochs[it]?.get() } ?: 0L

    fun invalidateTmuxNetwork(id: String) {
        networkEpochs.computeIfAbsent(id) { AtomicLong() }.incrementAndGet()
        val affected = _sessions.value.filter { it.network?.id == id }
        affected.forEach { session ->
            choiceTickets.invalidate(session.host.id, session.rememberEpoch)
            session.tmuxState.update { it.copy(targetChanged = true, canStartNewConnection = false) }
            session.notePaneState()
            // A not-yet-established transport owns no old live terminal to preserve. Stop it now:
            // otherwise a delayed View measurement could bootstrap its old intent on a new identity.
            if (!session.dataReady.value) close(session.id)
        }
    }

    private fun refreshDisplayTitles() {
        val list = _sessions.value
        val titles = SessionTitlePolicy.displayTitles(list.map {
            SessionTitleEntry(it.scopeKey.targetStamp, it.customPrefix.value, it.customTitle.value,
                it.automaticPrefix.value, it.automaticTitle.value, it.copyMark)
        })
        list.zip(titles).forEach { (item, title) -> item.updateDisplayTitle(title) }
    }

    private fun nextCopyMark(hostId: String): String =
        SessionTitlePolicy.nextCopyMark(_sessions.value.filter { it.host.id == hostId }.map { it.copyMark })

    fun get(id: String): TermSession? = _sessions.value.firstOrNull { it.id == id }

    fun reorder(orderedIds: List<String>) {
        _sessions.update { list ->
            commitListOrder(ReorderList.SESSIONS, list.map { it.id }, orderedIds).map { list[it.toInt()] }
        }
    }

    fun close(id: String) {
        val session = get(id) ?: return
        session.markUserClosed()
        session.endMetadata()
        session.tmuxCoordinator.close()
        tmuxJobs.remove(id)?.cancel()
        titleJobs.remove(id)?.cancel()
        session.forwards?.let { scope.launch(Dispatchers.IO) { it.stopAll() } }
        session.controller.onAlert = null
        session.controller.isForegroundVisible = { false }
        session.controller.onAttachments = null
        attachmentUploads.forget(id)
        TerminalAlerts.cancel(appContext, id)
        runCatching { session.session.dispose() }
        _sessions.update { list -> list.filterNot { it.id == id } }
        refreshDisplayTitles()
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
