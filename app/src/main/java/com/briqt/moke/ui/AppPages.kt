package com.briqt.moke.ui

import android.content.Context
import android.widget.Toast
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import com.briqt.moke.R
import com.briqt.moke.data.HostSummary
import com.briqt.moke.data.ListState
import com.briqt.moke.data.NetworkKind
import com.briqt.moke.data.NetworkSummary
import com.briqt.moke.data.summary
import com.briqt.moke.net.NetworkRecovery
import com.briqt.moke.net.RecoveryKind
import com.briqt.moke.terminal.TermSession
import com.briqt.moke.terminal.TmuxSession
import com.briqt.moke.terminal.selectionFor
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/** A sheet that can be opened from any page. */
internal sealed interface AppSheet {
    /** The sessions that are open here. */
    data object Sessions : AppSheet
    data class Remote(val source: TermSession, val over: Boolean) : AppSheet
}

/** What the pages have in common: the model, where the user is, and how a session is opened from there. */
@Stable
internal class AppPages(
    val vm: MokeViewModel, val nav: Navigator, private val scope: CoroutineScope, private val lifecycle: LifecycleOwner, private val context: Context,
) {
    var pending by mutableStateOf<Set<String>>(emptySet())
        private set

    /** The network that is shown over an open document, which keeps its draft underneath. */
    var networkOver: NetworkSummary?
        get() = _networkOver
        set(value) { _networkOver = value.takeUnless { nav.moved } }
    private var _networkOver by mutableStateOf<NetworkSummary?>(null)

    private var raised by mutableStateOf<Pair<Any, AppSheet>?>(null)

    /** What came up from the foot of the window. It belongs to the page that it came up over, and goes with it. */
    var sheet: AppSheet?
        get() = raised?.takeIf { it.first === nav.visit }?.second
        set(value) { raised = value?.let { nav.visit to it } }

    /** The sessions that go on at the host of [source]. [over]: opened from the list of sessions, which it leads back to. */
    fun openRemote(source: TermSession, over: Boolean = false) {
        // The choice that comes up by itself is about the same.
        if (vm.tmuxSheet.value?.source == source.scopeKey || vm.sessions.get(source.id) !== source || source.connectFailed.value) return
        sheet = AppSheet.Remote(source, over)
    }

    /** Opens [session], which the connection of [id] knows, and shows it. Returns whether that worked. */
    suspend fun openRemote(id: String, session: TmuxSession, page: Screen): Boolean {
        val source = vm.sessions.get(id) ?: return false
        // The last look counts, not the one that is on show.
        val state = source.tmuxState.value
        val choice = state.sessions.firstOrNull { it.id == session.id && it.created == session.created }?.let(state::selectionFor)
            ?: return false
        return requestSession("session:$id", page) { vm.openTmuxSession(source, choice) }
    }

    /** The visit of a terminal whose keyboard was put away for something that covers it, and comes back after that. */
    var keyboardAway by mutableStateOf<Any?>(null)

    /** Connects to a host, from the list or from its form once it is saved. Another page or tab ends it, as does dismissing a list that lies over the page. */
    val connector: HostConnector = HostConnector(scope, vm::preflight, { Triple(nav.visit, nav.workspace.tab, nav.workspace.list.over) }) { host ->
        val tab = nav.workspace.tab
        nav.ask { if (nav.workspace.tab == tab) launchSessionRequest("host:${host.id}", nav.screen, context, ::showHost) { vm.openSession(host) } }
    }

    /** Beside the list this is not the user going elsewhere: a host that was tapped since is still to be connected to. */
    private fun showHost(page: Screen) =
        if (nav.room.panes && nav.workspace.list.docked) connector.keep { nav.go(page) } else nav.go(page)

    /**
     * Opens a session and shows it, unless the user went on meanwhile. Returns whether there is one. A draft in [source]
     * is asked for before, and again if there is one by the time the session is there.
     */
    suspend fun requestSession(key: String, source: Screen, show: (Screen) -> Unit = nav::go, open: suspend () -> String?): Boolean {
        if (key in pending || nav.screen !== source) return false
        val visit = nav.visit
        pending = pending + key
        return try {
            nav.clear()
            if (nav.screen !== source || nav.visit !== visit) return false
            val id = open()?.takeIf { it.isNotBlank() } ?: return false
            // A completed connection may remain in the background; neither navigation nor its
            // automatic tmux sheet may replay when the user later visits that connection.
            val stay = { vm.tmuxSessionOpened(id, null) }
            if (!currentCoroutineContext().isActive || nav.screen !== source || nav.visit !== visit) stay()
            else nav.ask(kept = stay) {
                val target = Screen.Terminal(id)
                vm.tmuxSessionOpened(id, target.visit.takeIf { lifecycle.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED) })
                show(target)
            }
            currentCoroutineContext().ensureActive()
            true
        } finally {
            pending = pending - key
        }
    }

    fun launchSessionRequest(key: String, source: Screen, context: Context, show: (Screen) -> Unit = nav::go, open: suspend () -> String?) {
        if (key in pending || nav.screen !== source) return
        val visit = nav.visit
        fun failed() {
            if (nav.screen === source && nav.visit === visit) Toast.makeText(context, R.string.session_connect_failed, Toast.LENGTH_LONG).show()
        }
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                if (!requestSession(key, source, show, open)) failed()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                failed()
            }
        }
    }

    /**
     * Runs [then], unless the app with the other package name has taken over: changes are made there from then on. Asked
     * before anything is closed or let go for the change.
     */
    inline fun change(context: Context, recovery: RecoveryKind = RecoveryKind.EDIT_HOST, then: () -> Unit) {
        if (nav.moved && recovery != RecoveryKind.RETRY && recovery != RecoveryKind.USE_SSH) {
            Toast.makeText(context, R.string.move_moved_body, Toast.LENGTH_LONG).show()
        } else then()
    }

    /** Leaves [page] for where it was opened from, if it is still the one shown. */
    fun leave(page: Screen, back: Screen) {
        if (nav.screen !== page) return
        val session = back.sessionId
        if (session != null && vm.sessions.get(session) == null) nav.change { go(Screen.Home).retain(vm.sessions.sessions.value.map { it.id }, nav.room) }
        else nav.go(back)
    }

    fun editHost(host: HostSummary, back: Screen = nav.screen) = nav.go(Screen.Edit(host.id, back))

    fun recoveryHost(fallback: HostSummary, recovery: NetworkRecovery): HostSummary =
        recovery.targetHostId?.let { id -> ((vm.hostsState.value as? ListState.Ready)?.items ?: vm.hosts.value).firstOrNull { it.id == id } } ?: fallback

    fun editNetwork(recovery: NetworkRecovery, back: Screen = nav.screen) {
        recovery.network?.let { nav.go(Screen.NetworkEdit(it.kind, it.id, back)) }
    }
}

/** 绑定好 ViewModel 的网络表单：网络页路由与主机编辑的全屏层共用。 */
@Composable
internal fun NetworkEditor(vm: MokeViewModel, kind: NetworkKind, id: String?, onClose: (String?) -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val networks by vm.networks.collectAsState()
    val live by vm.networkLive.collectAsState()
    val loginFlows by vm.loginFlows.collectAsState()
    val networksState by vm.networksState.collectAsState()
    val title = if (kind == NetworkKind.TAILSCALE) R.string.network_edit_tailnet else R.string.network_edit_proxy
    EditorRecord(id, title, vm::networkForEditing, { onClose(null) }) { entry ->
        NetworkEditScreen(
            kind = kind,
            initial = entry,
            networks = networks,
            live = live,
            loginFlows = loginFlows,
            hostsUsing = vm::hostsUsing,
            moshHostsUsing = vm::moshHostsUsing,
            liveSessionsUsing = vm::liveSessionsUsing,
            fileNetworks = fileNetworks(vm),
            onWatch = vm::watchNetworks,
            onSave = vm::saveNetwork,
            onLogin = vm::loginTailnet,
            onReopenLogin = { flow -> scope.launch { vm.loginUrlAgain(flow)?.let { openLoginPage(context, it) } } },
            onCancelLogin = vm::cancelLogin,
            onLogout = vm::logoutTailnet,
            onDelete = vm::deleteNetwork,
            onClose = onClose,
            networkState = networksState,
            onRetryNetworks = vm::retryNetworkReads,
        )
    }
}

@Composable
internal fun KeyEditor(vm: MokeViewModel, id: String?, mode: KeyCreateMode, onClose: (String?) -> Unit) {
    val keys by vm.keys.collectAsState()
    val keysState by vm.keysState.collectAsState()
    EditorRecord(id, R.string.key_edit_title, vm::keyForEditing, { onClose(null) }) { entry ->
        KeyEditScreen(
            initial = entry,
            createMode = mode,
            keys = keys,
            keyState = keysState,
            hostsUsing = vm::hostsUsingKey,
            onSave = { draft, editing -> vm.saveKey(draft, editing, entry) },
            onDelete = vm::deleteKey,
            onRetryKeys = vm::retryNetworkReads,
            onClose = onClose,
        )
    }
}

/** 退出、删除、恢复的确认提示据此判断。附件上传没有任务行，只体现在传输的集合里，所以两边都要算。 */
@Composable
internal fun fileNetworks(vm: MokeViewModel): Set<String> {
    val transfers by vm.transfers.networks.collectAsState()
    val pages by vm.filePageNetworks.collectAsState()
    return remember(transfers, pages) { transfers + pages }
}

/** The pages with a draft, which are the same wherever they are opened from. */
@Composable
internal fun EditPage(app: AppPages, page: Screen) {
    val vm = app.vm
    // Another visit is another draft, also of the same page.
    key(app.nav.visit) { when (page) {
        is Screen.Edit -> {
            val hosts by vm.hosts.collectAsState()
            val hostsState by vm.hostsState.collectAsState()
            val networks by vm.networks.collectAsState()
            val networkLive by vm.networkLive.collectAsState()
            val networksState by vm.networksState.collectAsState()
            val keys by vm.keys.collectAsState()
            val keysState by vm.keysState.collectAsState()
            EditorRecord(page.hostId, R.string.host_edit_title, vm::hostForEditing, { app.leave(page, page.back) }) { initial ->
                HostEditScreen(
                    initial = initial,
                    allHosts = hosts,
                    onSave = { vm.saveHost(it, editing = initial != null, original = initial) },
                    onSaved = { host, connect ->
                        app.leave(page, page.back)
                        if (connect) app.connector.open(host.summary())
                    },
                    onCancel = { app.leave(page, page.back) },
                    savedFingerprint = { vm.savedFingerprint(it.summary()) },
                    onClearFingerprint = { host, expected -> vm.clearFingerprint(host.summary(), expected) },
                    networks = networks,
                    networkLive = networkLive,
                    networkState = networksState,
                    hostStoreState = hostsState,
                    onRetryNetworks = vm::retryNetworkReads,
                    networkEditor = { kind, entry, onClose -> NetworkEditor(vm, kind, entry?.id, onClose) },
                    keys = keys,
                    keyState = keysState,
                    keyEditor = { entry, mode, onClose -> KeyEditor(vm, entry?.id, mode, onClose) },
                    loadDevices = vm::tailnetDevices,
                    // What was filled in is asked for first. Coming back leads to an empty form.
                    onImport = { app.nav.ask { app.nav.go(Screen.SshImport(page)) } },
                )
            }
        }
        is Screen.NetworkEdit -> NetworkEditor(vm, page.kind, page.entryId) { app.leave(page, page.back) }
        is Screen.KeyEdit -> KeyEditor(vm, page.entryId, page.createMode) { app.leave(page, page.back) }
        is Screen.SshImport -> SshImportScreen(
            read = vm::previewSshConfig,
            onImport = vm::importSshConfig,
            onImported = { done ->
                if (done.keys.isEmpty()) app.nav.change { showHosts(app.nav.room) }
                else app.nav.go(Screen.SshImportKeys(done.added.size + done.updated.size, done.keys))
            },
            onLeave = { app.leave(page, page.back) },
        )
        is Screen.SshImportKeys -> {
            val hosts by vm.hosts.collectAsState()
            val keys by vm.keys.collectAsState()
            val keysState by vm.keysState.collectAsState()
            SshImportKeysScreen(
                count = page.count,
                uses = page.keys,
                hosts = hosts,
                keys = keys,
                keyState = keysState,
                onUse = vm::useKey,
                keyEditor = { mode, onClose -> KeyEditor(vm, null, mode, onClose) },
                onRetryKeys = vm::retryNetworkReads,
                onLeave = { app.nav.change { showHosts(app.nav.room) } },
            )
        }
        else -> Unit
    } }
}
