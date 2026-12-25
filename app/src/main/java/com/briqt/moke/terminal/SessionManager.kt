package com.briqt.moke.terminal

import android.content.Context
import android.os.SystemClock
import com.briqt.moke.MokeApplication
import com.briqt.moke.core.uniffi.HostKeys
import com.briqt.moke.core.uniffi.OperationId
import com.briqt.moke.core.uniffi.ProgramStatus
import com.briqt.moke.core.uniffi.StoreEdit
import com.briqt.moke.core.uniffi.ReorderList
import com.briqt.moke.core.uniffi.SessionTitleEntry
import com.briqt.moke.core.uniffi.TmuxView
import com.briqt.moke.core.uniffi.SessionTmuxPresence
import com.briqt.moke.core.uniffi.commitListOrder
import com.briqt.moke.core.uniffi.EffectiveTarget
import com.briqt.moke.core.uniffi.sameConnectionTarget
import com.briqt.moke.data.ConnectionAccess
import com.briqt.moke.data.HostSummary
import com.briqt.moke.data.HostStore
import com.briqt.moke.data.KeyStore
import com.briqt.moke.data.NetworkSummary
import com.briqt.moke.data.NetworkStore
import com.briqt.moke.data.Route
import com.briqt.moke.data.SettingsStore
import com.briqt.moke.data.TelnetBackspace
import com.briqt.moke.data.TelnetCharset
import com.briqt.moke.data.TmuxTargetStamp
import com.briqt.moke.data.kernel.StoredRoute
import com.briqt.moke.data.kernel.routeOf
import com.briqt.moke.data.routeSpec
import com.briqt.moke.localized
import com.briqt.moke.net.NetworkRecovery
import com.briqt.moke.net.RecoveryKind
import com.briqt.moke.terminal.attach.AttachmentInputTracker
import com.briqt.moke.terminal.attach.AttachmentStatus
import com.briqt.moke.terminal.attach.AttachmentUploads
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChangedBy
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext

/** Text for a session. [returned] is set when it was sent and did not get through, until it is shown again. */
data class Draft(val text: String = "", val returned: Boolean = false)

/** A program asked for the user while nobody was looking: in its own [words], or null when it only rang the bell. */
data class Attention(val words: String?)

/** The connection and scrollback outlive their currently attached Android view. */
class TermSession internal constructor(
    val id: String,
    val host: HostSummary,
    val controller: TerminalController,
    internal val session: HostTerminalSession,
    internal val transport: KernelTerminal,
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
    bindTmux: (TermSession) -> RustTmuxSession,
    val copyMark: String? = null,
    val customPrefix: MutableStateFlow<String?> = MutableStateFlow(null),
    val keepAliveEligible: Boolean = true,
    internal val fileBinding: OperationId? = null,
    /** The host is set to mosh, but this session was opened over SSH because the server has no mosh-server. */
    val sshInsteadOfMosh: Boolean = false,
) {
    /** Latest batch of files pasted or shared into this session; null when nothing to show. */
    val attachments = MutableStateFlow<AttachmentStatus?>(null)
    /** What is written in the text box and not sent yet. It outlives the page. */
    val draft = MutableStateFlow(Draft())
    internal val attachmentInputTracker = AttachmentInputTracker(tmuxIntent != TmuxIntent.None) { revision ->
        transport.paneChanged(revision)
    }
    private val userInputs = AtomicLong()
    /** Counts the user's own keyboard, extra-key, composer and paste input, never protocol replies. */
    val userInputCount: Long get() = userInputs.get()
    fun noteUserInput() {
        userInputs.incrementAndGet()
        session.emulator?.inputChanged()
    }

    /** Whether this session's transport is mosh; [host] keeps the saved settings that bind authentication. */
    val usesMosh: Boolean get() = host.useMosh && !sshInsteadOfMosh
    /** Protocol label for this session, which may differ from the saved host after an SSH fallback. */
    val protocol: String get() = if (sshInsteadOfMosh) "SSH" else host.protocol

    /** Where this session was opened to. The paths it shows belong there, whatever its host says now. */
    internal val target = EffectiveTarget(host.routeSpec(), jumpHost?.routeSpec(), network?.routeSpec())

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
    val dataReady = MutableStateFlow(false)
    @Volatile internal var dataReadyAtElapsedMs: Long = -1L
    val connectFailed = MutableStateFlow(false)
    /** The connection was lost after it had come up, unlike when the remote shell exits. */
    val disconnected = MutableStateFlow(false)
    /** Whether or not notifications are on. [SessionManager.seen] and the end of the session clear it. */
    val attention = MutableStateFlow<Attention?>(null)
    /** It asked for the user once when the system let no notification through. */
    val unheard = MutableStateFlow(false)
    val endedInBackground = MutableStateFlow(false)
    /** It ended in the background after the system had kept this app from its network. */
    val endedByRestraint = MutableStateFlow(false)
    private val closedByUser = CompletableDeferred<Unit>()
    internal val isClosedByUser: Boolean get() = closedByUser.isCompleted
    internal val onUserClose get() = closedByUser.onAwait
    internal fun markUserClosed(): Boolean = closedByUser.complete(Unit)
    val recovery = MutableStateFlow<NetworkRecovery?>(null)
    val loginNetwork = MutableStateFlow<NetworkSummary?>(null)
    private val telnetCharsetState = MutableStateFlow(host.telnetCharset)
    private val telnetBackspaceState = MutableStateFlow(host.telnetBackspace)
    val telnetCharset: StateFlow<TelnetCharset> = telnetCharsetState.asStateFlow()
    val telnetBackspace: StateFlow<TelnetBackspace> = telnetBackspaceState.asStateFlow()
    val forwards: PortForwards? = (transport as? KernelForwardSource)?.let { PortForwards(KernelForwardBackend(it)) }
    internal val tmux = bindTmux(this)
    val tmuxState: StateFlow<TmuxUiState> = tmux.state
    val tmuxShown: StateFlow<TmuxUiState> = tmux.shown

    /** Tells the terminal which pane directory, if any, a just published tmux state can vouch for. */
    internal fun notePaneSample(view: TmuxView) {
        val observed = view.pane?.sample()?.takeIf { it.binding.scope == scopeKey }
        val managed = tmuxIntent != TmuxIntent.None || view.lastBinding != null || view.presence is SessionTmuxPresence.Attached
        attachmentInputTracker.observe(observed, managed, view.targetChanged)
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
        (transport as? TelnetControls)?.setCharset(charset)
    }

    fun setTelnetBackspace(backspace: TelnetBackspace) {
        telnetBackspaceState.value = backspace
        (transport as? TelnetControls)?.setBackspace(backspace)
    }

    internal fun onDirectory(rawUri: String) {
        metadata.update(tmuxState.value, alive.value)
        metadata.onDirectory(rawUri)
    }
    /**
     * Whether this session needs the application kept alive. Until its page first opens it has no connection, only a
     * place in the list, which is worth a service while the user is here to open it and not after they left.
     */
    internal fun needsKeepAlive(appVisible: Boolean): Boolean =
        keepAliveEligible && alive.value && (session.started.value || appVisible)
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
}

/** Application-owned terminal connections, with no name/ID based guesses about their tmux client. */
class SessionManager internal constructor(
    context: Context,
    private val hostStore: HostStore,
    private val networkStore: NetworkStore,
    private val keyStore: KeyStore,
    settingsStore: SettingsStore,
    storeMutex: Mutex,
) {
    private val appContext = context.applicationContext
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val sessionJobs = ConcurrentHashMap<String, Job>()
    private var epochRoot: OperationId? = null
    private val networkEpochs = mutableMapOf<String, Long>()
    internal val connectionAccess = ConnectionAccess(::networkEpoch) { names ->
        (appContext as MokeApplication).kernelStores.view(*names, wait = true)
    }
    val attachmentUploads = AttachmentUploads(appContext, scope) { get(it.id) === it }
    private val _sessions = MutableStateFlow<List<TermSession>>(emptyList())
    val sessions: StateFlow<List<TermSession>> = _sessions.asStateFlow()
    internal val tmux = KernelTmuxBackend(this, appContext, hostStore, networkStore, keyStore, settingsStore, storeMutex)
    @OptIn(ExperimentalCoroutinesApi::class)
    private val restraint = BackgroundRestraint(appContext, scope, _sessions.flatMapLatest { list ->
        combine(list.filter { it.keepAliveEligible }.map { it.alive } + flowOf(false)) { alive -> alive.any { it } }
    })

    fun open(
        host: HostSummary,
        jumpHost: HostSummary? = null,
        network: NetworkSummary? = null,
        networkEpoch: Long,
        refusal: String? = null,
        carryFrom: TermSession? = null,
        startupCommand: String? = null,
        tmuxIntent: TmuxIntent = TmuxIntent.None,
        rememberEpoch: Long = 0L,
        observeTmux: Boolean = false,
        ephemeral: Boolean = false,
        suppressLogin: Boolean = false,
        sshInsteadOfMosh: Boolean = false,
        temporaryObserver: Boolean = false,
        /** Where the terminal that asked for this one is. This one connects there or not at all. */
        server: HostKeys? = null,
    ): TermSession {
        if (temporaryObserver) require(ephemeral && observeTmux && host.forwardPorts.isBlank() && suppressLogin)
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
        val scopeKey = TmuxScope(TmuxTargetStamp.of(host, jumpHost, network), id, networkEpoch)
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
                if (session != null && exitCode < 0 && !session.controller.engineFailed.value) {
                    session.connectFailed.value = true
                    if (session.recovery.value == null) session.recovery.value = NetworkRecovery(RecoveryKind.EDIT_HOST)
                } else if (exitCode != 0) session?.disconnected?.value = true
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
                    restraint.ended { session.endedByRestraint.value = true }
                }
                alive.value = false
                session?.attention?.value = null
                session?.endMetadata()
                session?.tmux?.dataEnded()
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
        val autoPorts = if (host.isTelnet) emptyList() else PortForwards.parsePorts(host.forwardPorts).ports
        val transport: KernelTerminal = when {
            refusal != null -> RefusedTransport(appContext, refusal)
            host.isTelnet -> telnetTransport(host, jumpHost, network, scopeKey.networkEpoch, suppressLogin, onRecovery)
            mosh -> moshTransport(host, jumpHost, network, scopeKey.networkEpoch, suppressLogin, onRecovery, command, observer, autoPorts, server)
            else -> sshTransport(host, jumpHost, network, scopeKey.networkEpoch, suppressLogin, onRecovery, command, observer, observeTmux, autoPorts, server)
        }
        controller.engineId = id
        val session = HostTerminalSession(transport, controller)
        val ts = TermSession(
            id = id, host = host, controller = controller, session = session, transport = transport,
            jumpHost = jumpHost, network = network,
            scopeKey = scopeKey, sshInsteadOfMosh = fallbackToSsh,
            tmuxIntent = actualIntent, title = title.asStateFlow(), baseTitleState = MutableStateFlow(base),
            customTitle = custom, displayTitleState = display, alive = alive.asStateFlow(),
            startedAt = System.currentTimeMillis(),
            bindTmux = { tmux.bind(it, rememberEpoch) },
            copyMark = carryFrom?.takeIf { sameTarget }?.let { nextCopyMark(host.id) },
            customPrefix = prefix, keepAliveEligible = keepAliveEligible, fileBinding = fileBinding(),
        )
        created = ts
        val onUp: () -> Unit = {
            ts.dataReadyAtElapsedMs = SystemClock.elapsedRealtime()
            ts.dataReady.value = true
            tmux.ready(ts)
        }
        transport.onEstablished = onUp
        controller.isForegroundVisible = { TerminalAlerts.appVisible && TerminalAlerts.visibleSessionId == ts.id }
        controller.onAlert = { title, body ->
            // A program that reports its state says there when it wants the user.
            if (ts.transport.program.value == null && !controller.isForegroundVisible()) {
                ts.attention.value = Attention(listOf(body, title).firstOrNull { !it.isNullOrBlank() })
                if (TerminalAlerts.lacksPermission(appContext)) ts.unheard.value = true
                TerminalAlerts.post(appContext, ts.id, ts.displayTitle.value, title, body)
            }
        }
        controller.canUploadAttachments = { attachmentUploads.canUpload(ts) }
        controller.onAttachments = { uris, announced -> attachmentUploads.offer(ts, uris, announced) }
        controller.onActivity = { ts.lastActivityAt = System.currentTimeMillis() }
        // An observation-only connection is handed off separately before its first measurement.
        if (temporaryObserver) return ts
        session.onStart = { MokeSessionService.ensureRunning(appContext) }
        tmux.beforePublish(ts)
        _sessions.update { it + ts }
        tmux.registered(ts)
        tmux.orderChanged(_sessions.value.map { it.id })
        if (ts.keepAliveEligible) {
            MokeSessionService.ensureRunning(appContext)
        }
        val titles = merge(title.map { Unit }, custom.map { Unit }, prefix.map { Unit },
            ts.tmuxShown.map { Unit }, alive.map { Unit }, ts.directory.map { Unit })
            .onEach { ts.refreshAutomaticTitle(); refreshDisplayTitles() }
        val reports = transport.program.distinctUntilChangedBy { it?.copy(app = "", title = "") }.onEach { reported(ts, it) }
        sessionJobs[id] = scope.launch { titles.launchIn(this); reports.launchIn(this) }
        refreshDisplayTitles()
        return ts
    }

    /** Tells of a program that wants the user, is done or has failed while nobody looks, until it says something else. */
    private fun reported(ts: TermSession, program: ProgramStatus?) {
        if (program != null) ts.attention.value = null
        val news = sessionNews(program, null, null)
        when (news.mark) {
            null, SessionMark.WORKING -> TerminalAlerts.withdraw(appContext, ts.id)
            else -> if (!ts.controller.isForegroundVisible()) {
                if (news.mark == SessionMark.WANTED && TerminalAlerts.lacksPermission(appContext)) ts.unheard.value = true
                TerminalAlerts.post(appContext, ts.id, ts.displayTitle.value, program?.title, news.words ?: news.label?.let { appContext.localized(it) })
            }
        }
    }

    private fun telnetTransport(
        host: HostSummary, jumpHost: HostSummary?, network: NetworkSummary?, epoch: Long, suppressLogin: Boolean,
        onRecovery: (NetworkRecovery) -> Unit,
    ): KernelTransport = KernelTelnetTransport(
        host = host, context = appContext, jumpHost = jumpHost, network = network,
        expectedEpoch = epoch, access = connectionAccess, suppressLogin = suppressLogin, onRecovery = onRecovery,
    )

    private fun moshTransport(
        host: HostSummary, jumpHost: HostSummary?, network: NetworkSummary?, epoch: Long, suppressLogin: Boolean,
        onRecovery: (NetworkRecovery) -> Unit, command: String?, observer: String?, autoForward: List<Int>,
        server: HostKeys?,
    ): KernelTransport = KernelMoshTransport(
        host = host, context = appContext, jumpHost = jumpHost, network = network, onRecovery = onRecovery,
        startupCommand = command, observerNonce = observer, suppressLogin = suppressLogin,
        access = connectionAccess, expectedEpoch = epoch, autoForward = autoForward, server = server,
    )

    private fun sshTransport(
        host: HostSummary, jumpHost: HostSummary?, network: NetworkSummary?, epoch: Long, suppressLogin: Boolean,
        onRecovery: (NetworkRecovery) -> Unit, command: String?, observer: String?, observeTmux: Boolean,
        autoForward: List<Int>, server: HostKeys?,
    ): KernelTransport = KernelSshTransport(
        host = host, context = appContext, jumpHost = jumpHost, network = network,
        expectedEpoch = epoch, access = connectionAccess, suppressLogin = suppressLogin, onRecovery = onRecovery, startupCommand = command,
        observerNonce = observer, observeDefaultShell = observeTmux, autoForward = autoForward, server = server,
    )

    internal fun routeMatches(ts: TermSession, saved: StoredRoute): Boolean =
        TmuxLaunchPolicy.matches(ts.scopeKey, saved.route, saved.epoch)

    internal fun keepsSshFallback(ts: TermSession, saved: StoredRoute): Boolean =
        TmuxLaunchPolicy.keepsSshFallback(ts.sshInsteadOfMosh, ts.scopeKey, saved.route, saved.epoch)

    internal fun previewRoute(
        ts: TermSession, route: Route, epoch: Long = networkEpoch((route as? Route.Ok)?.network?.id),
    ): Route.Ok? = (route as? Route.Ok)?.takeIf {
        get(ts.id) === ts && !ts.host.isTelnet && ts.transport !is RefusedTransport &&
            TmuxLaunchPolicy.matches(ts.scopeKey, it, epoch) &&
            sameConnectionTarget(ts.target, EffectiveTarget(it.host.routeSpec(), it.jump?.routeSpec(), it.network?.routeSpec()))
    }

    internal suspend fun storedRouteOf(hostId: String, wait: Boolean = false): StoredRoute =
        (appContext as MokeApplication).kernelStores.routeOf(hostId, wait)

    suspend fun nextTmuxChoice(hostId: String): Long = tmux.issue(hostId)

    internal fun bindEpochs(root: OperationId?) = synchronized(networkEpochs) {
        epochRoot = root
        networkEpochs.clear()
    }

    internal fun fileBinding(): OperationId? = synchronized(networkEpochs) { epochRoot }

    fun networkEpoch(id: String?): Long = synchronized(networkEpochs) { networkEpochs[id] ?: 0L }

    internal fun applyNetworkEpoch(
        root: OperationId, id: String, epoch: Long,
        invalidate: (OperationId, String, Long) -> Unit = tmux::invalidateNetwork,
    ): Boolean {
        synchronized(networkEpochs) {
            if (root != epochRoot) return false
            if (epoch <= (networkEpochs[id] ?: 0L)) return true
            networkEpochs[id] = epoch
        }
        invalidate(root, id, epoch)
        return true
    }

    suspend fun invalidateTmuxNetwork(id: String): Boolean = withContext(NonCancellable) {
        val stores = (appContext as MokeApplication).kernelStores
        stores.submit(StoreEdit.EpochAdvance(id)).epoch != null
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
        tmux.orderChanged(_sessions.value.map { it.id })
    }

    /** The user is looking at session [id]: neither its row nor a notification asks for them any more. */
    fun seen(id: String) {
        get(id)?.attention?.value = null
        TerminalAlerts.cancel(appContext, id)
    }

    fun close(id: String) {
        val session = get(id) ?: return
        dispose(session, notifyBackend = true)
    }

    internal fun dispose(session: TermSession, notifyBackend: Boolean = false) {
        if (!session.markUserClosed()) return
        val id = session.id
        session.endMetadata()
        if (notifyBackend) tmux.close(session)
        sessionJobs.remove(id)?.cancel()
        session.forwards?.let { scope.launch(Dispatchers.IO) { it.stopAll() } }
        session.controller.onAlert = null
        session.controller.isForegroundVisible = { false }
        session.controller.onAttachments = null
        attachmentUploads.forget(id)
        seen(id)
        runCatching { session.session.dispose() }
        if (get(id) === session) {
            _sessions.update { list -> list.filterNot { it === session } }
            tmux.orderChanged(_sessions.value.map { it.id })
            refreshDisplayTitles()
        }
    }
}
