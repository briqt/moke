package com.briqt.moke.ui

import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.viewmodel.compose.viewModel
import com.briqt.moke.R
import com.briqt.moke.data.StoreFailure
import com.briqt.moke.data.StoreResult
import com.briqt.moke.diag.Breadcrumb
import com.briqt.moke.diag.CrashBreadcrumbs
import com.briqt.moke.move.Leaving
import com.briqt.moke.net.RecoveryKind
import com.briqt.moke.terminal.BackgroundKeepalive
import com.briqt.moke.terminal.HostKeyChangePrompt
import com.briqt.moke.terminal.HostKeyPrompt
import com.briqt.moke.terminal.TailscaleSshAuth

@Composable
fun MokeApp(vm: MokeViewModel = viewModel()) {
    val nav = vm.navigator
    val scope = rememberCoroutineScope()
    val lifecycleOwner = LocalLifecycleOwner.current
    val context = LocalContext.current
    val app = remember(vm, nav, lifecycleOwner, context) { AppPages(vm, nav, scope, lifecycleOwner, context) }

    val fontSizeSp by vm.fontSizeSp.collectAsState()
    val letterSpacing by vm.letterSpacing.collectAsState()
    val window = rememberWindowAdaptiveSpec()
    val room = WorkspaceRoom.of(window.widthDp, window.heightDp, terminalColumnsDp(fontSizeSp, letterSpacing))
    val movedOut = vm.leaving.collectAsState().value != Leaving.NOT
    // Before a page that may no longer be there is drawn.
    remember(movedOut) {
        nav.moved = movedOut
        if (movedOut) {
            app.networkOver = null
            // A host that is being checked, or a question about it, belongs to the list that goes.
            app.connector.cancel()
            // Nothing is updated here any more.
            vm.updates.cancel()
            vm.updates.closePanel()
        }
        movedOut
    }
    // Before anything is drawn for the new size, so that no page is built for the old one.
    remember(window.widthDp, window.heightDp) { room.also(nav::resize) }
    LaunchedEffect(room) { nav.measure(room) }

    val listKept by vm.listKept.collectAsState()
    LaunchedEffect(listKept) { if (nav.workspace.list.kept != listKept) nav.change { toggleKept(listKept).fit(nav.room, nav.room) } }

    val sessions by vm.sessions.sessions.collectAsState()
    val ids = sessions.map { it.id }
    val workspace = nav.workspace
    val screen = nav.screen
    val draft = screen is Screen.FileViewer && vm.files(screen.place).viewer.collectAsState().value.let { it.unsaved || it.saving }
    // A document outlasts its session as long as there is something in it that is nowhere else.
    val held = if (draft) screen.sessionId else null
    LaunchedEffect(ids, held) { nav.change { retain((ids + listOfNotNull(held)).distinct(), nav.room) } }
    val arrangement = workspace.arrange(nav.room, wide = window.homeNavMode != HomeNavMode.Bottom)
    val terminal = screen.terminal
    val session = terminal?.let { page -> sessions.firstOrNull { it.id == page.sessionId } ?: vm.sessions.get(page.sessionId) }

    AppNotices(vm, screen)
    KeepFiles(vm, nav, arrangement)

    // 点后台保活通知：只有一个会话就直接进它，多个就进会话列表。
    val openSessionsRequest by vm.openSessionsRequest.collectAsState()
    val shareUpload by vm.shareUpload.collectAsState()
    // Queued until editing finishes, instead of discarding a draft or an unsaved file.
    val editing = screen is Screen.Edit || screen is Screen.NetworkEdit || screen is Screen.KeyEdit || screen is Screen.SyncSetup ||
        screen is Screen.SshImport || screen is Screen.SshImportKeys || app.networkOver != null || draft
    LaunchedEffect(openSessionsRequest, screen, editing) {
        val request = openSessionsRequest ?: return@LaunchedEffect
        if (editing) return@LaunchedEffect
        val list = vm.sessions.sessions.value
        val target = BackgroundKeepalive.resolveOpenSessionTarget(
            requestedSessionId = request.sessionId,
            allSessionIds = list.map { it.id },
            liveSessionIds = list.filter { it.alive.value }.map { it.id },
        )
        nav.change {
            if (target != null) go(Screen.Terminal(target))
            else select(HomeTab.Sessions, nav.room).let { if (nav.room.panes) it else it.go(Screen.Home) }
        }
        vm.consumeOpenSessions()
    }

    // 从其他应用分享来的文件：让用户选一次目标会话（只有一个也要点一下，不按“最近会话”自动外发），
    // 进入该终端后开始上传，完成时满足条件就插入路径。
    if (!editing) shareUpload?.let { request ->
        key(request) {
            ShareTargetSheet(
                request = request,
                sessions = sessions,
                manager = vm.sessions,
                isCurrent = { vm.shareUpload.value === request },
                onAccepted = { if (vm.consumeShareUpload(request)) nav.go(Screen.Terminal(it.id)) },
                onConnect = { if (vm.consumeShareUpload(request)) nav.change { select(HomeTab.Connections, nav.room).let { if (nav.room.panes) it else it.go(Screen.Home) } } },
                onDismiss = { vm.consumeShareUpload(request) },
            )
        }
    }

    val pickAttachments = rememberAttachmentPicker(vm) { nav.screen as? Screen.Terminal }
    val back: () -> Unit = { workspace.back(nav.room)?.let { next -> nav.change { next } } }
    // Pages with a draft of their own own every way out of them.
    BackHandler(enabled = !(ownsBack(screen) && !workspace.list.over) && workspace.back(nav.room) != null, onBack = back)

    CompositionLocalProvider(LocalNavigator provides nav) {
        val closeOver: () -> Unit = { nav.change { if (list.over) dismissList() else closePanel(nav.room) } }
        val toHost: (String) -> Unit = { hostId -> nav.go(Screen.FileViewer.FromFiles(hostFiles(screen) ?: Screen.Files(hostId))) }
        WorkspaceLayout(
            arrangement = arrangement,
            sideOver = !(window.homeNavMode == HomeNavMode.Bottom && !nav.room.panes),
            onDismissOver = closeOver,
            rail = {
                WorkspaceRail(
                    entries = navEntries(vm, sessions),
                    selected = workspace.tab,
                    onSelect = { tab -> nav.leave { select(tab, nav.room) } },
                    listOpen = if (arrangement.listButton) workspace.toggleList(nav.room).list.let { !it.docked && !it.over } else null,
                    corner = nav.room.panes,
                    onToggleList = {
                        nav.change { toggleList(nav.room) }
                        vm.setListKept(nav.workspace.list.kept)
                    },
                )
            },
            list = { ListPage(app, arrangement, sessions) },
            middle = {
                when {
                    terminal != null && session == null && held == null -> GoneSession(app, terminal.sessionId)
                    terminal != null -> key(terminal.sessionId) {
                        if (session != null) SessionVisit(app, session, terminal.visit)
                        if (screen is Screen.FileViewer) DocumentPage(app, screen)
                        else if (session != null) TerminalPage(app, terminal, session, arrangement, stays = openSessionsRequest == null, pickAttachments, back)
                        if (session != null && !nav.room.panes && arrangement.side == Place.OVER && window.homeNavMode == HomeNavMode.Bottom) {
                            ForwardsSide(session, sheet = true, onClose = closeOver)
                        }
                    }
                    screen is Screen.Files -> FilesPage(app, FilesPlace.OfHost(screen.hostId), null, FilesForm.PAGE, toHost, {}, back)
                    screen is Screen.FileViewer -> DocumentPage(app, screen)
                    else -> SettingsPage(app, screen, back)
                }
            },
            side = {
                if (terminal != null && session != null) {
                    val over = arrangement.side != Place.BESIDE
                    if (arrangement.side == Place.WHOLE) FilesPage(
                        app, FilesPlace.OfSession(session.id), session, FilesForm.PAGE,
                        onOpenDocument = { nav.go(Screen.FileViewer.FromPanel(it, terminal)) }, onSentToTerminal = closeOver, onBack = back,
                    ) else SideColumn(app, terminal, session, over, openPath(vm, screen), closeOver)
                }
            },
            filesList = {
                (screen as? Screen.FileViewer.FromFiles)?.let { page ->
                    FilesPage(app, page.place, null, FilesForm.LIST, toHost, {}, onBack = { nav.leave { go(page.back.back) } }, openPath = openPath(vm, screen))
                }
            },
        )
        AppSheets(app)
        AppDialogs(app)
        AppUpdate(vm.updates, work = vm::workInUse)
    }
}

/** 80 columns of the terminal's font, whose advance is about 0.6 of its size. */
private fun terminalColumnsDp(fontSize: Float, letterSpacing: Float): Float =
    WorkspaceRoom.COLUMNS * fontSize * (0.6f + letterSpacingEm(letterSpacing)) + 24

private fun ownsBack(screen: Screen) = screen is Screen.Edit || screen is Screen.NetworkEdit || screen is Screen.KeyEdit ||
    screen is Screen.SshImport || screen is Screen.SshImportKeys || screen is Screen.SyncSetup || screen is Screen.FileViewer

@Composable
private fun openPath(vm: MokeViewModel, screen: Screen): String? =
    (screen as? Screen.FileViewer)?.takeIf { it !is Screen.FileViewer.FromTerminal }?.let { vm.files(it.place).viewer.collectAsState().value.path }

/** Files are connected while they, or a document from them, are on screen, and remembered as long as their session or page lasts. */
@Composable
private fun KeepFiles(vm: MokeViewModel, nav: Navigator, arrangement: PaneLayout) {
    val screen = nav.screen
    val session = screen.sessionId
    val panel = session != null && arrangement.side != Place.NONE && nav.workspace.panel == SidePanel.FILES
    val shown = buildSet {
        if (panel) add(FilesPlace.OfSession(session))
        if (screen is Screen.FileViewer) add(screen.place)
        if (screen is Screen.Files) add(FilesPlace.OfHost(screen.hostId))
    }
    shown.forEach { place ->
        key(place) {
            DisposableEffect(place) {
                val files = vm.files(place)
                when (place) {
                    is FilesPlace.OfSession -> vm.sessions.get(place.sessionId)?.takeUnless { it.host.isTelnet }?.let { ts -> files.show(ts.host, ts.takeIf { it.alive.value }) }
                    is FilesPlace.OfHost -> files.reconnect()
                    is FilesPlace.FromTerminal -> vm.sessions.get(place.sessionId)?.let(files::showAgain)
                }
                // Turning to another session is often followed by coming back.
                onDispose { vm.hideFiles(place, soon = nav.screen.sessionId.let { it != null && it != session }) }
            }
        }
    }
    // Coming back to a list whose connection ended for a login, or whose host leads elsewhere by now.
    val listed = when {
        screen is Screen.Files -> FilesPlace.OfHost(screen.hostId)
        panel -> FilesPlace.OfSession(checkNotNull(session))
        arrangement.filesList -> (screen as? Screen.FileViewer)?.place
        else -> null
    }
    LaunchedEffect(listed, screen) { listed?.let { vm.files(it).reconnect() } }
    // The settings lie in front of what is open, which is there when they are left.
    val host = hostFiles(nav.workspace.work)?.hostId
    DisposableEffect(host) { onDispose { if (host != null && hostFiles(nav.workspace.work)?.hostId != host) vm.closeFiles(FilesPlace.OfHost(host)) } }
}

/** A session that is not there may still be on its way, as after reconnecting. */
@Composable
private fun GoneSession(app: AppPages, id: String) {
    LaunchedEffect(id, app.pending) {
        if ("session:$id" !in app.pending) app.nav.change { retain(app.vm.sessions.sessions.value.map { it.id }, app.nav.room) }
    }
}

@Composable
private fun navEntries(vm: MokeViewModel, sessions: List<com.briqt.moke.terminal.TermSession>): List<NavEntry> {
    val update by vm.updateInfo.collectAsState()
    val leaving by vm.leaving.collectAsState()
    return navEntries(sessions, update.takeUnless { leaving != Leaving.NOT })
}

/** Hosts, sessions or the menu of the settings: beside the page, over it, or alone. */
@Composable
private fun ListPage(app: AppPages, arrangement: PaneLayout, sessions: List<com.briqt.moke.terminal.TermSession>) {
    val vm = app.vm
    val nav = app.nav
    val context = LocalContext.current
    val tab = nav.workspace.tab
    val page = nav.screen
    val hosts by vm.hosts.collectAsState()
    val hostsState by vm.hostsState.collectAsState()
    val credentialsUnreadable by vm.credentialsUnreadable.collectAsState()
    val hostGroupOrder by vm.hostGroupOrder.collectAsState()
    val hostCollapsedGroups by vm.hostCollapsedGroups.collectAsState()
    val sessionGroupBy by vm.sessionGroupBy.collectAsState()
    val sessionSortBy by vm.sessionSortBy.collectAsState()
    val sessionGroupOrder by vm.sessionGroupOrder.collectAsState()
    val sessionCollapsedGroups by vm.sessionCollapsedGroups.collectAsState()
    val keyboardMode by vm.keyboardMode.collectAsState()
    val confirmClose by vm.confirmCloseSession.collectAsState()
    val remoteCloseAction by vm.remoteCloseAction.collectAsState()
    val leaving by vm.leaving.collectAsState()
    val movedOut = leaving != Leaving.NOT
    val updateInfo = vm.updateInfo.collectAsState().value.takeUnless { movedOut }
    val networks by vm.networks.collectAsState()
    val networkLive by vm.networkLive.collectAsState()
    val networksState by vm.networksState.collectAsState()
    val keys by vm.keys.collectAsState()
    val keysState by vm.keysState.collectAsState()
    val settingsStartedOver by vm.settingsStartedOver.collectAsState()
    val syncSettings by vm.syncSettings.collectAsState()
    // With what it had open, such as a question whether to delete a host.
    key(movedOut) { HomeScreen(
        tab = tab,
        place = arrangement.list,
        panes = nav.room.panes,
        bar = arrangement.nav == Nav.BAR,
        shown = page,
        moved = if (movedOut) ({ padding -> MovedPage(vm, leaving, padding) }) else null,
        onTab = { next -> nav.leave { select(next, nav.room) } },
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
        onAddHost = { nav.leave { go(Screen.Edit(null, landing(work))) } },
        onEditHost = { host -> nav.leave { go(Screen.Edit(host.id, landing(work))) } },
        onOpenHostFiles = { host ->
            nav.ask {
                nav.change { go(Screen.Files(host.id, behindFiles(work))) }
                vm.files(FilesPlace.OfHost(host.id)).openRecent(host)
            }
        },
        onDuplicateHost = { vm.duplicate(it) },
        onDeleteHost = { vm.delete(it) },
        onConnectHost = app.connector::open,
        onReorderHosts = { vm.reorderHosts(it) },
        onOpenSession = { id -> if (id == page.sessionId) nav.change { dismissList() } else nav.leave { show(id) } },
        onOpenSessionFiles = { ts -> nav.leave { go(if (ts.id == work.sessionId) checkNotNull(work.terminal) else Screen.Terminal(ts.id)).let { if (it.side.docked || !it.side.over) it.open(SidePanel.FILES, nav.room) else it } } },
        onCloseSession = { id -> if (id == page.sessionId) nav.ask { vm.closeSession(id) } else vm.closeSession(id) },
        onCloseEndedSessions = { if (sessions.any { it.id == page.sessionId && !it.alive.value }) nav.ask { vm.closeEndedSessions() } else vm.closeEndedSessions() },
        onDuplicateSession = { id -> nav.ask { app.launchSessionRequest("duplicate:$id", nav.screen, context) { vm.duplicateSession(id) } } },
        onReorderSessions = { vm.reorderSessions(it) },
        onListRemote = { id -> vm.sessions.get(id)?.let { app.openRemote(it) } },
        keyboardMode = keyboardMode,
        confirmClose = confirmClose,
        remoteCloseAction = remoteCloseAction,
        updateInfo = updateInfo,
        onOpenAppearance = { nav.leave { go(Screen.Appearance) } },
        onOpenTerminalSettings = { nav.leave { go(Screen.TerminalSettings) } },
        onOpenAbout = { nav.leave { go(Screen.About) } },
        networks = networks,
        networkLive = networkLive,
        onOpenNetworks = { nav.leave { go(Screen.Networks) } },
        keys = keys,
        keyState = keysState,
        onOpenKeys = { nav.leave { go(Screen.Keys) } },
        onOpenSync = { nav.leave { go(Screen.Sync) } },
        syncSubtitle = when (val state = syncSettings) {
            MokeViewModel.SyncSettingsState.Loading -> ""
            is MokeViewModel.SyncSettingsState.Ready -> syncSummary(state.settings)
            is MokeViewModel.SyncSettingsState.Unreadable -> stringResource(R.string.sync_config_unreadable)
        },
        settingsStartedOver = settingsStartedOver,
        onConfirmStartedOver = { vm.confirmSettingsStartedOver() },
        hostsState = hostsState,
        networkState = networksState,
        onRetryReads = vm::retryNetworkReads,
        onEndTmux = { id, selection, onlyIfAlone -> vm.sessions.get(id)?.let { vm.tmuxEndCurrent(it, selection, onlyIfAlone) } ?: false },
        onTmuxRefresh = { id -> vm.sessions.get(id)?.let { vm.refreshTmux(it) } },
    ) }
}

/** Where a form that is opened from the list leads back to: what was in the middle, but not another form. */
internal fun landing(page: Screen): Screen =
    generateSequence(page, ::openedFrom).firstOrNull { it is Screen.Terminal || it is Screen.FileViewer || it is Screen.Files || it is Screen.Home } ?: Screen.Home

/** Where the files of a host lead back to. Those of one host take the place of another's, which are let go. */
internal fun behindFiles(page: Screen): Screen = generateSequence(page, ::openedFrom).map(::landing).firstOrNull { hostFiles(it) == null } ?: Screen.Home

/** Things that happen by themselves, whatever is shown. */
@Composable
private fun AppNotices(vm: MokeViewModel, screen: Screen) {
    val context = LocalContext.current
    val restoredLanguagePending by vm.restoredLanguagePending.collectAsState()
    // Apply a restored language once the backup page is left, whichever way it was left.
    LaunchedEffect(screen is Screen.SyncBackup, restoredLanguagePending) {
        if (restoredLanguagePending && screen !is Screen.SyncBackup && vm.consumeRestoredLanguage()) (context as? android.app.Activity)?.recreate()
    }
    val networkNotice by vm.networkNotice.collectAsState()
    LaunchedEffect(networkNotice) {
        val text = networkNotice ?: return@LaunchedEffect
        vm.consumeNetworkNotice()
        Toast.makeText(context, text, Toast.LENGTH_LONG).show()
    }
    // Each login opens its page by itself once, however often this is rebuilt; returning to the app remains a user action.
    val loginPages by vm.loginPages.collectAsState()
    loginPages.forEach { page ->
        key(page.network) { LaunchedEffect(page) { vm.autoLoginUrl(page)?.let { openLoginPage(context, it) } } }
    }
    val tab = LocalNavigator.current?.workspace?.tab
    LaunchedEffect(screen, tab) { CrashBreadcrumbs.record(breadcrumb(screen, tab ?: HomeTab.Connections), context.applicationContext) }
}

private fun breadcrumb(screen: Screen, tab: HomeTab): Breadcrumb = when (screen) {
    is Screen.Home -> when (tab) {
        HomeTab.Connections -> Breadcrumb.HOME_CONNECTIONS
        HomeTab.Sessions -> Breadcrumb.HOME_SESSIONS
        HomeTab.Settings -> Breadcrumb.HOME_SETTINGS
    }
    is Screen.Edit, is Screen.SshImport, is Screen.SshImportKeys -> Breadcrumb.HOST_EDIT
    is Screen.Terminal -> Breadcrumb.TERMINAL
    is Screen.Appearance -> Breadcrumb.APPEARANCE
    is Screen.TerminalSettings -> Breadcrumb.TERMINAL_SETTINGS
    is Screen.ExtraKeysSettings -> Breadcrumb.EXTRA_KEYS_SETTINGS
    is Screen.Fonts -> Breadcrumb.FONTS
    is Screen.About, is Screen.Licenses -> Breadcrumb.ABOUT
    is Screen.Diagnostics -> Breadcrumb.DIAGNOSTICS
    is Screen.Networks -> Breadcrumb.NETWORKS
    is Screen.NetworkEdit -> Breadcrumb.NETWORK_EDIT
    is Screen.Keys -> Breadcrumb.KEYS
    is Screen.KeyEdit -> Breadcrumb.KEY_EDIT
    is Screen.Sync -> Breadcrumb.SYNC
    is Screen.SyncSetup -> Breadcrumb.SYNC_SETUP
    is Screen.SyncBackup -> Breadcrumb.SYNC_BACKUP
    is Screen.Files -> Breadcrumb.FILES
    is Screen.FileViewer -> Breadcrumb.FILE_VIEWER
}

/** Questions that a connection waits on, and the offer after a crash. They come up over any page. */
@Composable
private fun AppDialogs(app: AppPages) {
    val vm = app.vm
    val nav = app.nav
    val hostKeyRequest by vm.hostKeyRequest.collectAsState()
    val hostKeyChange by vm.hostKeyChange.collectAsState()
    val sshAuthRequests by TailscaleSshAuth.pending.collectAsState()
    val pendingExitPrompt by vm.pendingExitPrompt.collectAsState()
    val networks by vm.networks.collectAsState()
    val asked = hostKeyRequest != null || hostKeyChange != null
    if (nav.screen is Screen.Home && !asked && sshAuthRequests.isEmpty()) pendingExitPrompt?.let { report ->
        MokeDialog(
            onDismissRequest = { vm.dismissExitPrompt() },
            title = { Text(stringResource(R.string.diag_exit_prompt_title)) },
            text = { Text(stringResource(R.string.diag_exit_prompt_body), Modifier.verticalScroll(rememberScrollState())) },
            confirmButton = {
                TextButton(onClick = {
                    vm.dismissExitPrompt()
                    nav.go(Screen.Diagnostics(initialReportId = report.reportId, back = nav.screen))
                }) { Text(stringResource(R.string.diag_exit_prompt_view)) }
            },
            dismissButton = { TextButton(onClick = { vm.dismissExitPrompt() }) { Text(stringResource(R.string.diag_exit_prompt_dismiss)) } },
        )
    }
    ConnectPrompt(app.connector) { host, recovery ->
        when (recovery.kind) {
            RecoveryKind.LOGIN_NETWORK, RecoveryKind.VIEW_NETWORK, RecoveryKind.EDIT_NETWORK -> nav.ask { app.editNetwork(recovery, landing(nav.screen)) }
            RecoveryKind.EDIT_HOST -> nav.ask { app.editHost(app.recoveryHost(host, recovery), landing(nav.screen)) }
            RecoveryKind.RETRY, RecoveryKind.USE_SSH -> Unit
        }
    }
    if (!asked) sshAuthRequests.firstOrNull()?.let { request -> key(request.id) { TailscaleSshDialog(request) } }
    // 首连指纹确认：连接线程正卡在这上面等答案，所以不管当前在哪个页面发起的连接，都要能弹出来。
    hostKeyRequest?.let { req ->
        HostKeyConfirmDialog(
            request = req,
            targetLabel = hostKeyTargetLabel(req.target, networks),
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
    MoveDialogs(app)
}

/** 首次连接新主机时的指纹确认弹窗（默认行为；可在设置里改为自动信任）。 */
@Composable
private fun HostKeyConfirmDialog(
    request: HostKeyPrompt.Request,
    targetLabel: HostKeyTargetLabel,
    onTrust: () -> Unit,
    onCancel: () -> Unit,
) {
    MokeDialog(
        onDismissRequest = onCancel,
        title = { Text(stringResource(R.string.hostkey_confirm_title)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                Text(
                    targetLabel.address,
                    style = MaterialTheme.typography.bodyMedium,
                )
                targetLabel.networkName?.let { networkName ->
                    Text(networkName, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                // 指纹用等宽字体单独一段：核对逐字符进行，混在正文里更容易看错。
                Text(
                    text = listOf(request.keyType, request.fingerprint)
                        .filter { it.isNotBlank() }
                        .joinToString("\n"),
                    style = MaterialTheme.typography.bodyMedium,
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
    MokeDialog(
        onDismissRequest = onCancel,
        title = { Text(stringResource(R.string.hostkey_changed_title)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                Text(
                    stringResource(R.string.hostkey_changed_detail, targetLabel.address),
                    style = MaterialTheme.typography.bodyMedium,
                )
                targetLabel.networkName?.let { networkName ->
                    Text(networkName, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                Text(
                    stringResource(R.string.hostkey_changed_saved),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = 12.dp),
                )
                Text(request.saved, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurface)
                Text(
                    stringResource(R.string.hostkey_changed_current),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = 12.dp),
                )
                Text(request.current, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurface)
                Text(
                    stringResource(R.string.hostkey_changed_ask),
                    style = MaterialTheme.typography.bodyMedium,
                    modifier = Modifier.padding(top = 12.dp),
                )
            }
        },
        confirmButton = {
            TextButton(onClick = onClear) {
                Text(stringResource(R.string.action_clear_fingerprint), color = MaterialTheme.colorScheme.error)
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
    EditorScaffold(stringResource(title), dirty = { false }, submitting = false, onLeave = close) { padding ->
        Column(
            Modifier.fillMaxSize().padding(padding).verticalScroll(rememberScrollState()).padding(24.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp, Alignment.CenterVertically),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            if (record is StoreResult.Failed) {
                Text(stringResource(storeFailureMessage(record.reason)), color = MaterialTheme.colorScheme.error)
                if (record.reason != StoreFailure.MISSING) {
                    MokeButton(onClick = { attempt++ }) { Text(stringResource(R.string.action_retry)) }
                }
            } else {
                CircularProgressIndicator()
            }
        }
    }
}
