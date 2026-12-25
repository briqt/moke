package com.briqt.moke.ui

import android.widget.Toast
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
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
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.briqt.moke.R
import com.briqt.moke.net.RecoveryKind
import com.briqt.moke.terminal.TermSession
import com.briqt.moke.terminal.TerminalAlerts
import com.briqt.moke.terminal.Tmux
import com.briqt.moke.terminal.TmuxSelection

/** What tmux is asked for belongs to one visit of a session, whether its terminal shows or a document in its place. */
@Composable
internal fun SessionVisit(app: AppPages, ts: TermSession, visit: Any) {
    val vm = app.vm
    val owner = LocalLifecycleOwner.current
    DisposableEffect(ts, visit, owner) {
        vm.enterTmuxVisit(ts, visit)
        val observer = LifecycleEventObserver { _, event -> if (event == Lifecycle.Event.ON_STOP) vm.backgroundTmuxVisit(ts, visit) }
        owner.lifecycle.addObserver(observer)
        if (!owner.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) vm.backgroundTmuxVisit(ts, visit)
        onDispose {
            owner.lifecycle.removeObserver(observer)
            vm.leaveTmuxVisit(ts, visit)
        }
    }
}

/** The request for this visit, once the connection can answer it and nothing more urgent is asked. */
@Composable
private fun tmuxRequest(app: AppPages, ts: TermSession, visit: Any): TmuxSheetRequest? {
    val vm = app.vm
    val request by vm.tmuxSheet.collectAsState()
    val dataReady by ts.dataReady.collectAsState()
    val alive by ts.alive.collectAsState()
    val connectFailed by ts.connectFailed.collectAsState()
    val hostKey by vm.hostKeyRequest.collectAsState()
    val hostKeyChange by vm.hostKeyChange.collectAsState()
    val lifecycle by LocalLifecycleOwner.current.lifecycle.currentStateFlow.collectAsState()
    return request?.takeIf {
        it.visibleFor(ts.scopeKey, visit, dataReady, alive, lifecycle.isAtLeast(Lifecycle.State.STARTED)) && !connectFailed &&
            (it.presented || (hostKey == null && hostKeyChange == null))
    }
}

/** The terminal of [ts], with everything it can lead to. */
@Composable
internal fun TerminalPage(app: AppPages, page: Screen.Terminal, ts: TermSession, arrangement: PaneLayout, pickAttachments: (TermSession, Boolean) -> Unit, onBack: () -> Unit) {
    val vm = app.vm
    val nav = app.nav
    val context = LocalContext.current
    val request = tmuxRequest(app, ts, page.visit)
    // Nothing asks for the user from the session they are looking at.
    DisposableEffect(page.sessionId) {
        TerminalAlerts.visibleSessionId = page.sessionId
        vm.sessions.seen(page.sessionId)
        onDispose {
            if (TerminalAlerts.visibleSessionId == page.sessionId) TerminalAlerts.visibleSessionId = null
            // Leaving the terminal counts as moving on: a pending upload no longer types its paths.
            ts.noteUserInput()
        }
    }
    val reconnectWith = { useSsh: Boolean ->
        app.launchSessionRequest("session:${ts.id}", page, context) {
            vm.refreshNetworkReads()
            if (nav.screen !== page || vm.sessions.get(ts.id) !== ts) return@launchSessionRequest null
            val newId = vm.reconnectSession(ts, useSsh)
            if (newId.isNotBlank() && newId != ts.id) vm.closeSession(ts.id)
            newId
        }
    }
    // 连接失败 → 改配置：失败的会话只有一行报错，关掉它，编辑的是主机的**最新**配置（ts.host 是打开那一刻的快照）。
    val edit = { host: com.briqt.moke.data.HostSummary ->
        if (nav.screen === page) {
            vm.closeSession(ts.id)
            nav.change { retain(vm.sessions.sessions.value.map { it.id }, nav.room) }
            app.editHost(host)
        }
    }
    // Disconnected session with scrollback worth keeping: edit the saved host without closing the session.
    val editKeepingSession = {
        if (nav.screen === page) {
            val current = (vm.hostsState.value as? com.briqt.moke.data.ListState.Ready)
                ?.items?.firstOrNull { it.id == ts.host.id }
            if (current != null) app.editHost(current, page)
        }
    }
    val hostsState by vm.hostsState.collectAsState()
    val hostEligibleForTmuxHint = hostEligibleForTmuxHint(hostsState, ts.host.id)
    val networksState by vm.networksState.collectAsState()
    val keysState by vm.keysState.collectAsState()
    val previewable = remember(ts, hostsState, networksState, keysState, vm.sessions.networkEpoch(ts.network?.id)) {
        vm.canPreviewPath(ts) to vm.terminalPreviewTarget(ts)
    }
    val primaryFontId by vm.primaryFontId.collectAsState()
    val fallbackFontId by vm.fallbackFontId.collectAsState()
    val fontSizeSp by vm.fontSizeSp.collectAsState()
    val lineSpacing by vm.lineSpacing.collectAsState()
    val letterSpacing by vm.letterSpacing.collectAsState()
    val cursorStyle by vm.cursorStyle.collectAsState()
    val cursorBlink by vm.cursorBlink.collectAsState()
    val schemeId by vm.effectiveSchemeId.collectAsState()
    val extraKeysVisible by vm.extraKeysVisible.collectAsState()
    val extraKeysLayout by vm.extraKeysLayout.collectAsState()
    val keyboardMode by vm.keyboardMode.collectAsState()
    val confirmClose by vm.confirmCloseSession.collectAsState()
    val remoteCloseAction by vm.remoteCloseAction.collectAsState()
    val keepScreenOn by vm.keepScreenOn.collectAsState()
    val selecting = request?.mode == TmuxSheetMode.SELECT
    var switching by remember(page.visit) { mutableStateOf(false) }
    val sessions by vm.sessions.sessions.collectAsState()
    TerminalScreen(
        ts = ts,
        primaryFontId = primaryFontId,
        fallbackFontId = fallbackFontId,
        fontSizeSp = fontSizeSp,
        lineSpacing = lineSpacing,
        letterSpacing = letterSpacing,
        cursorStyle = cursorStyle,
        cursorBlink = cursorBlink,
        schemeId = schemeId,
        extraKeysVisible = extraKeysVisible,
        extraKeysLayout = extraKeysLayout,
        keyboardMode = keyboardMode,
        confirmClose = confirmClose,
        remoteCloseAction = remoteCloseAction,
        keepScreenOn = keepScreenOn,
        resolveTypeface = vm.fonts::resolveTypeface,
        panes = nav.room.panes,
        panelOpen = arrangement.side == Place.BESIDE,
        panelDocks = nav.room.side,
        covered = selecting || switching || arrangement.side == Place.OVER || arrangement.list == Place.OVER,
        onSwitchSession = if (nav.room.panes) null else ({ switching = true }),
        othersWant = sessions.filter { it !== ts }.wantAttention(),
        keyboardAway = app.keyboardAway === page.visit,
        onKeyboardAway = { app.keyboardAway = if (it) page.visit else null },
        onBack = onBack,
        onReconnect = { reconnectWith(false) },
        onClose = { vm.closeSession(ts.id) },
        onEditHost = { edit(ts.host) },
        onEditHostKeepingSession = editKeepingSession,
        hostEligibleForTmuxHint = hostEligibleForTmuxHint,
        onRecover = { recovery ->
            when (recovery.kind) {
                RecoveryKind.LOGIN_NETWORK, RecoveryKind.VIEW_NETWORK, RecoveryKind.EDIT_NETWORK -> app.editNetwork(recovery)
                RecoveryKind.EDIT_HOST -> edit(app.recoveryHost(ts.host, recovery))
                RecoveryKind.RETRY -> reconnectWith(false)
                RecoveryKind.USE_SSH -> reconnectWith(true)
            }
        },
        onFontSize = { vm.setFontSize(it) },
        onKeyboardMode = { vm.setKeyboardMode(it) },
        onToggleExtraKeys = { vm.setExtraKeysVisible(!extraKeysVisible) },
        onOpenPanel = { panel -> nav.change { open(panel, nav.room) } },
        onTmuxRefresh = { vm.refreshTmux(ts) },
        onTmuxNew = { name -> app.requestSession("session:${ts.id}", page) { vm.tmuxNew(ts, name) } },
        onEndTmux = { selection, onlyIfAlone -> vm.tmuxEndCurrent(ts, selection, onlyIfAlone) },
        canPreviewPath = previewable.first,
        directoryEvidence = { vm.terminalDirectory(ts) },
        previewTarget = previewable.second,
        onPreviewPath = { path, directory, anchored ->
            val place = FilesPlace.FromTerminal(ts.id)
            if (directory != null && (!vm.confirmTerminalDirectory(ts, directory) || !anchored())) {
                if (nav.screen === page) Toast.makeText(context, R.string.path_directory_changed, Toast.LENGTH_SHORT).show()
            } else if (vm.files(place).preview(ts, path) { nav.screen === page }) {
                nav.go(Screen.FileViewer.FromTerminal(ts.host.id, page, path))
            } else if (nav.screen === page) {
                Toast.makeText(context, R.string.terminal_preview_unavailable, Toast.LENGTH_SHORT).show()
            }
        },
        attachmentUploads = vm.sessions.attachmentUploads,
        onPickAttachments = { pickAttachments(ts, it) },
        onAlerts = { vm.setTerminalAlerts(it) },
    )
    if (selecting) TmuxPicker(app, page, ts, request)
    if (switching) SessionSwitcher(app, onDismiss = { switching = false })
}

/** The choice that is offered right after a host with tmux was opened. */
@Composable
private fun TmuxPicker(app: AppPages, page: Screen.Terminal, ts: TermSession, request: TmuxSheetRequest) {
    val vm = app.vm
    val (state, refresh) = tmuxState(app, ts, request.serial)
    TmuxVisibility(ts, panel = true)
    TmuxPickerDialog(
        state = state,
        targetLabel = tmuxTarget(ts),
        defaultName = Tmux.defaultSessionName(ts.host.displayName),
        onPick = { selection -> app.requestSession("session:${ts.id}", page) { vm.pickTmuxSession(request, selection) } },
        onNew = { name -> app.requestSession("session:${ts.id}", page) { vm.createPickedTmuxSession(request, name) } },
        onRefresh = refresh,
        onPlainShell = { vm.dismissTmuxSheet(request) },
        onPresented = remember(request.serial) { { vm.tmuxSheetPresented(request) } },
    )
}

@Composable
private fun tmuxTarget(ts: TermSession): String {
    val viaJump = ts.jumpHost?.let { stringResource(R.string.tmux_via_jump, it.displayName) }.orEmpty()
    return tmuxTargetLabel(ts.protocol, ts.host.username, ts.host.host, ts.host.port, viaJump)
}

/**
 * Project only read feedback at the UI boundary. Lists, errors and action busy remain the live state; background reads
 * never animate the button.
 */
@Composable
private fun tmuxState(app: AppPages, ts: TermSession, serial: Any): Pair<com.briqt.moke.terminal.TmuxUiState, () -> Unit> {
    val scope = rememberCoroutineScope()
    val feedback = remember(serial) { TmuxRefreshFeedback(scope) }
    DisposableEffect(feedback) { onDispose { feedback.dispose() } }
    val refreshing by feedback.refreshing.collectAsState()
    val state by ts.tmuxState.collectAsState()
    return state.copy(refreshing = refreshing) to { feedback.refresh { app.vm.refreshTmux(ts) } }
}

/** The tmux sessions beside the terminal, or as a sheet over it. [onDone] closes it after a choice, where it is in the way. */
@Composable
internal fun TmuxSide(app: AppPages, terminal: Screen.Terminal, ts: TermSession, sheet: Boolean, onDone: () -> Unit, onClose: () -> Unit) {
    val vm = app.vm
    val nav = app.nav
    val asked by vm.tmuxSheet.collectAsState()
    val request = tmuxRequest(app, ts, terminal.visit)
    // The panel stays while sessions come and go, so it asks anew for each of them.
    LaunchedEffect(ts, terminal.visit, asked == null) { if (asked == null) vm.openTmuxManagement(ts, terminal.visit) }
    DisposableEffect(ts, terminal.visit) { onDispose { vm.tmuxSheet.value?.takeIf { it.visit === terminal.visit && it.mode == TmuxSheetMode.MANAGE }?.let(vm::dismissTmuxSheet) } }
    TmuxVisibility(ts, panel = true)
    if (request == null) {
        if (!sheet) PanelText(stringResource(R.string.tmux_checking))
        return
    }
    val (state, refresh) = tmuxState(app, ts, request.serial)
    val page = nav.screen
    val pick: suspend (TmuxSelection, Boolean) -> Boolean = { selection, alone ->
        app.requestSession("session:${ts.id}", page) { vm.pickTmuxSession(request, selection, detachOthers = alone) }
    }
    TmuxPanel(
        state = state,
        targetLabel = tmuxTarget(ts),
        hostLabel = ts.host.displayName,
        sheet = sheet,
        onDismiss = onClose,
        onDone = onDone,
        onRefresh = refresh,
        onAttach = { pick(it, false) },
        onTakeOver = { pick(it, true) },
        onRename = { selection, name -> vm.tmuxRename(ts, selection, name) },
        onDetach = { selection -> vm.tmuxDetach(ts, selection).also { if (shouldRevealTerminalAfterTmuxAction(it, ts.tmuxState.value)) onDone() } },
        onKill = { selection -> vm.tmuxKill(ts, selection).also { if (shouldRevealTerminalAfterTmuxAction(it, ts.tmuxState.value)) onDone() } },
        onNew = { name -> app.requestSession("session:${ts.id}", page) { vm.createPickedTmuxSession(request, name) } },
        onPresented = remember(request.serial) { { vm.tmuxSheetPresented(request) } },
    )
}

/** Files, tmux sessions and port forwards of the session in front: a column with a tab for each. */
@Composable
internal fun SideColumn(app: AppPages, terminal: Screen.Terminal, ts: TermSession, over: Boolean, openPath: String?, onClose: () -> Unit) {
    val nav = app.nav
    val panel = nav.workspace.panel
    val tmux by ts.tmuxShown.collectAsState()
    val forwards = ts.forwards?.entries?.collectAsState()?.value.orEmpty()
    PanelFrame {
        Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).padding(start = 12.dp, end = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            PanelTabs(
                labels = listOf(
                    Triple(SidePanel.FILES, stringResource(R.string.files_title), 0),
                    Triple(SidePanel.TMUX, "tmux", tmux.sessions.size),
                    Triple(SidePanel.FORWARDS, stringResource(R.string.panel_forwards), forwards.size),
                ),
                selected = panel,
                onSelect = { next -> nav.change { open(next, nav.room) } },
                modifier = Modifier.weight(1f),
            )
            CornerButton(open = true, atEnd = true, onClick = onClose)
        }
        Box(Modifier.weight(1f).fillMaxWidth()) {
            key(ts.id) {
                when {
                    ts.host.isTelnet -> PanelText(stringResource(R.string.panel_telnet))
                    panel == SidePanel.FILES -> FilesPage(
                        app, FilesPlace.OfSession(ts.id), ts, FilesForm.PANEL,
                        onOpenDocument = { nav.go(Screen.FileViewer.FromPanel(it, terminal)) },
                        onSentToTerminal = { nav.go(terminal); if (over) onClose() },
                        onBack = onClose, openPath = openPath,
                    )
                    panel == SidePanel.TMUX -> TmuxSide(app, terminal, ts, sheet = false, onDone = { if (over) onClose() }, onClose = onClose)
                    else -> ForwardsSide(ts, sheet = false, onClose = onClose)
                }
            }
        }
    }
}

@Composable
internal fun ForwardsSide(ts: TermSession, sheet: Boolean, onClose: () -> Unit) {
    val context = LocalContext.current
    ts.forwards?.let { forwards ->
        ForwardPanel(
            forwards = forwards,
            hostLabel = ts.host.displayName,
            sheet = sheet,
            onOpen = { openWebUrl(context, it) },
            onCopy = { copyToClipboard(context, it) },
            onDismiss = onClose,
        )
    } ?: if (!sheet) PanelText(stringResource(R.string.fwd_empty)) else Unit
}

@Composable
private fun PanelText(text: String) {
    Column(Modifier.fillMaxSize().padding(20.dp)) {
        Text(text, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}
