package com.briqt.moke.ui

import androidx.activity.compose.BackHandler
import androidx.core.net.toUri
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import com.briqt.moke.terminal.TerminalAlerts
import androidx.compose.ui.platform.LocalContext
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import kotlinx.coroutines.launch
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.CancellationException
import androidx.compose.runtime.setValue
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.ui.Alignment
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.viewmodel.compose.viewModel
import com.briqt.moke.R
import com.briqt.moke.terminal.HostKeyChangePrompt
import com.briqt.moke.terminal.HostKeyPrompt
import com.briqt.moke.terminal.TailscaleSshAuth
import com.briqt.moke.ui.theme.MokeMono
import com.briqt.moke.data.HostSummary
import com.briqt.moke.data.StoreFailure
import com.briqt.moke.data.StoreResult
import com.briqt.moke.data.summary
import com.briqt.moke.data.ListState
import com.briqt.moke.data.NetworkKind
import com.briqt.moke.data.NetworkSummary
import com.briqt.moke.data.KeyboardMode
import com.briqt.moke.data.ThemeMode
import com.briqt.moke.terminal.Tmux
import com.briqt.moke.terminal.TmuxSelection
import com.briqt.moke.net.NetworkRecovery
import com.briqt.moke.net.RecoveryKind

/** 底部导航分区。 */
enum class HomeTab { Connections, Sessions, Settings }

/**
 * 极简导航（v0.1 不引入 navigation-compose）：Home（底部三分区）为根，
 * 终端/编辑/外观/字体/关于为其上的全屏页，用状态切换。
 */
sealed interface Screen {
    data object Home : Screen
    data class Edit(val hostId: String?, val back: Screen = Home) : Screen
    data class Terminal(val sessionId: String, val visit: Any = Any()) : Screen
    data object Appearance : Screen
    data object TerminalSettings : Screen
    data object ExtraKeysSettings : Screen
    data object Fonts : Screen
    data object About : Screen
    data object Licenses : Screen
    data class Diagnostics(val initialReportId: String? = null, val back: Screen = About) : Screen

    /** 设置 → 网络（tailnet 与代理）。 */
    data object Networks : Screen

    /** 设置 → 密钥（SSH 私钥管理与本机生成）。 */
    data object Keys : Screen

    /** 设置 → 同步（WebDAV 配置网盘）及其 WebDAV 设置页、单个备份的详情页。 */
    data object Sync : Screen
    data object SyncSetup : Screen
    /** [visit] identifies one opening of the detail page; a restore result is shown only to the same visit. */
    data class SyncBackup(
        val backup: com.briqt.moke.sync.RemoteBackup,
        val visit: String = java.util.UUID.randomUUID().toString(),
    ) : Screen

    /** Resolve the saved row only inside the editor. */
    data class NetworkEdit(val kind: NetworkKind, val entryId: String?, val back: Screen) : Screen
    data class KeyEdit(val entryId: String?, val createMode: KeyCreateMode = KeyCreateMode.GENERATE, val back: Screen = Keys) : Screen

    /**
     * 远端文件页。[sessionId] 非空表示关联到指定终端会话（可把路径发回该终端），
     * [back] 记录离开文件页时的显式返回落点。
     */
    data class Files(val hostId: String, val sessionId: String?, val back: Screen = Home) : Screen
    sealed interface FileViewer : Screen {
        val hostId: String
        val parent: Screen

        data class FromFiles(override val parent: Files) : FileViewer {
            override val hostId: String get() = parent.hostId
        }
        data class FromTerminal(override val hostId: String, override val parent: Terminal, val path: String) : FileViewer
    }
}

@Composable
fun MokeApp(vm: MokeViewModel = viewModel()) {
    var screen by remember { mutableStateOf<Screen>(Screen.Home) }
    val pickAttachments = rememberAttachmentPicker(vm) { screen as? Screen.Terminal }
    var homeTab by remember { mutableStateOf(HomeTab.Connections) }
    val navigationScope = rememberCoroutineScope()
    val lifecycleOwner = LocalLifecycleOwner.current
    var pendingFilesReturn by remember { mutableStateOf<Pair<Screen, Job>?>(null) }
    LaunchedEffect(screen) {
        pendingFilesReturn?.takeIf { it.first !== screen }?.let { pending ->
            pendingFilesReturn = null
            pending.second.cancel()
        }
    }

    val hosts by vm.hosts.collectAsState()
    val hostsState by vm.hostsState.collectAsState()
    val syncSettings by vm.syncSettings.collectAsState()
    val restoreRun by vm.restoreRun.collectAsState()
    val restoredLanguagePending by vm.restoredLanguagePending.collectAsState()
    val activityContext = LocalContext.current
    // Apply a restored language once the backup page is left, whichever way it was left.
    LaunchedEffect(screen is Screen.SyncBackup, restoredLanguagePending) {
        if (restoredLanguagePending && screen !is Screen.SyncBackup && vm.consumeRestoredLanguage()) {
            (activityContext as? android.app.Activity)?.recreate()
        }
    }
    val backupOp by vm.backupOp.collectAsState()
    val syncSubtitle = when (val state = syncSettings) {
        MokeViewModel.SyncSettingsState.Loading -> ""
        is MokeViewModel.SyncSettingsState.Ready -> syncSummary(state.settings)
        is MokeViewModel.SyncSettingsState.Unreadable -> stringResource(R.string.sync_config_unreadable)
    }
    val settingsStartedOver by vm.settingsStartedOver.collectAsState()
    val networksState by vm.networksState.collectAsState()
    val keys by vm.keys.collectAsState()
    val keysState by vm.keysState.collectAsState()
    val credentialsUnreadable by vm.credentialsUnreadable.collectAsState()
    val sessions by vm.sessions.sessions.collectAsState()
    val hostGroupOrder by vm.hostGroupOrder.collectAsState()
    val hostCollapsedGroups by vm.hostCollapsedGroups.collectAsState()
    val sessionGroupBy by vm.sessionGroupBy.collectAsState()
    val sessionSortBy by vm.sessionSortBy.collectAsState()
    val sessionGroupOrder by vm.sessionGroupOrder.collectAsState()
    val sessionCollapsedGroups by vm.sessionCollapsedGroups.collectAsState()
    val schemeId by vm.colorSchemeId.collectAsState()
    val lightSchemeId by vm.lightColorSchemeId.collectAsState()
    val schemeFollowsTheme by vm.schemeFollowsTheme.collectAsState()
    val effectiveSchemeId by vm.effectiveSchemeId.collectAsState()
    val primaryFontId by vm.primaryFontId.collectAsState()
    val fallbackFontId by vm.fallbackFontId.collectAsState()
    val fontCatalog by vm.fontCatalog.collectAsState()
    val fontStates by vm.fontStates.collectAsState()
    val importError by vm.importError.collectAsState()
    val importing by vm.importing.collectAsState()
    val importSuccess by vm.importSuccess.collectAsState()
    val fontSizeSp by vm.fontSizeSp.collectAsState()
    val lineSpacing by vm.lineSpacing.collectAsState()
    val letterSpacing by vm.letterSpacing.collectAsState()
    val cursorStyle by vm.cursorStyle.collectAsState()
    val cursorBlink by vm.cursorBlink.collectAsState()
    val extraKeysVisible by vm.extraKeysVisible.collectAsState()
    val extraKeysLayout by vm.extraKeysLayout.collectAsState()
    val themeMode by vm.themeMode.collectAsState()
    val dynamicColor by vm.dynamicColor.collectAsState()
    val keyboardMode by vm.keyboardMode.collectAsState()
    val confirmClose by vm.confirmCloseSession.collectAsState()
    val keepScreenOn by vm.keepScreenOn.collectAsState()
    val backgroundWakeLock by vm.backgroundWakeLock.collectAsState()
    val autoTrustNewHostKey by vm.autoTrustNewHostKey.collectAsState()
    val terminalAlerts by vm.terminalAlerts.collectAsState()
    val hostKeyRequest by vm.hostKeyRequest.collectAsState()
    val hostKeyChange by vm.hostKeyChange.collectAsState()
    val sshAuthRequests by TailscaleSshAuth.pending.collectAsState()
    val tmuxScrollSetup by vm.tmuxScrollSetup.collectAsState()
    val tmuxSheetRequest by vm.tmuxSheet.collectAsState()
    val includePrerelease by vm.includePrerelease.collectAsState()
    val updateInfo by vm.updateInfo.collectAsState()
    val crashReports by vm.crashReports.collectAsState()
    val pendingExitPrompt by vm.pendingExitPrompt.collectAsState()
    val openSessionsRequest by vm.openSessionsRequest.collectAsState()
    val filesStateTop by vm.filesState.collectAsState()
    val fileViewerState by vm.fileViewerState.collectAsState()
    val allTransferTasks by vm.transfers.tasks.collectAsState()
    // 退出、删除、恢复的确认提示据此判断。附件上传没有任务行，只体现在这个集合里，所以必须订阅。
    val transferNetworks by vm.transfers.networks.collectAsState()
    val filePageNetwork by vm.filePageNetwork.collectAsState()
    val fileNetworks = remember(transferNetworks, filePageNetwork) { transferNetworks + setOfNotNull(filePageNetwork) }
    val activeFilesHostId = when (val cur = screen) {
        is Screen.Files -> cur.hostId
        is Screen.FileViewer -> cur.hostId
        else -> filesStateTop.host?.id
    }
    val transferBarVisit = rememberTransferBarVisitState(activeFilesHostId, allTransferTasks)
    val filesListState = remember(filesStateTop.host?.id, filesStateTop.path) {
        androidx.compose.foundation.lazy.LazyListState()
    }
    val networks by vm.networks.collectAsState()
    val networkLive by vm.networkLive.collectAsState()
    val loginFlows by vm.loginFlows.collectAsState()
    val loginPages by vm.loginPages.collectAsState()
    val networkNotice by vm.networkNotice.collectAsState()
    val context = LocalContext.current
    val sessionConnectFailed by rememberUpdatedState(stringResource(R.string.session_connect_failed))
    /** The network shown over an open document, which keeps its draft underneath. */
    var networkOverDocument by remember(screen) { mutableStateOf<NetworkSummary?>(null) }
    val documentBusy = screen is Screen.FileViewer && (fileViewerState.unsaved || fileViewerState.saving || networkOverDocument != null)
    val navigationVisit = remember(screen, homeTab) { Any() }
    LaunchedEffect(screen, homeTab) {
        val crumb = when (screen) {
            is Screen.Home -> when (homeTab) {
                HomeTab.Connections -> com.briqt.moke.diag.Breadcrumb.HOME_CONNECTIONS
                HomeTab.Sessions -> com.briqt.moke.diag.Breadcrumb.HOME_SESSIONS
                HomeTab.Settings -> com.briqt.moke.diag.Breadcrumb.HOME_SETTINGS
            }
            is Screen.Edit -> com.briqt.moke.diag.Breadcrumb.HOST_EDIT
            is Screen.Terminal -> com.briqt.moke.diag.Breadcrumb.TERMINAL
            is Screen.Appearance -> com.briqt.moke.diag.Breadcrumb.APPEARANCE
            is Screen.TerminalSettings -> com.briqt.moke.diag.Breadcrumb.TERMINAL_SETTINGS
            is Screen.ExtraKeysSettings -> com.briqt.moke.diag.Breadcrumb.EXTRA_KEYS_SETTINGS
            is Screen.Fonts -> com.briqt.moke.diag.Breadcrumb.FONTS
            is Screen.About, is Screen.Licenses -> com.briqt.moke.diag.Breadcrumb.ABOUT
            is Screen.Diagnostics -> com.briqt.moke.diag.Breadcrumb.DIAGNOSTICS
            is Screen.Networks -> com.briqt.moke.diag.Breadcrumb.NETWORKS
            is Screen.NetworkEdit -> com.briqt.moke.diag.Breadcrumb.NETWORK_EDIT
            is Screen.Keys -> com.briqt.moke.diag.Breadcrumb.KEYS
            is Screen.KeyEdit -> com.briqt.moke.diag.Breadcrumb.KEY_EDIT
            is Screen.Sync -> com.briqt.moke.diag.Breadcrumb.SYNC
            is Screen.SyncSetup -> com.briqt.moke.diag.Breadcrumb.SYNC_SETUP
            is Screen.SyncBackup -> com.briqt.moke.diag.Breadcrumb.SYNC_BACKUP
            is Screen.Files -> com.briqt.moke.diag.Breadcrumb.FILES
            is Screen.FileViewer -> com.briqt.moke.diag.Breadcrumb.FILE_VIEWER
        }
        com.briqt.moke.diag.CrashBreadcrumbs.record(crumb, context.applicationContext)
    }
    val activeNavigationVisit by rememberUpdatedState(navigationVisit)
    var pendingConnections by remember { mutableStateOf<Set<String>>(emptySet()) }

    suspend fun requestSession(key: String, source: Screen, open: suspend () -> String?): Boolean {
        if (key in pendingConnections || screen !== source) return false
        val sourceTab = homeTab
        val sourceVisit = activeNavigationVisit
        pendingConnections = pendingConnections + key
        return try {
            val id = open()?.takeIf { it.isNotBlank() } ?: return false
            var navigated = false
            try {
                currentCoroutineContext().ensureActive()
                // A completed connection may remain in the background; neither navigation nor its
                // automatic tmux sheet may replay when the user later visits that connection.
                if (screen === source && activeNavigationVisit === sourceVisit && (source !is Screen.Home || homeTab == sourceTab)) {
                    val target = Screen.Terminal(id)
                    vm.tmuxSessionOpened(id, target.visit.takeIf { lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED) })
                    screen = target
                    navigated = true
                }
            } finally {
                if (!navigated) vm.tmuxSessionOpened(id, null)
            }
            true
        } finally {
            pendingConnections = pendingConnections - key
        }
    }

    fun launchSessionRequest(key: String, source: Screen, open: suspend () -> String?) {
        if (key in pendingConnections || screen !== source) return
        val sourceTab = homeTab
        val sourceVisit = activeNavigationVisit
        navigationScope.launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                val opened = requestSession(key, source, open)
                if (!opened && screen === source && activeNavigationVisit === sourceVisit && (source !is Screen.Home || homeTab == sourceTab)) {
                    android.widget.Toast.makeText(context, sessionConnectFailed, android.widget.Toast.LENGTH_LONG).show()
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                if (screen === source && activeNavigationVisit === sourceVisit && (source !is Screen.Home || homeTab == sourceTab)) {
                    android.widget.Toast.makeText(context, sessionConnectFailed, android.widget.Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    fun returnTo(target: Screen) {
        if (target is Screen.Files) {
            if (pendingFilesReturn?.second?.isActive == true) return
            val source = screen
            lateinit var job: Job
            job = navigationScope.launch(start = CoroutineStart.LAZY) {
                try {
                    // Reattach only: returning must not list or replay the failed operation.
                    vm.filesResumeForRecovery(target.hostId)
                    currentCoroutineContext().ensureActive()
                    if (screen === source) screen = target
                } finally {
                    if (pendingFilesReturn?.second === job) pendingFilesReturn = null
                }
            }
            pendingFilesReturn = source to job
            job.start()
        } else if (target is Screen.Terminal && vm.sessions.get(target.sessionId) == null) {
            screen = Screen.Home
            homeTab = HomeTab.Sessions
        } else screen = target
    }
    fun editHost(host: HostSummary, back: Screen = Screen.Home) {
        val latest = (hostsState as? ListState.Ready)?.items?.firstOrNull { it.id == host.id } ?: host
        screen = Screen.Edit(latest.id, back)
    }
    fun resolveRecoveryHost(fallback: HostSummary, recovery: NetworkRecovery): HostSummary =
        recovery.targetHostId?.let { id ->
            ((hostsState as? ListState.Ready)?.items ?: hosts).firstOrNull { it.id == id }
        } ?: fallback
    fun openNetworkRecovery(recovery: NetworkRecovery, back: Screen) {
        recovery.network?.let { entry -> screen = Screen.NetworkEdit(entry.kind, entry.id, back) }
    }

    // Each login opens its page by itself once, however often this is rebuilt; returning to the app remains a user action.
    loginPages.forEach { page ->
        key(page.network) {
            LaunchedEffect(page) { vm.autoLoginUrl(page)?.let { openLoginPage(context, it) } }
        }
    }
    val loginScope = rememberCoroutineScope()
    LaunchedEffect(networkNotice) {
        val text = networkNotice ?: return@LaunchedEffect
        vm.consumeNetworkNotice()
        android.widget.Toast.makeText(context, text, android.widget.Toast.LENGTH_LONG).show()
    }

    /** 绑定好 ViewModel 的网络表单：网络页路由与主机编辑的全屏层共用。 */
    val networkEditor: @Composable (NetworkKind, String?, (String?) -> Unit) -> Unit = { kind, id, onClose ->
        val title = if (kind == NetworkKind.TAILSCALE) R.string.network_edit_tailnet else R.string.network_edit_proxy
        EditorRecord(id, title, vm::networkForEditing, { onClose(null) }) { entry ->
            NetworkEditScreen(
                kind = kind,
                initial = entry,
                networks = networks,
                live = networkLive,
                loginFlows = loginFlows,
                hostsUsing = vm::hostsUsing,
                moshHostsUsing = vm::moshHostsUsing,
                liveSessionsUsing = vm::liveSessionsUsing,
                fileNetworks = fileNetworks,
                onWatch = vm::watchNetworks,
                onSave = vm::saveNetwork,
                onLogin = vm::loginTailnet,
                onReopenLogin = { id -> loginScope.launch { vm.loginUrlAgain(id)?.let { openLoginPage(context, it) } } },
                onCancelLogin = vm::cancelLogin,
                onLogout = vm::logoutTailnet,
                onDelete = vm::deleteNetwork,
                onClose = onClose,
                networkState = networksState,
                onRetryNetworks = vm::retryNetworkReads,
            )
        }
    }

    val keyEditor: @Composable (String?, KeyCreateMode, (String?) -> Unit) -> Unit = { id, mode, onClose ->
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

    // 点后台保活通知：只有一个会话就直接进它，多个就进会话列表；停在文件页的先断开 SFTP。
    LaunchedEffect(openSessionsRequest, screen, documentBusy) {
        val req = openSessionsRequest ?: return@LaunchedEffect
        // Queue notification navigation until editing finishes instead of discarding a draft.
        if (screen is Screen.Edit || screen is Screen.NetworkEdit || screen is Screen.KeyEdit || screen is Screen.SyncSetup ||
            documentBusy
        ) return@LaunchedEffect
        if (screen is Screen.Files || screen is Screen.FileViewer) vm.closeFiles()
        val list = vm.sessions.sessions.value
        val target = com.briqt.moke.terminal.BackgroundKeepalive.resolveOpenSessionTarget(
            requestedSessionId = req.sessionId,
            allSessionIds = list.map { it.id },
            liveSessionIds = list.filter { it.alive.value }.map { it.id },
        )
        if (target != null) {
            screen = Screen.Terminal(target)
        } else {
            screen = Screen.Home
            homeTab = HomeTab.Sessions
        }
        vm.consumeOpenSessions()
    }

    // 从其他应用分享来的文件：让用户选一次目标会话（只有一个也要点一下，不按“最近会话”自动外发），
    // 进入该终端后开始上传，完成时满足条件就插入路径。
    val shareUpload by vm.shareUpload.collectAsState()
    // Like notification navigation: wait until an edit or an unsaved file finishes instead of leaving it.
    val shareBlocked = screen is Screen.Edit || screen is Screen.NetworkEdit || screen is Screen.KeyEdit || screen is Screen.SyncSetup ||
        documentBusy
    if (!shareBlocked) shareUpload?.let { request ->
        key(request) {
            fun finishShare(destination: Screen) {
                if (!vm.consumeShareUpload(request)) return
                if (screen is Screen.Files || screen is Screen.FileViewer) vm.closeFiles()
                if (destination == Screen.Home) homeTab = HomeTab.Connections
                screen = destination
            }
            ShareTargetSheet(
                request = request,
                sessions = sessions,
                manager = vm.sessions,
                isCurrent = { vm.shareUpload.value === request },
                onAccepted = { finishShare(Screen.Terminal(it.id)) },
                onConnect = { finishShare(Screen.Home) },
                onDismiss = { vm.consumeShareUpload(request) },
            )
        }
    }

    // 系统返回键：二级页回其父；Home 非「连接」分区回「连接」；Home「连接」分区不拦截（退出 app）。
    val backEnabled = screen !is Screen.Edit && screen !is Screen.NetworkEdit && screen !is Screen.KeyEdit && screen !is Screen.SyncSetup &&
        screen !is Screen.FileViewer && (screen !is Screen.Home || homeTab != HomeTab.Connections)
    // 打开文件页：断开旧的（若有）并按新主机建连；显式记录返回落点与可选回写会话。
    val openSessionFiles: (HostSummary, com.briqt.moke.terminal.TermSession?, String?, Screen) -> Unit = { host, cwdFrom, sendSessionId, back ->
        vm.openFiles(host, cwdFrom)
        screen = Screen.Files(host.id, sendSessionId, back)
    }
    val openHostFiles: (HostSummary) -> Unit = { host ->
        vm.openHostFiles(host)
        screen = Screen.Files(host.id, null, Screen.Home)
    }
    BackHandler(enabled = backEnabled) {
        when (screen) {
            is Screen.Fonts -> screen = Screen.Appearance
            is Screen.ExtraKeysSettings -> screen = Screen.TerminalSettings
            is Screen.Appearance -> { screen = Screen.Home; homeTab = HomeTab.Settings }
            is Screen.TerminalSettings -> { screen = Screen.Home; homeTab = HomeTab.Settings }
            is Screen.About -> { screen = Screen.Home; homeTab = HomeTab.Settings }
            is Screen.Licenses -> screen = Screen.About
            is Screen.Diagnostics -> {
                returnTo((screen as Screen.Diagnostics).back)
            }
            is Screen.Networks -> { screen = Screen.Home; homeTab = HomeTab.Settings }
            is Screen.Keys -> { screen = Screen.Home; homeTab = HomeTab.Settings }
            is Screen.Sync -> { screen = Screen.Home; homeTab = HomeTab.Settings }
            is Screen.SyncBackup -> screen = Screen.Sync
            is Screen.NetworkEdit, is Screen.Edit, is Screen.KeyEdit, is Screen.SyncSetup, is Screen.FileViewer -> Unit // Their editor/viewer shell owns every leave request.
            is Screen.Terminal -> screen = Screen.Home
            // 按进入时的显式路由返回原页面；离开即断开那条 SFTP 连接。
            is Screen.Files -> {
                val target = (screen as Screen.Files).back
                vm.closeFiles()
                returnTo(target)
            }
            is Screen.Home -> homeTab = HomeTab.Connections
        }
    }

    when (val s = screen) {
        is Screen.Home -> HomeScreen(
            tab = homeTab,
            onTab = { homeTab = it },
            hosts = hosts,
            credentialsUnreadable = credentialsUnreadable,
            sessions = sessions,
            hostGroupOrder = hostGroupOrder,
            hostCollapsedGroups = hostCollapsedGroups,
            onReorderHostGroups = { vm.setHostGroupOrder(it) },
            onToggleHostGroupCollapse = { vm.toggleHostGroupCollapsed(it) },
            sessionGroupBy = sessionGroupBy,
            sessionSortBy = sessionSortBy,
            onSessionGroupBy = { vm.setSessionGroupBy(it) },
            onSessionSortBy = { vm.setSessionSortBy(it) },
            sessionGroupOrder = sessionGroupOrder,
            sessionCollapsedGroups = sessionCollapsedGroups,
            onReorderSessionGroups = { vm.setSessionGroupOrder(it) },
            onToggleSessionGroupCollapse = { vm.toggleSessionGroupCollapsed(it) },
            onAddHost = { screen = Screen.Edit(null) },
            onEditHost = { screen = Screen.Edit(it.id) },
            onOpenHostFiles = openHostFiles,
            onDuplicateHost = { vm.duplicate(it) },
            onDeleteHost = { vm.delete(it) },
            // Read as it is now: a notification may have left the hosts since this page was last drawn.
            onConnectHost = { host ->
                if (homeTab == HomeTab.Connections) launchSessionRequest("host:${host.id}", s) { vm.openSession(host) }
            },
            onReorderHosts = { vm.reorderHosts(it) },
            onOpenSession = { id -> screen = Screen.Terminal(id) },
            onOpenSessionFiles = { ts ->
                val live = ts.takeIf { it.alive.value }
                openSessionFiles(ts.host, live, live?.id, Screen.Home)
            },
            onCloseSession = { id -> vm.closeSession(id) },
            onCloseEndedSessions = { vm.closeEndedSessions() },
            onDuplicateSession = { id -> launchSessionRequest("duplicate:$id", s) { vm.duplicateSession(id) } },
            onReorderSessions = { vm.reorderSessions(it) },
            keyboardMode = keyboardMode,
            confirmClose = confirmClose,
            updateInfo = updateInfo,
            onOpenAppearance = { screen = Screen.Appearance },
            onOpenTerminalSettings = { screen = Screen.TerminalSettings },
            onOpenAbout = { screen = Screen.About },
            networks = networks,
            networkLive = networkLive,
            onOpenNetworks = { screen = Screen.Networks },
            keys = keys,
            keyState = keysState,
            onOpenKeys = { screen = Screen.Keys },
            onOpenSync = { screen = Screen.Sync },
            syncSubtitle = syncSubtitle,
            settingsStartedOver = settingsStartedOver,
            onConfirmStartedOver = { vm.confirmSettingsStartedOver() },
            preflight = vm::preflight,
            onLoginNetwork = { screen = Screen.NetworkEdit(NetworkKind.TAILSCALE, it.id, Screen.Home) },
            hostsState = hostsState,
            networkState = networksState,
            onRetryReads = vm::retryNetworkReads,
            onEndTmux = { id, selection -> vm.sessions.get(id)?.let { vm.tmuxEndCurrent(it, selection) } ?: false },
            onTmuxRefresh = { id -> vm.sessions.get(id)?.let { vm.refreshTmux(it) } },
            onRecover = { host, recovery ->
                when (recovery.kind) {
                    RecoveryKind.LOGIN_NETWORK, RecoveryKind.VIEW_NETWORK, RecoveryKind.EDIT_NETWORK -> openNetworkRecovery(recovery, Screen.Home)
                    RecoveryKind.EDIT_HOST -> editHost(resolveRecoveryHost(host, recovery))
                    RecoveryKind.RETRY -> vm.retryNetworkReads()
                    RecoveryKind.USE_SSH -> Unit
                }
            },
        )

        is Screen.Edit -> key(s.hostId ?: "new-host") {
            EditorRecord(s.hostId, R.string.host_edit_title, vm::hostForEditing, { returnTo(s.back) }) { initial ->
                HostEditScreen(
                    initial = initial,
                    allHosts = hosts,
                    onSave = { vm.saveHost(it, editing = initial != null, original = initial) },
                    onSaved = { if (screen == s) returnTo(s.back) },
                    onCancel = { if (screen == s) returnTo(s.back) },
                    savedFingerprint = { vm.savedFingerprint(it.summary()) },
                    onClearFingerprint = { host, expected -> vm.clearFingerprint(host.summary(), expected) },
                    networks = networks,
                    networkLive = networkLive,
                    networkState = networksState,
                    hostStoreState = hostsState,
                    onRetryNetworks = vm::retryNetworkReads,
                    networkEditor = { kind, initial, onClose -> networkEditor(kind, initial?.id, onClose) },
                    keys = keys,
                    keyState = keysState,
                    keyEditor = { initial, mode, onClose -> keyEditor(initial?.id, mode, onClose) },
                    loadDevices = vm::tailnetDevices,
                )
            }
        }

        is Screen.Keys -> KeysScreen(
            keys = keys,
            keyState = keysState,
            hostsUsing = vm::hostsUsingKey,
            onAdd = { mode -> screen = Screen.KeyEdit(null, mode, Screen.Keys) },
            onOpen = { entry -> screen = Screen.KeyEdit(entry.id, KeyCreateMode.GENERATE, Screen.Keys) },
            onDelete = vm::deleteKey,
            onRetry = vm::retryNetworkReads,
            onBack = { screen = Screen.Home; homeTab = HomeTab.Settings },
        )

        is Screen.KeyEdit -> key(s.entryId ?: "new-key-${s.createMode.name}") {
            keyEditor(s.entryId, s.createMode) { if (screen == s) returnTo(s.back) }
        }

        is Screen.Networks -> NetworksScreen(
            networks = networks,
            live = networkLive,
            loginFlows = loginFlows,
            onWatch = vm::watchNetworks,
            onAdd = { kind -> screen = Screen.NetworkEdit(kind, null, Screen.Networks) },
            onOpen = { e -> screen = Screen.NetworkEdit(e.kind, e.id, Screen.Networks) },
            onBack = { screen = Screen.Home; homeTab = HomeTab.Settings },
            networkState = networksState,
            onRetry = vm::retryNetworkReads,
        )

        is Screen.Sync -> SyncScreen(
            state = syncSettings,
            deleting = backupOp == MokeViewModel.BackupOp.DELETE,
            onList = vm.sync::list,
            onUpload = vm.sync::upload,
            onRetryConfig = vm.sync::retryConfig,
            onSetup = { screen = Screen.SyncSetup },
            onOpen = { screen = Screen.SyncBackup(it) },
            onBack = { screen = Screen.Home; homeTab = HomeTab.Settings },
        )

        is Screen.SyncSetup -> WebDavEditScreen(
            initial = (syncSettings as? MokeViewModel.SyncSettingsState.Ready)?.settings,
            onSave = vm.sync::testAndSave,
            onRemove = vm.sync::clearSettings,
            onClose = { if (screen == s) screen = Screen.Sync },
        )

        is Screen.SyncBackup -> key(s.visit) {
            BackupScreen(
                backup = s.backup,
                onDownload = vm.sync::download,
                onDecrypt = vm.sync::open,
                onRelease = vm.sync::close,
                onPlan = vm.sync::plan,
                liveSessionsUsing = vm::liveSessionsUsing,
                fileNetworks = fileNetworks,
                run = restoreRun?.takeIf { it.visit == s.visit },
                busy = backupOp,
                onStartRestore = { plan -> vm.startRestore(s.visit, plan) },
                onClearRun = { vm.clearRestore(s.visit) },
                onDelete = vm::deleteBackup,
                networkLive = networkLive,
                loginFlows = loginFlows,
                onWatchNetworks = vm::watchNetworks,
                onLogin = { e -> screen = Screen.NetworkEdit(e.kind, e.id, s) },
                onDone = { vm.clearRestore(s.visit); screen = Screen.Sync },
                onBack = { screen = Screen.Sync },
            )
        }

        is Screen.NetworkEdit -> key(s.entryId ?: s.kind.name) {
            networkEditor(s.kind, s.entryId) { if (screen == s) returnTo(s.back) }
        }

        is Screen.Terminal -> {
            val ts = vm.sessions.get(s.sessionId)
            if (ts == null) {
                // 会话已被关闭 → 回主界面（会话分区）。
                LaunchedEffect(s.sessionId, pendingConnections) {
                    if (screen === s && "session:${s.sessionId}" !in pendingConnections) {
                        screen = Screen.Home; homeTab = HomeTab.Sessions
                    }
                }
            } else {
                // key(sessionId)：Terminal→Terminal 直接切会话时强制重建子树，
                // 否则 AndroidView 只创建一次会残留旧 View（重连表现为「坏了」）。
                key(s.sessionId) {
                    val dataReady by ts.dataReady.collectAsState()
                    val alive by ts.alive.collectAsState()
                    val connectFailed by ts.connectFailed.collectAsState()
                    val lifecycleState by lifecycleOwner.lifecycle.currentStateFlow.collectAsState()
                    val foreground = lifecycleState.isAtLeast(Lifecycle.State.STARTED)
                    val sheetRequest = tmuxSheetRequest?.takeIf {
                        it.visibleFor(ts.scopeKey, s.visit, dataReady, alive, foreground) && !connectFailed &&
                            (it.presented || (hostKeyRequest == null && hostKeyChange == null))
                    }
                    DisposableEffect(ts, s.visit, lifecycleOwner) {
                        vm.enterTmuxVisit(ts, s.visit)
                        val observer = LifecycleEventObserver { _, event ->
                            if (event == Lifecycle.Event.ON_STOP) vm.backgroundTmuxVisit(ts, s.visit)
                        }
                        lifecycleOwner.lifecycle.addObserver(observer)
                        if (!lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) vm.backgroundTmuxVisit(ts, s.visit)
                        onDispose {
                            lifecycleOwner.lifecycle.removeObserver(observer)
                            vm.leaveTmuxVisit(ts, s.visit)
                        }
                    }
                    // 正看着的会话不发提醒；进来即收起它已有的提醒。
                    val appContext = LocalContext.current.applicationContext
                    DisposableEffect(s.sessionId) {
                        TerminalAlerts.visibleSessionId = s.sessionId
                        TerminalAlerts.cancel(appContext, s.sessionId)
                        onDispose {
                            if (TerminalAlerts.visibleSessionId == s.sessionId) TerminalAlerts.visibleSessionId = null
                            // Leaving the terminal counts as moving on: a pending upload no longer types its paths.
                            ts.noteUserInput()
                        }
                    }
                    val reconnectWith = { useSsh: Boolean ->
                        launchSessionRequest("session:${ts.id}", s) {
                            vm.refreshNetworkReads()
                            if (screen !== s || vm.sessions.get(ts.id) !== ts) return@launchSessionRequest null
                            val newId = vm.reconnectSession(ts, useSsh)
                            if (newId.isNotBlank() && newId != ts.id) vm.closeSession(ts.id)
                            newId
                        }
                    }
                    val reconnect = { reconnectWith(false) }
                    val editFailedHost = {
                        if (screen === s) {
                            vm.closeSession(ts.id)
                            editHost(ts.host)
                        }
                    }
                    TerminalScreen(
                        ts = ts,
                        primaryFontId = primaryFontId,
                        fallbackFontId = fallbackFontId,
                        fontSizeSp = fontSizeSp,
                        lineSpacing = lineSpacing,
                        letterSpacing = letterSpacing,
                        cursorStyle = cursorStyle,
                        cursorBlink = cursorBlink,
                        schemeId = effectiveSchemeId,
                        extraKeysVisible = extraKeysVisible,
                        extraKeysLayout = extraKeysLayout,
                        keyboardMode = keyboardMode,
                        confirmClose = confirmClose,
                        keepScreenOn = keepScreenOn,
                        resolveTypeface = vm.fonts::resolveTypeface,
                        onBack = { screen = Screen.Home },
                        onReconnect = reconnect,
                        onClose = {
                            vm.closeSession(ts.id)
                            if (screen === s) { screen = Screen.Home; homeTab = HomeTab.Sessions }
                        },
                        // 连接失败 → 改配置：失败的会话只有一行报错，关掉它，编辑的是主机的**最新**配置
                        // （ts.host 是打开那一刻的快照）。
                        onEditHost = editFailedHost,
                        onLoginNetwork = { n -> screen = Screen.NetworkEdit(n.kind, n.id, Screen.Terminal(ts.id)) },
                        onRecover = { recovery ->
                            when (recovery.kind) {
                                RecoveryKind.LOGIN_NETWORK, RecoveryKind.VIEW_NETWORK, RecoveryKind.EDIT_NETWORK -> openNetworkRecovery(recovery, Screen.Terminal(ts.id))
                                RecoveryKind.EDIT_HOST -> if (screen === s) {
                                    val target = resolveRecoveryHost(ts.host, recovery)
                                    vm.closeSession(ts.id)
                                    editHost(target)
                                }
                                RecoveryKind.RETRY -> reconnect()
                                RecoveryKind.USE_SSH -> reconnectWith(true)
                            }
                        },
                        onFontSize = { vm.setFontSize(it) },
                        onKeyboardMode = { vm.setKeyboardMode(it) },
                        onToggleExtraKeys = { vm.setExtraKeysVisible(!extraKeysVisible) },
                        tmuxSheetVisible = sheetRequest != null,
                        onOpenTmux = { vm.openTmuxManagement(ts, s.visit) },
                        onTmuxRefresh = { vm.refreshTmux(ts) },
                        onTmuxNew = { name -> requestSession("session:${ts.id}", s) { vm.tmuxNew(ts, name) } },
                        onEndTmux = { vm.tmuxEndCurrent(ts, it) },
                        canPreviewPath = remember(ts, hostsState, networksState, keysState, vm.sessions.networkEpoch(ts.network?.id)) {
                            vm.canPreviewPath(ts)
                        },
                        directoryEvidence = { vm.terminalDirectory(ts) },
                        previewTarget = remember(ts, hostsState, networksState, keysState, vm.sessions.networkEpoch(ts.network?.id)) {
                            vm.terminalPreviewTarget(ts)
                        },
                        onPreviewPath = { path, directory, anchored ->
                            if (directory != null && (!vm.confirmTerminalDirectory(ts, directory) || !anchored())) {
                                if (screen === s) {
                                    android.widget.Toast.makeText(context, R.string.path_directory_changed, android.widget.Toast.LENGTH_SHORT).show()
                                }
                            } else if (vm.openTerminalPreview(ts, path) { screen === s }) {
                                screen = Screen.FileViewer.FromTerminal(ts.host.id, s, path)
                            } else if (screen === s) {
                                android.widget.Toast.makeText(context, R.string.terminal_preview_unavailable, android.widget.Toast.LENGTH_SHORT).show()
                            }
                        },
                        onOpenFiles = { openSessionFiles(ts.host, ts, ts.id, Screen.Terminal(ts.id)) },
                        attachmentUploads = vm.sessions.attachmentUploads,
                        onPickAttachments = { pickAttachments(ts, it) },
                    )
                    // One visit-scoped owner for automatic choice and explicit management. A query
                    // only updates tmuxState; it can never open another sheet or restore a dismissal.
                    sheetRequest?.let { request ->
                        val refreshFeedback = remember(request.serial) { TmuxRefreshFeedback(navigationScope) }
                        val explicitlyRefreshing by refreshFeedback.refreshing.collectAsState()
                        DisposableEffect(refreshFeedback) {
                            onDispose { refreshFeedback.dispose() }
                        }
                        val tmuxState by ts.tmuxState.collectAsState()
                        // Project only read feedback at the UI boundary. Lists, errors and action
                        // busy remain the live state; background reads never animate this sheet's button.
                        val sheetTmuxState = tmuxState.copy(refreshing = explicitlyRefreshing)
                        val refresh = { refreshFeedback.refresh { vm.refreshTmux(ts) } }
                        val onPresented = remember(request.serial) { { vm.tmuxSheetPresented(request) } }
                        val viaJump = ts.jumpHost?.let { stringResource(R.string.tmux_via_jump, it.displayName) }.orEmpty()
                        val targetLabel = tmuxTargetLabel(ts.protocol, ts.host.username, ts.host.host, ts.host.port, viaJump)
                        val pick: suspend (TmuxSelection) -> Boolean = { selection ->
                            requestSession("session:${ts.id}", s) { vm.pickTmuxSession(request, selection) }
                        }
                        val create: suspend (String) -> Boolean = { name ->
                            requestSession("session:${ts.id}", s) { vm.createPickedTmuxSession(request, name) }
                        }
                        if (request.mode == TmuxSheetMode.SELECT) {
                            TmuxPickerDialog(
                                state = sheetTmuxState,
                                targetLabel = targetLabel,
                                defaultName = Tmux.defaultSessionName(ts.host.displayName),
                                onPick = pick,
                                onNew = create,
                                onRefresh = refresh,
                                onPlainShell = { vm.dismissTmuxSheet(request) },
                                onPresented = onPresented,
                            )
                        } else {
                            TmuxPanel(
                                state = sheetTmuxState,
                                targetLabel = targetLabel,
                                onDismiss = { vm.dismissTmuxSheet(request) },
                                onRefresh = refresh,
                                onAttach = pick,
                                onTakeOver = { selection ->
                                    requestSession("session:${ts.id}", s) { vm.pickTmuxSession(request, selection, detachOthers = true) }
                                },
                                onRename = { selection, name -> vm.tmuxRename(ts, selection, name) },
                                onDetach = { selection ->
                                    val success = vm.tmuxDetach(ts, selection)
                                    if (shouldRevealTerminalAfterTmuxAction(success, ts.tmuxState.value)) vm.dismissTmuxSheet(request)
                                    success
                                },
                                onKill = { selection ->
                                    val success = vm.tmuxKill(ts, selection)
                                    if (shouldRevealTerminalAfterTmuxAction(success, ts.tmuxState.value)) vm.dismissTmuxSheet(request)
                                    success
                                },
                                onNew = create,
                                onPresented = onPresented,
                            )
                        }
                    }
                }
            }
        }

        is Screen.Appearance -> AppearanceScreen(
            themeMode = themeMode,
            dynamicColor = dynamicColor,
            onThemeMode = { vm.setThemeMode(it) },
            onDynamicColor = { vm.setDynamicColor(it) },
            schemeId = schemeId,
            lightSchemeId = lightSchemeId,
            schemeFollowsTheme = schemeFollowsTheme,
            effectiveSchemeId = effectiveSchemeId,
            primaryFontId = primaryFontId,
            fallbackFontId = fallbackFontId,
            fonts = fontCatalog,
            fontStates = fontStates,
            fontSizeSp = fontSizeSp,
            lineSpacing = lineSpacing,
            letterSpacing = letterSpacing,
            cursorStyle = cursorStyle,
            cursorBlink = cursorBlink,
            resolveTypeface = vm.fonts::resolveTypeface,
            onSelectScheme = { vm.setColorScheme(it) },
            onSelectLightScheme = { vm.setLightColorScheme(it) },
            onSchemeFollowsTheme = { vm.setSchemeFollowsTheme(it) },
            onSelectPrimary = { vm.setPrimaryFont(it) },
            onSelectFallback = { vm.setFallbackFont(it) },
            onFontSize = { vm.setFontSize(it) },
            onLineSpacing = { vm.setLineSpacing(it) },
            onLetterSpacing = { vm.setLetterSpacing(it) },
            onCursorStyle = { vm.setCursorStyle(it) },
            onCursorBlink = { vm.setCursorBlink(it) },
            onResetDefaults = { vm.resetAppearanceDefaults() },
            onOpenFonts = { screen = Screen.Fonts },
            onBack = { screen = Screen.Home; homeTab = HomeTab.Settings },
        )

        is Screen.Fonts -> FontsScreen(
            primaryId = primaryFontId,
            fallbackId = fallbackFontId,
            fonts = fontCatalog,
            states = fontStates,
            onDownload = { vm.downloadFont(it) },
            onDelete = { vm.deleteFont(it) },
            onSetPrimary = { vm.setPrimaryFont(it) },
            onSetFallback = { vm.setFallbackFont(it) },
            onImport = { vm.importFont(it) },
            importError = importError,
            onClearImportError = { vm.clearImportError() },
            importing = importing,
            importSuccess = importSuccess,
            onClearImportSuccess = { vm.clearImportSuccess() },
            onBack = { screen = Screen.Appearance },
        )

        is Screen.TerminalSettings -> TerminalSettingsScreen(
            keyboardMode = keyboardMode,
            tmuxScrollSetup = tmuxScrollSetup,
            keepScreenOn = keepScreenOn,
            backgroundWakeLock = backgroundWakeLock,
            confirmClose = confirmClose,
            autoTrustNewHostKey = autoTrustNewHostKey,
            terminalAlerts = terminalAlerts,
            onTerminalAlerts = { vm.setTerminalAlerts(it) },
            onKeyboardMode = { vm.setKeyboardMode(it) },
            onTmuxScrollSetup = { vm.setTmuxScrollSetup(it) },
            onKeepScreenOn = { vm.setKeepScreenOn(it) },
            onBackgroundWakeLock = { vm.setBackgroundWakeLock(it) },
            onConfirmClose = { vm.setConfirmCloseSession(it) },
            onAutoTrustNewHostKey = { vm.setAutoTrustNewHostKey(it) },
            extraKeysLayout = extraKeysLayout,
            onOpenExtraKeys = { screen = Screen.ExtraKeysSettings },
            onBack = { screen = Screen.Home; homeTab = HomeTab.Settings },
        )

        is Screen.ExtraKeysSettings -> ExtraKeysSettingsScreen(
            stored = extraKeysLayout,
            onChange = { vm.setExtraKeysLayout(it) },
            onBack = { screen = Screen.TerminalSettings },
        )

        is Screen.Files -> {
            val filesState by vm.filesState.collectAsState()
            val filesScope = rememberCoroutineScope()
            var recovering by remember(s) { mutableStateOf(false) }
            val recoverFiles: (NetworkRecovery) -> Unit = { recovery ->
                if (!recovering) {
                    recovering = true
                    filesScope.launch {
                        try {
                            // Release the old SFTP lease before login can start a replacement identity.
                            if (!vm.filesPauseForRecovery(recovery.network?.id) || screen != s) return@launch
                            when (recovery.kind) {
                                RecoveryKind.LOGIN_NETWORK, RecoveryKind.VIEW_NETWORK, RecoveryKind.EDIT_NETWORK -> openNetworkRecovery(recovery, s)
                                RecoveryKind.EDIT_HOST -> filesState.host?.let { editHost(resolveRecoveryHost(it, recovery), s) }
                                RecoveryKind.RETRY -> {
                                    vm.refreshNetworkReads()
                                    if (screen === s) vm.filesRefresh()
                                }
                                RecoveryKind.USE_SSH -> Unit
                            }
                        } finally { recovering = false }
                    }
                }
            }
            val sort by vm.filesSort.collectAsState()
            val showHidden by vm.filesShowHidden.collectAsState()
            val treeUri by vm.downloadTreeUri.collectAsState()
            val uploadConflict by vm.uploadConflict.collectAsState()
            // 用户在文件页主动选的下载目录：持久化读写授权，之后静默落盘。
            val context = androidx.compose.ui.platform.LocalContext.current
            val treePicker = androidx.activity.compose.rememberLauncherForActivityResult(
                androidx.activity.result.contract.ActivityResultContracts.OpenDocumentTree()
            ) { uri ->
                if (uri != null) {
                    runCatching {
                        context.contentResolver.takePersistableUriPermission(
                            uri,
                            android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION or
                                android.content.Intent.FLAG_GRANT_WRITE_URI_PERMISSION,
                        )
                    }
                    vm.setDownloadTree(uri.toString())
                }
            }
            val sendSession = s.sessionId?.let { id -> sessions.firstOrNull { it.id == id } }
            val canSendToSession = if (sendSession != null) {
                key(sendSession.id) {
                    val alive by sendSession.alive.collectAsState()
                    val dataReady by sendSession.dataReady.collectAsState()
                    val tmuxState by sendSession.tmuxShown.collectAsState()
                    alive && dataReady && !tmuxState.targetChanged
                }
            } else {
                false
            }
            FilesScreen(
                state = filesState,
                tasks = allTransferTasks,
                sort = sort,
                showHidden = showHidden,
                listState = filesListState,
                transferBarVisit = transferBarVisit,
                onNavigate = vm::filesNavigate,
                onRefresh = { vm.filesRefresh() },
                onGoto = vm::filesGoto,
                onCreateFile = { name, origin ->
                    val created = vm.filesCreateFile(name, origin)
                    if (created && vm.fileViewerState.value.active && screen == s) {
                        screen = Screen.FileViewer.FromFiles(s)
                    }
                    created
                },
                onMkdir = vm::filesMkdir,
                onRename = { entry, newName -> vm.filesRename(entry, newName) },
                onDelete = { entry -> vm.filesDelete(entry) },
                onOpenFile = { entry ->
                    vm.openFileViewer(entry)
                    screen = Screen.FileViewer.FromFiles(s)
                },
                onOpenExternal = { entry -> vm.downloadFileForExternalApp(entry.path, entry.name, entry.origin) },
                onSort = { vm.setFilesSort(it) },
                onShowHidden = { vm.setFilesShowHidden(it) },
                onUpload = { vm.uploadHere(it) },
                onBeforePickUpload = vm::prepareUpload,
                overwrite = uploadConflict,
                onOverwriteConfirm = { vm.confirmUploadOverwrite(it) },
                onOverwriteCancel = { vm.dismissUploadConflict(it) },
                onDownload = { entry ->
                    val saved = treeUri.takeIf { it.isNotBlank() }
                    // 用户自己指定过目录 → 用它；否则默认落「下载/Moke Terminal」，不打断
                    vm.download(entry, saved?.let { android.net.Uri.parse(it) })
                },
                onPickDownloadDir = { treePicker.launch(null) },
                onSendToTerminal = if (canSendToSession && sendSession != null) {
                    { path: String ->
                        vm.sendToTerminal(sendSession.id, path)
                        vm.closeFiles()
                        returnTo(Screen.Terminal(sendSession.id))
                    }
                } else null,
                onClearError = { vm.filesClearError() },
                onLoginNetwork = { n -> recoverFiles(NetworkRecovery(RecoveryKind.LOGIN_NETWORK, n)) },
                onRecover = recoverFiles,
                storage = vm.transfers.storage.collectAsState().value,
                onRetryStorage = vm.transfers::retryStorage,
                onTaskResume = vm::resumeTransfer,
                onTaskCancel = { vm.cancelTransfer(it) },
                onTaskRemove = { vm.removeTransfer(it) },
                onTaskDiscard = { vm.discardTransfer(it) },
                taskFileName = vm::transferFileName,
                onClearFinished = { vm.clearFinishedTransfers() },
                onBack = {
                    vm.closeFiles()
                    returnTo(s.back)
                },
            )
        }

        is Screen.FileViewer -> {
            val treeUri by vm.downloadTreeUri.collectAsState()
            val viewerScope = rememberCoroutineScope()
            var recovering by remember(s) { mutableStateOf(false) }
            val direct = s as? Screen.FileViewer.FromTerminal
            val recoveryReturn = if (direct == null) s.parent else s
            val recoverFromViewer: (NetworkRecovery) -> Unit = { recovery ->
                if (!recovering) {
                    recovering = true
                    viewerScope.launch {
                        try {
                            if (!vm.filesPauseForRecovery(recovery.network?.id) || screen != s) return@launch
                            val viewer = vm.fileViewerState.value
                            if (viewer.content != null) {
                                // A save started meanwhile has a connection of its own again.
                                if (!viewer.saving) networkOverDocument = recovery.network
                                return@launch
                            }
                            if (direct == null) vm.closeFileViewer()
                            when (recovery.kind) {
                                RecoveryKind.LOGIN_NETWORK, RecoveryKind.VIEW_NETWORK, RecoveryKind.EDIT_NETWORK ->
                                    openNetworkRecovery(recovery, recoveryReturn)
                                RecoveryKind.EDIT_HOST ->
                                    filesStateTop.host?.let { editHost(resolveRecoveryHost(it, recovery), recoveryReturn) }
                                RecoveryKind.RETRY, RecoveryKind.USE_SSH -> Unit
                            }
                        } finally {
                            recovering = false
                        }
                    }
                }
            }
            FileViewerScreen(
                state = fileViewerState,
                hostId = s.hostId,
                primaryFontId = vm.fonts.effectivePrimaryId(primaryFontId),
                fallbackFontId = vm.fonts.effectiveFallbackId(fallbackFontId),
                schemeId = effectiveSchemeId,
                openFontStream = vm.fonts::openFontStream,
                onRetry = {
                    if (!recovering) {
                        recovering = true
                        viewerScope.launch {
                            try {
                                if (screen !== s) return@launch
                                if (fileViewerState.recovery?.kind == RecoveryKind.RETRY) {
                                    val before = fileViewerState
                                    vm.refreshNetworkReads()
                                    if (screen !== s || vm.fileViewerState.value !== before) return@launch
                                }
                                if (direct == null) {
                                    vm.retryFileViewer(s.hostId)
                                    return@launch
                                }
                                val ts = vm.sessions.get(direct.parent.sessionId)
                                val retried = ts != null &&
                                    vm.openTerminalPreview(ts, direct.path, retry = true) { screen === s }
                                if (!retried && screen === s) {
                                    android.widget.Toast.makeText(context, R.string.terminal_preview_unavailable, android.widget.Toast.LENGTH_SHORT).show()
                                }
                            } finally {
                                recovering = false
                            }
                        }
                    }
                },
                onRefresh = { vm.refreshFileViewer() },
                onContinuePreview = { vm.continueFileViewerPreview() },
                onCancelLargePreview = { vm.cancelFileViewerLargePreview() },
                onLoadTail = { vm.loadFileViewerTail() },
                onSetDocMode = { vm.setFileViewerDocMode(it) },
                onToggleWrap = { vm.toggleFileViewerWrap() },
                onEditorState = vm::updateFileViewerEditorState,
                onSavedShown = { vm.fileViewerSavedShown(it) },
                onEditorLost = { vm.fileViewerEditorLost() },
                onSave = { content -> vm.saveFileViewerText(content) },
                onConfirmConflictOverwrite = { vm.confirmFileViewerConflictOverwrite(it) },
                onDismissConflict = { vm.dismissFileViewerConflict(it) },
                onClearSaveError = { vm.clearFileViewerSaveError() },
                onDownload = { vm.downloadViewed(it, treeUri.takeIf(String::isNotBlank)?.toUri()) },
                onDownloadExternal = { vm.downloadFileForExternalApp(it.snapshot.path, it.snapshot.name, it.origin) },
                onRecover = recoverFromViewer,
                onBack = {
                    if (direct == null) {
                        vm.closeFileViewer()
                        // The page of the listing may have ended under the document.
                        if (vm.filesPaused) returnTo(s.parent) else screen = s.parent
                    } else {
                        vm.closeFiles()
                        returnTo(direct.parent)
                    }
                },
            )
            networkOverDocument?.let { entry ->
                FullScreenLayer {
                    networkEditor(entry.kind, entry.id) {
                        networkOverDocument = null
                        vm.fileViewerRecoveryClosed()
                    }
                }
            }
        }

        is Screen.About -> AboutScreen(
            updateInfo = updateInfo,
            includePrerelease = includePrerelease,
            onIncludePrerelease = { vm.setIncludePrerelease(it) },
            crashReportCount = crashReports.size,
            onOpenDiagnostics = { screen = Screen.Diagnostics(back = Screen.About) },
            onOpenLicenses = { screen = Screen.Licenses },
            onBack = { screen = Screen.Home; homeTab = HomeTab.Settings },
        )

        is Screen.Licenses -> LicensesScreen(onBack = { screen = Screen.About })

        is Screen.Diagnostics -> DiagnosticsScreen(
            reports = crashReports,
            initialReportId = s.initialReportId,
            onRefresh = { vm.refreshCrashReports() },
            onUpload = { id -> vm.uploadCrashReport(id) },
            onClearAll = { vm.clearCrashReports() },
            onBack = { returnTo(s.back) },
        )
    }

    if (screen is Screen.Home && hostKeyRequest == null && hostKeyChange == null && sshAuthRequests.isEmpty()) {
        pendingExitPrompt?.let { report ->
            AlertDialog(
                onDismissRequest = { vm.dismissExitPrompt() },
                title = { Text(stringResource(R.string.diag_exit_prompt_title)) },
                text = { Text(stringResource(R.string.diag_exit_prompt_body), Modifier.verticalScroll(rememberScrollState())) },
                confirmButton = {
                    TextButton(
                        onClick = {
                            val id = report.reportId
                            vm.dismissExitPrompt()
                            screen = Screen.Diagnostics(initialReportId = id, back = screen)
                        },
                    ) {
                        Text(stringResource(R.string.diag_exit_prompt_view))
                    }
                },
                dismissButton = {
                    TextButton(onClick = { vm.dismissExitPrompt() }) {
                        Text(stringResource(R.string.diag_exit_prompt_dismiss))
                    }
                },
            )
        }
    }

    if (hostKeyRequest == null && hostKeyChange == null) {
        sshAuthRequests.firstOrNull()?.let { request -> key(request.id) { TailscaleSshDialog(request) } }
    }

    // 首连指纹确认：连接线程正卡在这上面等答案，所以放在导航之外的最外层——
    // 不管当前在哪个页面（终端、文件页、设置）发起的连接，都要能弹出来。
    hostKeyRequest?.let { req ->
        val targetLabel = hostKeyTargetLabel(req.target, networks)
        HostKeyConfirmDialog(
            request = req,
            targetLabel = targetLabel,
            onTrust = { vm.resolveHostKey(req.id, true) },
            onCancel = { vm.resolveHostKey(req.id, false) },
        )
    }
    hostKeyChange?.let { req ->
        HostKeyChangedDialog(
            request = req,
            targetLabel = hostKeyTargetLabel(req.target, networks),
            onClear = { vm.clearChangedFingerprint(req) },
            onCancel = { vm.dismissHostKeyChange(req) },
        )
    }
}

/** 首次连接新主机时的指纹确认弹窗（默认行为；可在设置里改为自动信任）。 */
@Composable
private fun HostKeyConfirmDialog(
    request: HostKeyPrompt.Request,
    targetLabel: HostKeyTargetLabel,
    onTrust: () -> Unit,
    onCancel: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onCancel,
        title = { Text(stringResource(R.string.hostkey_confirm_title)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                Text(
                    targetLabel.address,
                    style = MaterialTheme.typography.bodyMedium,
                )
                targetLabel.networkName?.let { networkName ->
                    Text(networkName, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                // 指纹用等宽字体单独一段：核对逐字符进行，混在正文里更容易看错。
                Text(
                    text = listOf(request.keyType, request.fingerprint)
                        .filter { it.isNotBlank() }
                        .joinToString("\n"),
                    style = MaterialTheme.typography.bodySmall,
                    fontFamily = MokeMono,
                    modifier = Modifier.padding(top = 12.dp),
                )
            }
        },
        confirmButton = {
            TextButton(onClick = onTrust) {
                Text(stringResource(R.string.hostkey_confirm_trust))
            }
        },
        dismissButton = {
            TextButton(onClick = onCancel) {
                Text(stringResource(R.string.action_cancel))
            }
        },
    )
}

/** 主机密钥变更：说明发生了什么，并询问是否清除已保存的指纹。 */
@Composable
private fun HostKeyChangedDialog(
    request: HostKeyChangePrompt.Request,
    targetLabel: HostKeyTargetLabel,
    onClear: () -> Unit,
    onCancel: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onCancel,
        title = { Text(stringResource(R.string.hostkey_changed_title)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                Text(
                    stringResource(R.string.hostkey_changed_detail, targetLabel.address),
                    style = MaterialTheme.typography.bodyMedium,
                )
                targetLabel.networkName?.let { networkName ->
                    Text(networkName, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                Text(
                    stringResource(R.string.hostkey_changed_saved),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = 12.dp),
                )
                Text(request.saved, style = MaterialTheme.typography.bodySmall, fontFamily = MokeMono)
                Text(
                    stringResource(R.string.hostkey_changed_current),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = 12.dp),
                )
                Text(request.current, style = MaterialTheme.typography.bodySmall, fontFamily = MokeMono)
                Text(
                    stringResource(R.string.hostkey_changed_ask),
                    style = MaterialTheme.typography.bodyMedium,
                    modifier = Modifier.padding(top = 12.dp),
                )
            }
        },
        confirmButton = {
            TextButton(onClick = onClear) {
                Text(stringResource(R.string.action_clear_fingerprint))
            }
        },
        dismissButton = {
            TextButton(onClick = onCancel) {
                Text(stringResource(R.string.action_cancel))
            }
        },
    )
}

@Composable
internal fun <T> EditorRecord(
    id: String?,
    title: Int,
    load: suspend (String) -> StoreResult<T>,
    close: () -> Unit,
    content: @Composable (T?) -> Unit,
) {
    if (id == null) {
        content(null)
        return
    }
    var attempt by remember(id) { mutableStateOf(0) }
    var result by remember(id, attempt) { mutableStateOf<StoreResult<T>?>(null) }
    LaunchedEffect(id, attempt) { result = load(id) }
    val record = result
    if (record is StoreResult.Saved) {
        content(record.value)
        return
    }
    EditorScaffold(stringResource(title), dirty = false, submitting = false, onLeave = close) { padding ->
        Column(
            Modifier.fillMaxSize().padding(padding).verticalScroll(rememberScrollState()).padding(24.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp, Alignment.CenterVertically),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            if (record is StoreResult.Failed) {
                Text(stringResource(storeFailureMessage(record.reason)), color = MaterialTheme.colorScheme.error)
                if (record.reason != StoreFailure.MISSING) {
                    Button(onClick = { attempt++ }) { Text(stringResource(R.string.action_retry)) }
                }
            } else {
                CircularProgressIndicator()
            }
        }
    }
}
