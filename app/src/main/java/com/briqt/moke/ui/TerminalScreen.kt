package com.briqt.moke.ui

import android.content.Context
import android.view.ViewTreeObserver
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.MutableTransitionState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.imeAnimationTarget
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.isImeVisible
import androidx.compose.foundation.layout.mandatorySystemGestures
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBars
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.layoutId
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.briqt.moke.R
import com.briqt.moke.core.uniffi.MoshHealth
import com.briqt.moke.core.uniffi.MoshSendFailure
import com.briqt.moke.core.uniffi.MoshStatus
import com.briqt.moke.core.uniffi.SessionCloseAction
import com.briqt.moke.core.uniffi.TextAction
import com.briqt.moke.core.uniffi.TextEntity
import com.briqt.moke.data.KeyboardMode
import com.briqt.moke.data.RemoteCloseAction
import com.briqt.moke.data.ScrollMode
import com.briqt.moke.data.SessionPersistence
import com.briqt.moke.net.NetworkRecovery
import com.briqt.moke.net.RecoveryKind
import com.briqt.moke.terminal.BackgroundKeepalive
import com.briqt.moke.terminal.ContentSelection
import com.briqt.moke.terminal.Draft
import com.briqt.moke.terminal.ExtraInput
import com.briqt.moke.terminal.KernelTerminal
import com.briqt.moke.terminal.KeyId
import com.briqt.moke.terminal.ModKind
import com.briqt.moke.terminal.ModState
import com.briqt.moke.terminal.Modifiers
import com.briqt.moke.terminal.PortForwards
import com.briqt.moke.terminal.TermSession
import com.briqt.moke.terminal.TerminalController
import com.briqt.moke.terminal.TerminalDirectory
import com.briqt.moke.terminal.TerminalGlyphs
import com.briqt.moke.terminal.TerminalThemes
import com.briqt.moke.terminal.TmuxSelection
import com.briqt.moke.terminal.attach.AttachmentUploads
import com.briqt.moke.ui.theme.MokeDimens
import com.briqt.moke.ui.theme.MokeIcons
import com.briqt.moke.ui.theme.MokeShapes
import com.termux.view.TerminalView
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
internal fun TerminalCanvas(view: TerminalView, controller: TerminalController, modifier: Modifier) {
    androidx.compose.runtime.key(view) {
        val failed by controller.engineFailed.collectAsState()
        val notice by controller.staticNotice.collectAsState()
        if (failed) {
            Box(
                modifier.background(MaterialTheme.colorScheme.surface).padding(16.dp),
                contentAlignment = Alignment.Center,
            ) {
                InfoNote(stringResource(R.string.terminal_engine_error), error = true)
            }
        } else if (notice != null) {
            Box(
                modifier.background(MaterialTheme.colorScheme.surface).padding(16.dp),
                contentAlignment = Alignment.Center,
            ) {
                InfoNote(notice.orEmpty(), error = true)
            }
        } else {
            AndroidView(factory = { view }, modifier = modifier.clipToBounds())
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class, androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
@Composable
fun TerminalScreen(
    ts: TermSession,
    primaryFontId: String,
    fallbackFontId: String,
    fontSizeSp: Float,
    lineSpacing: Float,
    letterSpacing: Float,
    cursorStyle: Int,
    cursorBlink: Boolean,
    schemeId: String,
    extraKeysVisible: Boolean,
    extraKeysLayout: String,
    keyboardMode: KeyboardMode,
    confirmClose: Boolean,
    remoteCloseAction: RemoteCloseAction = RemoteCloseAction.ASK,
    keepScreenOn: Boolean,
    resolveTypeface: (String, String) -> android.graphics.Typeface,
    onBack: () -> Unit,
    onReconnect: () -> Unit,
    onClose: () -> Unit,
    onEditHost: () -> Unit,
    /** Opens the host editor while keeping the disconnected session and its scrollback intact. */
    onEditHostKeepingSession: () -> Unit = onEditHost,
    /** Whether the host currently has tmux disabled and supports tmux. */
    hostEligibleForTmuxHint: Boolean = false,
    /** 连接因网络需要登录而失败时去登录（登录完回到这里，由用户点重连）。 */
    onLoginNetwork: (com.briqt.moke.data.NetworkSummary) -> Unit = {},
    onFontSize: (Float) -> Unit,
    onKeyboardMode: (KeyboardMode) -> Unit,
    onToggleExtraKeys: () -> Unit,
    /** Whether other pages show beside this one; then nothing leads back, and what is beside has its place in the bar. */
    panes: Boolean = false,
    /** Whether files, tmux and forwards are open beside the terminal. */
    panelOpen: Boolean = false,
    /** Whether they open beside it, and so leave the keyboard alone. */
    panelDocks: Boolean = false,
    /** Whether something lies over the terminal. */
    covered: Boolean = false,
    /** Offers the other sessions, from the title. */
    onSwitchSession: (() -> Unit)? = null,
    /** Whether one of those wants the user. */
    othersWant: Boolean = false,
    onOpenPanel: (SidePanel) -> Unit,
    /** Shows what goes on at the host, whether it is open here or not. */
    onOpenRemote: () -> Unit,
    /** Whether the keyboard was put away for something else and comes back after it. */
    keyboardAway: Boolean = false,
    onKeyboardAway: (Boolean) -> Unit = {},
    onTmuxRefresh: () -> Unit,
    onTmuxNew: suspend (String) -> Boolean,
    canPreviewPath: Boolean,
    /**
     * Absolute file and, for a relative spelling, the directory evidence it was resolved against with a check
     * that the pane anchor it was measured from still holds.
     */
    onPreviewPath: suspend (String, com.briqt.moke.terminal.TerminalDirectory?, () -> Boolean) -> Unit,
    /** The connection target a preview reads from, as the app labels it, or null. */
    previewTarget: String? = null,
    /** Working directory the session can vouch for without a remote probe, or null. */
    directoryEvidence: () -> com.briqt.moke.terminal.TerminalDirectory? = { null },
    onEndTmux: suspend (TmuxSelection, Boolean) -> Boolean = { _, _ -> false },
    attachmentUploads: AttachmentUploads,
    onPickAttachments: (images: Boolean) -> Unit,
    onAlerts: (Boolean) -> Unit = {},
    onRecover: (NetworkRecovery) -> Unit = { recovery ->
        when (recovery.kind) {
            RecoveryKind.LOGIN_NETWORK, RecoveryKind.VIEW_NETWORK, RecoveryKind.EDIT_NETWORK -> recovery.network?.let(onLoginNetwork)
            RecoveryKind.EDIT_HOST -> onEditHost()
            RecoveryKind.RETRY -> onReconnect()
            RecoveryKind.USE_SSH -> Unit
        }
    },
) {
    val context = LocalContext.current
    val resources = LocalResources.current
    val density = LocalDensity.current.density
    val keyboard = LocalSoftwareKeyboardController.current
    val title by ts.displayTitle.collectAsState()
    val alive by ts.alive.collectAsState()
    val dataReady by ts.dataReady.collectAsState()
    val connectFailed by ts.connectFailed.collectAsState()
    val disconnected by ts.disconnected.collectAsState()
    val endedInBackground by ts.endedInBackground.collectAsState()
    val loginNetwork by ts.loginNetwork.collectAsState()
    val recovery by ts.recovery.collectAsState()
    val heldPlacement by ts.controller.heldPlacement.collectAsState()
    // Read only through what the page shows of it, so that nothing here is composed again for the rest.
    val tmuxShown = ts.tmuxShown.collectAsState()
    val observeCurrent = observesCurrentTmux(ts.usesMosh, ts.host.persistence == SessionPersistence.TMUX, ts.tmuxIntent)
    val endNotice = remember(ts) { derivedStateOf { terminalEndNotice(tmuxShown.value, alive, connectFailed, disconnected) } }.value
    val withTmux by remember(ts) { derivedStateOf { usesTmux(ts.host.persistence, tmuxShown.value) } }
    val tmuxRoute = if (ts.jumpHost != null) {
        stringResource(R.string.tmux_via_jump, ts.jumpHost.displayName)
    } else {
        ""
    }
    val tmuxTargetLabel = tmuxTargetLabel(ts.protocol, ts.host.username, ts.host.host, ts.host.port, tmuxRoute)
    var showAttachmentSources by remember(ts) { mutableStateOf(false) }
    val forwardEntries by (ts.forwards?.entries ?: NO_FORWARDS).collectAsState()
    // 键盘模式选择弹窗 / 关闭会话二次确认弹窗。
    var showInputDialog by remember(ts.id) { mutableStateOf(false) }
    val telnetCharset by ts.telnetCharset.collectAsState()
    val telnetBackspace by ts.telnetBackspace.collectAsState()
    var swipeMode by remember(ts.id) { mutableStateOf(ScrollMode.SMART) }
    var closeTarget by remember(ts.id) { mutableStateOf<SessionCloseTarget?>(null) }
    var showNewTmux by remember(ts.id) { mutableStateOf(false) }
    fun requestClose() {
        keyboard?.hide()
        if (closeTarget != null) return
        val now = ts.tmuxState.value
        when (val action = sessionCloseAction(now, confirmClose, remoteCloseAction, observeCurrent, alive)) {
            SessionCloseAction.CLOSE -> onClose()
            SessionCloseAction.ASK, SessionCloseAction.END_REMOTE -> closeTarget = freezeSessionCloseTarget(
                now,
                title,
                tmuxTargetLabel,
                observeCurrent,
                autoEnd = action == SessionCloseAction.END_REMOTE,
            )
        }
    }
    // Plain SSH (including non-POSIX hosts) is not auto-probed. Explicit tmux requests/panels
    // observe only while visible; stopping the UI loop never closes a terminal or its network.
    val lifecycleOwner = LocalLifecycleOwner.current
    val previewAvailable by rememberUpdatedState(canPreviewPath)
    val previewPath by rememberUpdatedState(onPreviewPath)
    val currentDirectory by rememberUpdatedState(directoryEvidence)
    // Output below the cursor when a pane directory is first seen, while the observation can vouch for the
    // screen, is taken to be written under it. Every observation of a pane is looked at, so an anchor dropped by
    // an invalidating observation, a resize or leaving the page is taken again only from a newer observation.
    LaunchedEffect(ts.id) {
        ts.tmuxState.map { state ->
            val usable = state.currentPane?.takeIf { TerminalDirectory.usablePaneKey(it) != null }
            state.settled() to usable?.generation
        }.distinctUntilChanged().flowOn(Dispatchers.Default).collect {
            val pane = currentDirectory()?.takeIf { it.pane }
            ts.controller.notePaneDirectory(pane?.key, pane?.ready == true, pane?.observed?.generation ?: 0L)
        }
    }
    TmuxVisibility(ts, unknown = closeTarget?.unknown == true)
    // 修饰键三态（一次性/锁定/关）：附加键与面板共用一份状态，并同步给 controller 供 IME 输入使用。
    var mods by remember(ts.id) { mutableStateOf(Modifiers()) }
    val extraKeyConfig = remember(extraKeysLayout) { ExtraKeyLayout.parseConfig(extraKeysLayout) }
    val panelKeys = remember(extraKeyConfig) { panelSections(extraKeyConfig) }
    val extraKeyRows = remember(extraKeyConfig) { ExtraKeyLayout.rows(extraKeyConfig) }
    // 全键盘面板是否展开（浮在终端之上，不挤压终端 → 不触发远端 resize）。
    var keysOpen by remember(ts.id) { mutableStateOf(false) }

    var showComposer by remember(ts.id) { mutableStateOf(false) }
    var keyboardBefore by remember(ts.id) { mutableStateOf(false) }
    /** Another value gives the line of text the keyboard again. */
    var composerFocus by remember(ts.id) { mutableIntStateOf(0) }
    // 终端本地滚屏文本查找（浮在画布顶部，零 SIGWINCH）。
    var searchOpen by remember(ts.id) { mutableStateOf(false) }
    var searchQuery by remember(ts.id) { mutableStateOf("") }
    var searchCurrent by remember(ts.id) { mutableIntStateOf(0) }
    var searchTotal by remember(ts.id) { mutableIntStateOf(0) }
    var selectingText by remember(ts.id) { mutableStateOf(false) }
    // 顶栏 ⋮ 里的「修改标题」弹窗开关。
    var showTitleDialog by remember(ts.id) { mutableStateOf(false) }
    val draft by ts.draft.collectAsState()
    // 捏合缩放提示（持有当前 sp，非空即显示；2 秒后自动消失）。
    var zoomHintSp by remember(ts.id) { mutableStateOf<Float?>(null) }
    // 当前滚屏位置（0 = 底部）：翻进历史时给一个「跳到底部」入口。
    // 此前回到底部只有两条路——反复滑，或随便敲个键（那会真的把字节发给远端）。
    var topRow by remember(ts.id) { mutableIntStateOf(0) }
    // 链接或路径的菜单：单击链接弹出（从未触碰时一段时间后自动收起）；长按选中时随选区存在。
    var entityMenu by remember(ts.id) { mutableStateOf<EntityMenuState?>(null) }
    // Cancelling a card ends its engine-held selection at once, even if the card never showed; disposal repeats it.
    fun dropCard() {
        entityMenu?.let { ts.controller.cardClosed(it.selection) }
        entityMenu = null
    }
    var boundSelectionOwner by remember(ts.id) { mutableStateOf<ContentSelection?>(null) }
    var searchBarHeightPx by remember(ts.id) { mutableIntStateOf(0) }
    var attachmentHeightPx by remember(ts.id) { mutableIntStateOf(0) }
    var viewportHeightPx by remember(ts.id) { mutableIntStateOf(0) }
    // 再点同一个链接也要重新计时。
    var linkTapAt by remember(ts.id) { mutableLongStateOf(0L) }
    // Once the user reads, scrolls or picks in the menu it stays until they close it or act.
    var entityMenuTouched by remember(ts.id) { mutableStateOf(false) }
    LaunchedEffect(entityMenu, linkTapAt, entityMenuTouched) {
        if (entityMenu?.bound == false && !entityMenuTouched) { delay(LINK_BAR_VISIBLE_MS); dropCard() }
    }
    // An engine-held selection ends with its card, also when the page goes away, unless a drag made it a range.
    DisposableEffect(entityMenu) {
        val menu = entityMenu
        onDispose { if (menu != null) ts.controller.cardClosed(menu.selection) }
    }

    val controller = ts.controller
    val scope = rememberCoroutineScope()
    // View 按会话 id 记忆：切换会话得到全新 View，attach 到既有 session 后滚屏/连接保留。
    val view = remember(ts.id) { TerminalView(context, null).apply { setGlyphPainter(TerminalGlyphs()) } }
    val imeFallback = remember(ts.id) { TerminalImeFallback() }
    val composeView = LocalView.current
    var windowFocused by remember(ts.id, composeView) { mutableStateOf(composeView.hasWindowFocus()) }
    val ignoringBatteryOptimizations = rememberIgnoringBatteryOptimizations(windowFocused)
    val endedByRestraint by ts.endedByRestraint.collectAsState()
    var inputBudget by remember(ts.id) { mutableStateOf(TerminalInputBudget(0, 0, 0)) }
    var inputAttempt by remember(ts.id) { mutableIntStateOf(0) }
    val requestKeyboard = {
        imeFallback.requestKeyboard().also { if (it) inputAttempt++ }
    }
    val imeVisible = WindowInsets.isImeVisible
    val imeInset = with(LocalDensity.current) {
        terminalImeInsetPx(
            imeBottom = WindowInsets.ime.getBottom(this),
            imeTargetBottom = WindowInsets.imeAnimationTarget.getBottom(this),
            navBottom = WindowInsets.navigationBars.getBottom(this),
        )
    }
    val dialogOpen = covered || showTitleDialog ||
        showInputDialog ||
        closeTarget != null || showNewTmux
    fun putKeyboardAway() {
        if (imeVisible) onKeyboardAway(true)
        keyboard?.hide()
    }
    LaunchedEffect(covered) { if (covered) putKeyboardAway() }
    fun openComposer() {
        keyboardBefore = imeVisible
        keysOpen = false
        showComposer = true
    }
    /** The keyboard is as it was before, unless there is more to type. */
    fun closeComposer(typing: Boolean = false) {
        showComposer = false
        if (typing || keyboardBefore) controller.showKeyboard() else keyboard?.hide()
    }
    val alone = !dialogOpen && !showAttachmentSources && windowFocused
    LaunchedEffect(ts.id, alone, keyboardAway) {
        if (alone && keyboardAway) {
            onKeyboardAway(false)
            if (showComposer) composerFocus++ else controller.showKeyboard()
        }
    }
    val ownsInputWindow = !dialogOpen && view.isAttachedToWindow
    LaunchedEffect(ts.id, draft.returned) {
        if (!draft.returned) return@LaunchedEffect
        showComposer = true
        composerFocus++
        ts.draft.update { it.copy(returned = false) }
    }
    // A system picker temporarily takes window focus without changing the terminal's input target.
    val nonSelectionInputBlocked by rememberUpdatedState(dialogOpen || showComposer || searchOpen)
    val inputBlocked = dialogOpen || showComposer || searchOpen || selectingText || entityMenu != null
    DisposableEffect(ts, inputBlocked) {
        ts.attachmentInputTracker.setBlocked(inputBlocked)
        onDispose { ts.attachmentInputTracker.setBlocked(false) }
    }
    LaunchedEffect(ts.id, inputBudget, imeInset, imeVisible, ownsInputWindow, windowFocused, inputAttempt) {
        when (imeFallback.update(imeInset, ownsInputWindow, inputBudget, imeVisible, windowFocused)) {
            TerminalImeAction.HIDE -> {
                val attempt = imeFallback.attempt
                // Native terminal focus can vanish at zero height; use the owning window controller.
                composeView.windowInsetsController?.hide(android.view.WindowInsets.Type.ime()) ?: keyboard?.hide()
                scope.launch {
                    delay(2_000)
                    imeFallback.abandonPendingHide(attempt)
                }
            }
            TerminalImeAction.NOTICE -> {
                if (!showComposer && !searchOpen && !view.hasFocus()) view.requestFocus()
                Toast.makeText(context, R.string.terminal_keyboard_space_hidden, Toast.LENGTH_SHORT).show()
            }
            TerminalImeAction.NONE -> Unit
        }
    }

    DisposableEffect(ts.id, composeView) {
        val focusObserver = ViewTreeObserver.OnWindowFocusChangeListener { focused ->
            windowFocused = focused
        }
        composeView.viewTreeObserver.addOnWindowFocusChangeListener(focusObserver)
        controller.view = view
        controller.onKeyboardRequest = requestKeyboard
        view.setTerminalViewClient(controller)
        // 必须可在触摸模式获焦，否则按键/IME 输入会落到其它可聚焦控件。
        view.isFocusable = true
        view.isFocusableInTouchMode = true
        view.keepScreenOn = keepScreenOn
        controller.cursorStyle = cursorStyle
        controller.cursorBlink = cursorBlink
        controller.keyboardMode = keyboardMode
        view.setMokeScrollMode(swipeMode.ordinal)
        view.mokeOnUserInput = Runnable {
            ts.noteUserInput()
            if (entityMenu?.bound == false) dropCard()
            swipeMode = ScrollMode.SMART
            view.setMokeScrollMode(ScrollMode.SMART.ordinal)
        }
        view.mokeOnInputContextChanged = Runnable {
            swipeMode = ScrollMode.SMART
            view.setMokeScrollMode(ScrollMode.SMART.ordinal)
        }
        view.mokeOnTopRowChanged = java.util.function.IntConsumer { row -> topRow = row }
        view.mokeSearchListener = TerminalView.MokeSearchListener { cur, total ->
            searchCurrent = cur
            searchTotal = total
        }
        controller.fontSizeSp = fontSizeSp
        controller.onFontSizeSp = { sp -> onFontSize(sp); zoomHintSp = sp }
        // one-shot 粘滞修饰被输入法按键消费后，熄灭高亮（用一次即取消）；锁定态不受影响。
        controller.onModifiersConsumed = { mods = mods.consumeOnce() }
        // controller 比这个页面活得久：离开时亮着的 Ctrl/Alt 会留在 controller 里，而回来时 mods 是新的，
        // 键上不亮、下一次输入却被加上修饰。进页面时以界面状态为准。
        syncMods(controller, mods)
        var openingContent: kotlinx.coroutines.Job? = null
        controller.selectionSessionId = ts.id
        controller.canPreviewPath = { previewAvailable }
        controller.canForwardLink = { ts.forwards != null && ts.alive.value }
        controller.directoryEvidence = { currentDirectory() }
        // A tap during a selection only ends the selection (the view does not report it as a tap).
        controller.onLinkTapped = { link ->
            keysOpen = false
            entityMenu = EntityMenuState(
                selection = link,
                bound = false,
            )
            entityMenuTouched = false
            linkTapAt = android.os.SystemClock.elapsedRealtime()
        }
        controller.onEntitySelected = { selected ->
            keysOpen = false
            boundSelectionOwner = selected
            entityMenu = EntityMenuState(
                selection = selected,
                bound = true,
            )
            entityMenuTouched = false
        }
        controller.onEntityReleased = { selected ->
            if (boundSelectionOwner === selected) boundSelectionOwner = null
            if (entityMenu?.selection === selected) entityMenu = null
        }
        controller.onHeldEnded = { selected -> if (entityMenu?.selection === selected) entityMenu = null }
        controller.cardAnchorsTop = ::entityMenuAnchorsTop
        controller.onContentAction = { action, selected, choice ->
            openingContent?.cancel()
            val url = choice?.url ?: selected.hit.copyText
            if (action == TextAction.PREVIEW) {
                val file = selected.hit.path?.resolved
                if (file != null) {
                    val relative = selected.hit.entity == TextEntity.RELATIVE_PATH
                    val directory = selected.evidence.source.takeIf { relative }
                    val evidence = selected.evidence
                    val anchored = { directory?.pane != true || controller.anchorHolds(evidence) }
                    openingContent = scope.launch { previewPath(file, directory, anchored) }
                }
            }
            if (action == TextAction.OPEN) openUrl(context, url)
            if (action == TextAction.FORWARD_OPEN) {
                val endpoint = choice?.forward ?: selected.hit.forward
                val forwards = ts.forwards
                if (endpoint != null && forwards != null) {
                    val target = PortForwards.Target(endpoint.port.toInt(), endpoint.host)
                    openingContent = scope.launch {
                        val local = withContext(Dispatchers.IO) { forwards.start(target) }
                        if (controller.view === view && ts.alive.value) {
                            if (local != null) openUrl(context, PortForwards.rewriteToLocal(url, local))
                            else Toast.makeText(context,
                                if (forwards.elsewhere(target)) resources.getString(R.string.session_other_server)
                                else resources.getString(R.string.fwd_open_failed, target.port), Toast.LENGTH_LONG).show()
                        }
                    }
                }
            }
        }
        selectingText = view.isSelectingText
        controller.onCopyModeChanged = { active ->
            selectingText = active
            if (!active) boundSelectionOwner = null
            // A tapped link's menu yields to a new selection; a selection's menu ends with it.
            if (entityMenu?.bound != active) dropCard()
            if (!active && !nonSelectionInputBlocked && entityMenu == null) {
                ts.attachmentInputTracker.setBlocked(false)
            }
        }
        // 终端底色必须由 View 自己铺：vendored TerminalRenderer 只在"单元格背景 ≠ 调色板默认背景"时
        // 才画矩形，默认背景那片区域完全不画 → 露出的是 View/窗口背景。此前应用恒深色才碰巧看着对，
        // 一旦浅色主题（或选了 Nord 这类非纯黑方案）就会串色。
        view.setBackgroundColor(schemeBgColor(schemeId))
        // 注意顺序：先 setTextSize 创建 renderer，再 setTypeface（其读取 mRenderer 不判空）。
        val px = Math.round(fontSizeSp * density)
        view.setTextSize(px)
        view.setTypeface(resolveTypeface(primaryFontId, fallbackFontId))
        view.setFontSpacing(lineSpacing, letterSpacingEm(letterSpacing))
        view.attachSession(ts.session)
        onDispose {
            if (composeView.viewTreeObserver.isAlive) composeView.viewTreeObserver.removeOnWindowFocusChangeListener(focusObserver)
            // 仅解绑 View——会话保持存活以支持多会话跨页；真正结束由会话列表关闭或传输结束触发。
            if (controller.view === view) {
                controller.view = null
                controller.onFontSizeSp = null
                controller.onModifiersConsumed = null
                controller.selectionSessionId = null
                controller.onContentAction = null
                controller.canForwardLink = { false }
                controller.canPreviewPath = { false }
                controller.directoryEvidence = { null }
                controller.onLinkTapped = null
                controller.onEntitySelected = null
                controller.onEntityReleased = null
                controller.onHeldEnded = null
                controller.onKeyboardRequest = null
                controller.onCopyModeChanged = null
                controller.forgetPaneDirectory()
            }
            openingContent?.cancel()
            view.mokeCancelScroll()
            view.setMokeVisibleHeightPx(0)
            view.setMokeSearchTopOverlayPx(0)
            view.clearMokeSearch()
            view.mokeSearchListener = null
            view.mokeOnTopRowChanged = null
            view.mokeOnUserInput = null
            view.mokeOnInputContextChanged = null
            view.setMokeScrollMode(ScrollMode.SMART.ordinal)
        }
    }

    // 进终端页就把键盘焦点交给终端本身（不弹软键盘——那是点击/键盘键的事）。
    // 少了这一步，焦点会停在顶栏返回键上：外接键盘打字全落空，第一次回车激活的是返回键
    // ——用户以为自己在敲命令，实际是退出了会话。isFocusable 只是"能被聚焦"，不等于"已聚焦"。
    LaunchedEffect(ts.id) {
        view.requestFocus()
    }

    // 热切换：设置变更时对当前活动终端即时生效（含空闲会话——强制重绘，不必等新输出）。
    LaunchedEffect(ts.id, primaryFontId, fallbackFontId) {
        view.setTypeface(resolveTypeface(primaryFontId, fallbackFontId))
        view.onScreenUpdated()
    }
    LaunchedEffect(ts.id, fontSizeSp) {
        val px = Math.round(fontSizeSp * density)
        view.setTextSize(px)
        controller.fontSizeSp = fontSizeSp
        view.onScreenUpdated()
    }
    LaunchedEffect(ts.id, lineSpacing, letterSpacing) {
        view.setFontSpacing(lineSpacing, letterSpacingEm(letterSpacing))
        view.onScreenUpdated()
    }
    LaunchedEffect(ts.id, cursorStyle) {
        controller.cursorStyle = cursorStyle
        ts.session.emulator?.setCursorStyle()
        view.onScreenUpdated()
    }
    LaunchedEffect(ts.id, cursorBlink) {
        controller.cursorBlink = cursorBlink
        view.setTerminalCursorBlinkerState(cursorBlink, false)
    }
    // 常亮开关热生效（不必退出会话重进）。
    LaunchedEffect(ts.id, keepScreenOn) { view.keepScreenOn = keepScreenOn }
    LaunchedEffect(ts.id, swipeMode) { view.setMokeScrollMode(swipeMode.ordinal) }
    DisposableEffect(ts.id, lifecycleOwner) {
        val observer = androidx.lifecycle.LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_STOP) {
                swipeMode = ScrollMode.SMART
                view.setMokeScrollMode(ScrollMode.SMART.ordinal)
                view.mokeCancelScroll()
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }
    LaunchedEffect(ts.id, windowFocused, alive, covered, showTitleDialog, closeTarget, showNewTmux) {
        if (!windowFocused || !alive || covered || showTitleDialog || closeTarget != null || showNewTmux) {
            view.mokeCancelScroll()
        }
        if (!alive) swipeMode = ScrollMode.SMART
    }
    // 键盘模式热切换：restartInput 让输入法立刻按新 EditorInfo 重建。
    LaunchedEffect(ts.id, keyboardMode) {
        controller.keyboardMode = keyboardMode
        controller.restartInput()
    }
    // 配色热切换：全局调色板已由 VM 应用，这里刷新本会话 emulator 的调色板并重绘（不清屏）。
    LaunchedEffect(ts.id, schemeId) {
        ts.session.emulator?.resetPalette()
        view.setBackgroundColor(schemeBgColor(schemeId))
        view.onScreenUpdated()
    }
    // 缩放提示 2 秒后消失（每次新的缩放会重置计时）。
    LaunchedEffect(zoomHintSp) {
        if (zoomHintSp != null) {
            delay(2000)
            zoomHintSp = null
        }
    }
    // 附加键收起后修饰键就看不见了，不能让它继续作用在输入法打的字上。
    LaunchedEffect(ts.id, extraKeysVisible) {
        if (!extraKeysVisible) {
            keysOpen = false
            if (mods != Modifiers()) {
                mods = Modifiers()
                syncMods(controller, mods)
            }
        }
    }
    // 布局变更后若移走了「更多」面板触发位或修饰键，立即回收孤立状态防止隐式粘滞。
    LaunchedEffect(ts.id, extraKeysLayout) {
        val flat = extraKeyRows.flatten()
        val hasPanelTrigger = flat.any { key ->
            (key is ExtraKey.Action && key.id == ACTION_PANEL) ||
                (key.secondaryOrNull() as? ExtraKeySecondary.TriggerAction)?.id == ACTION_PANEL
        }
        if (!hasPanelTrigger && keysOpen) {
            keysOpen = false
        }
        val reachableMods = buildSet {
            flat.filterIsInstance<ExtraKey.Mod>().forEach { add(it.kind) }
            if (hasPanelTrigger) {
                panelKeys.flatMap { it.rows.flatten() }
                    .filterIsInstance<ExtraKey.Mod>()
                    .forEach { add(it.kind) }
            }
        }
        val cleaned = Modifiers(
            ctrl = if (ModKind.Ctrl in reachableMods) mods.ctrl else ModState.Off,
            alt = if (ModKind.Alt in reachableMods) mods.alt else ModState.Off,
            shift = if (ModKind.Shift in reachableMods) mods.shift else ModState.Off,
        )
        if (cleaned != mods) {
            mods = cleaned
            syncMods(controller, cleaned)
        }
    }
    var searchFocusToken by remember(ts.id) { mutableIntStateOf(0) }
    fun closeSearch() {
        searchOpen = false
        searchQuery = ""
        searchCurrent = 0
        searchTotal = 0
        view.setMokeSearchTopOverlayPx(0)
        view.clearMokeSearch()
        keyboard?.hide()
        view.requestFocus()
    }
    val searchOverlayPx = if (!searchOpen) {
        0
    } else if (searchBarHeightPx > 0) {
        searchBarHeightPx + with(LocalDensity.current) { 16.dp.roundToPx() }
    } else {
        with(LocalDensity.current) { 84.dp.roundToPx() }
    }
    LaunchedEffect(ts.id, searchOverlayPx) {
        view.setMokeSearchTopOverlayPx(searchOverlayPx)
    }
    LaunchedEffect(ts.id, searchOpen, searchQuery) {
        if (!searchOpen) searchBarHeightPx = 0
        view.setMokeSearchQuery(if (searchOpen) searchQuery else "")
    }
    // Keep TerminalView's bound entity selection synchronized with entityMenu,
    // so clearing entityMenu (for example when opening Search) never leaves orphan selection handles.
    LaunchedEffect(entityMenu, entityMenu?.session?.choice, entityMenu?.session?.hit) {
        val current = entityMenu
        if (current != null && current.bound) {
            boundSelectionOwner = current.selection
        } else if (boundSelectionOwner != null) {
            boundSelectionOwner = null
            if (view.isSelectingText) view.dismissTextSelectionMode()
        }
    }
    LaunchedEffect(windowFocused) {
        if (windowFocused) {
            view.validateSelectionContent()
            entityMenu?.let { menu ->
                if (!controller.current(menu.selection)) {
                    dropCard()
                } else {
                    menu.session.syncHit(menu.selection.hit)
                }
            }
        }
    }
    // 返回键先收起浮在终端上的东西，再离开终端页。
    BackHandler(enabled = selectingText || entityMenu != null || keysOpen || searchOpen || showComposer) {
        when {
            selectingText -> {
                view.dismissTextSelectionMode()
                selectingText = view.isSelectingText
            }
            entityMenu != null -> dropCard()
            keysOpen -> keysOpen = false
            searchOpen -> closeSearch()
            showComposer -> closeComposer()
        }
    }

    if (showAttachmentSources) {
        AttachmentSourceSheet(
            ts, attachmentUploads, tmuxTargetLabel,
            onChoose = { images ->
                showAttachmentSources = false
                onPickAttachments(images)
            },
            onDismiss = { showAttachmentSources = false },
        )
    }

    // A phone on its side: the text gets what the bars can spare, and with the keyboard up all but one row of keys.
    val window = LocalWindowInfo.current.containerDpSize
    val low = window.height < 480.dp && window.width > window.height
    val imeInsets = WindowInsets.ime
    val imeTargetInsets = WindowInsets.imeAnimationTarget
    val systemBarsInsets = WindowInsets.systemBars
    val gestureInsets = WindowInsets.mandatorySystemGestures
    HideStatusBar(low)
    val ground = terminalGround(schemeId)
    val openPanel = { panel: SidePanel -> if (!panelDocks) putKeyboardAway(); onOpenPanel(panel) }
    Scaffold(
        contentWindowInsets = systemBarsInsets,
        containerColor = ground,
        topBar = {
            Box(
                Modifier.layout { measurable, constraints ->
                    val show = !low || showTerminalTopBar(
                        low = true,
                        imeBottom = imeInsets.getBottom(this),
                        imeTargetBottom = imeTargetInsets.getBottom(this),
                        barHeightPx = MokeDimens.terminalTopBarHeight.roundToPx(),
                    )
                    if (!show) {
                        layout(0, systemBarsInsets.getTop(this)) {}
                    } else {
                        val placeable = measurable.measure(constraints)
                        layout(placeable.width, placeable.height) { placeable.placeRelative(0, 0) }
                    }
                },
            ) {
                TerminalTopBar(
                    sessionKey = ts.id,
                    controller = controller,
                    canSendPaste = alive && !connectFailed && !dialogOpen && !showComposer && !searchOpen &&
                        controller.view === view && view.currentSession === ts.session,
                    title = title,
                    protocol = ts.protocol,
                    isTelnet = ts.host.isTelnet,
                    alive = alive,
                    fontSizeSp = fontSizeSp,
                    extraKeysVisible = extraKeysVisible,
                    forwardCount = forwardEntries.size,
                    ground = ground,
                    panes = panes,
                    panelOpen = panelOpen,
                    onSwitch = onSwitchSession?.let { switch -> { putKeyboardAway(); switch() } },
                    othersWant = othersWant,
                    onOpenPanel = openPanel,
                    onOpenRemote = onOpenRemote.takeIf { withTmux && alive && dataReady && !ts.host.isTelnet },
                    onPaste = { expectedUpload, token ->
                        if (alive && !connectFailed && !nonSelectionInputBlocked &&
                            controller.view === view && view.currentSession === ts.session
                        ) {
                            boundSelectionOwner = null
                            dropCard()
                            if (view.isSelectingText) view.dismissTextSelectionMode()
                            selectingText = view.isSelectingText
                            ts.attachmentInputTracker.setBlocked(false)
                            controller.pasteFromMenu(ts.session, expectedUpload, token)
                        }
                    },
                    onUpload = if (ts.keepAliveEligible) ({ putKeyboardAway(); showAttachmentSources = true }) else null,
                    onOpenSearch = {
                        keysOpen = false
                        showComposer = false
                        dropCard()
                        searchOpen = true
                        searchFocusToken++
                    },
                    onFontSize = onFontSize,
                    onInput = { view.mokeCancelScroll(); showInputDialog = true },
                    onToggleExtraKeys = onToggleExtraKeys,
                    onSetTitle = { showTitleDialog = true },
                    // 离开终端页前先收起软键盘（否则返回列表页键盘残留）。
                    onClose = { requestClose() },
                    onBack = { keyboard?.hide(); onBack() },
                )
            }
        },
    ) { padding ->
        val horizontalCutout = WindowInsets.displayCutout.only(WindowInsetsSides.Horizontal)
        TerminalContentLayout(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .consumeWindowInsets(padding)
                .imePadding(),
            minimumTerminalHeight = { view.getHeightForTerminalRows(4) },
            onBudget = { inputBudget = it },
        ) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(Color(schemeBgColor(schemeId))),
            ) {
                val attachment by ts.attachments.collectAsState()
                val hasAttachment = attachment != null
                LaunchedEffect(hasAttachment) {
                    if (!hasAttachment) attachmentHeightPx = 0
                }
                val entityAnchorsTop = entityMenu?.let { menu ->
                    // An engine-held selection is placed by the record of the frame last drawn.
                    heldPlacement?.takeIf { it.selection === menu.selection }?.anchorsTop ?: false
                }
                val attachmentIsAtTop = attachment?.let { status ->
                    attachmentAtTop(
                        status = status,
                        bottomOccupied = keysOpen,
                        topRow = topRow,
                        cursorAtBottom = view.mEmulator?.let { it.cursorRow == it.rows - 1 } == true,
                        entityAnchorsTop = entityAnchorsTop,
                    )
                } == true
                TerminalViewport(
                    modifier = Modifier
                        .fillMaxSize()
                        .windowInsetsPadding(horizontalCutout)
                        .padding(horizontal = if (panes) 12.dp else 4.dp)
                        .onSizeChanged { viewportHeightPx = it.height },
                    hasAttachment = hasAttachment,
                    terminal = {
                        val hasFooter = extraKeysVisible || showComposer
                        Box(Modifier.fillMaxSize().clipToBounds()) {
                            TerminalCanvas(
                                view = view,
                                controller = controller,
                                modifier = Modifier
                                    .fillMaxSize()
                                    .layout { measurable, constraints ->
                                        val w = constraints.maxWidth
                                        val visH = constraints.maxHeight
                                        val extra = closingImeExtraHeightPx(
                                            visibleHeight = visH,
                                            navBottom = systemBarsInsets.getBottom(this),
                                            imeBottom = imeInsets.getBottom(this),
                                            imeTargetBottom = imeTargetInsets.getBottom(this),
                                            gestureBottom = gestureInsets.getBottom(this),
                                            keyMarginPx = 5.dp.roundToPx(),
                                            hasFooter = hasFooter,
                                        )
                                        view.setMokeVisibleHeightPx(if (extra > 0) visH else 0)
                                        val placeable = measurable.measure(Constraints.fixed(w, visH + extra))
                                        layout(w, visH) { placeable.placeRelative(0, 0) }
                                    },
                            )
                        }
                        // 缩放提示浮层：字号 + 百分比，非默认给「恢复默认」。
                        if (!searchOpen && !hasAttachment) {
                            zoomHintSp?.let { sp ->
                                ZoomHint(
                                    sp = sp,
                                    onResetDefault = { onFontSize(TerminalController.DEFAULT_FONT_SIZE_SP) },
                                    modifier = Modifier.align(Alignment.TopCenter).padding(top = 10.dp),
                                )
                            }
                        }
                        val hints = !searchOpen && !hasAttachment && zoomHintSp == null && entityMenu == null
                        val health = if (hints && alive && ts.usesMosh) {
                            androidx.compose.runtime.key(ts.transport) {
                                ts.transport.moshHealth.collectAsState().value
                            }
                        } else null
                        TerminalHints(
                            health = health,
                            swipe = if (hints && !keysOpen && !showComposer) swipeMode else ScrollMode.SMART,
                            jump = topRow < 0 && !keysOpen && !showComposer && entityMenu == null,
                            onJump = { controller.scrollToBottom() },
                            onAutomatic = {
                                swipeMode = ScrollMode.SMART
                                view.setMokeScrollMode(ScrollMode.SMART.ordinal)
                            },
                        )
                        AlertOffer(
                            ts,
                            // The lower half stays in sight: that is where a program asks.
                            clear = hints && viewportHeightPx >= with(LocalDensity.current) { 240.sp.toPx() },
                            onAlerts = onAlerts,
                            modifier = Modifier.align(Alignment.TopCenter).padding(horizontal = 12.dp, vertical = 8.dp),
                        )
                    },
                    search = {
                        if (searchOpen) {
                            FloatingCard(
                                Modifier.align(Alignment.TopCenter)
                                    .padding(horizontal = 12.dp, vertical = 8.dp)
                                    .onSizeChanged { searchBarHeightPx = it.height },
                            ) {
                                FindBar(
                                    query = searchQuery,
                                    hint = stringResource(R.string.terminal_search_hint),
                                    onQuery = { searchQuery = it },
                                    onClose = ::closeSearch,
                                    found = Found(searchCurrent, searchTotal, onPrev = { view.findMokeSearchPrev() }, onNext = { view.findMokeSearchNext() }),
                                    focus = searchFocusToken,
                                    onFocus = { if (requestKeyboard()) keyboard?.show() },
                                )
                            }
                        }
                    },
                    attachment = {
                        val status = attachment
                        if (status != null) {
                            AttachmentOverlay(
                                ts, attachmentUploads, status,
                                canInsert = alive && dataReady && !connectFailed,
                                focused = windowFocused,
                                modifier = Modifier.align(if (attachmentIsAtTop) Alignment.TopCenter else Alignment.BottomCenter)
                                    .padding(horizontal = 12.dp, vertical = 8.dp)
                                    .onSizeChanged { attachmentHeightPx = it.height },
                            )
                        }
                    },
                    entity = {
                        // 单击或长按命中链接/路径后的操作卡：画在面板与附件层之上，且与附件浮层优先对侧停靠。
                        entityMenu?.let { menu ->
                            val link = menu.selection
                            val session = menu.session
                            val hit = session.hit
                            val anchorTop = entityAnchorsTop ?: true
                            val stackedTopObstacle = searchOpen || (anchorTop && hasAttachment && attachmentIsAtTop)
                            val topClearanceDp = with(LocalDensity.current) {
                                val searchDp = if (searchOpen) {
                                    if (searchBarHeightPx > 0) searchBarHeightPx.toDp() else 58.dp
                                } else 0.dp
                                val attachDp = if (anchorTop && hasAttachment && attachmentIsAtTop) {
                                    (if (attachmentHeightPx > 0) attachmentHeightPx.toDp() else 52.dp) + 8.dp
                                } else 0.dp
                                entityMenuSearchClearance(
                                    searchOpen = stackedTopObstacle,
                                    searchBarHeight = searchDp + attachDp,
                                    viewportHeight = if (viewportHeightPx > 0) viewportHeightPx.toDp() else 0.dp,
                                )
                            }
                            val bottomClearanceDp = with(LocalDensity.current) {
                                if (!anchorTop && hasAttachment && !attachmentIsAtTop) {
                                    val attachDp = if (attachmentHeightPx > 0) attachmentHeightPx.toDp() else 52.dp
                                    entityMenuSearchClearance(
                                        searchOpen = true,
                                        searchBarHeight = attachDp,
                                        viewportHeight = if (viewportHeightPx > 0) viewportHeightPx.toDp() else 0.dp,
                                    )
                                } else 12.dp
                            }
                            fun close() {
                                if (entityMenu !== menu) return
                                boundSelectionOwner = null
                                dropCard()
                                if (menu.bound && view.isSelectingText) view.dismissTextSelectionMode()
                            }
                            EntityActionMenu(
                                session = session,
                                alive = alive,
                                previewTarget = previewTarget,
                                onInteract = { entityMenuTouched = true },
                                canPreview = previewAvailable,
                                onAction = { action, choice ->
                                    if (entityMenu === menu) {
                                        // Read from the engine first; the card closes when that finishes.
                                        // Until a drawn frame carries this selection the buttons do nothing.
                                        controller.performContentAction(action, link, choice)
                                    }
                                },
                                onDismiss = ::close,
                                modifier = if (anchorTop) {
                                    Modifier.align(Alignment.TopCenter)
                                        .padding(start = 12.dp, end = 12.dp, top = topClearanceDp, bottom = 8.dp)
                                } else {
                                    Modifier.align(Alignment.BottomCenter)
                                        .padding(start = 12.dp, end = 12.dp, top = topClearanceDp, bottom = bottomClearanceDp)
                                },
                            )
                        }
                    },
                ) {
                    // 全键盘面板：**浮在终端上**而不是插进 Column——插进去会改变终端行数，
                    // 每次展开/收起都触发远端 SIGWINCH，全屏 TUI 会整屏重绘。
                    // 只对"整块从下方滑入/滑出"做动画：面板自身高度恒定，动画期间没有内容重排，
                    // 因此不会出现 rc.2 那种边框与内容各走各的。
                    KeyboardPanelOverlay(
                        visible = keysOpen && extraKeysVisible && !showComposer,
                        sections = panelKeys,
                        mods = mods,
                        keyHeight = extraKeyConfig.height,
                        onKey = { key -> mods = sendKey(ts.transport, controller, { mods }, key) },
                        onToggleMod = { kind -> mods = applyMod(controller, mods, kind, hold = false) },
                        onHoldMod = { kind -> mods = applyMod(controller, mods, kind, hold = true) },
                        onAction = { id ->
                            if (id == ACTION_COMPOSER) {
                                openComposer()
                            }
                        },
                        onDismiss = { keysOpen = false },
                        modifier = Modifier.align(Alignment.BottomCenter).outset(if (panes) 12.dp else 4.dp),
                    )
                }
            }

            if (endNotice != null) {
                val action = recovery?.takeIf { it.kind != RecoveryKind.RETRY }
                    ?: loginNetwork?.let { NetworkRecovery(RecoveryKind.LOGIN_NETWORK, it) }
                    ?: if (connectFailed) NetworkRecovery(RecoveryKind.EDIT_HOST) else null
                TerminalEndBar(
                    sessionKey = ts.id,
                    endNotice = endNotice,
                    ground = ground,
                    horizontalCutout = horizontalCutout,
                    connectFailed = connectFailed,
                    endedInBackground = endedInBackground,
                    endedByRestraint = endedByRestraint,
                    ignoringBatteryOptimizations = ignoringBatteryOptimizations,
                    hostEligibleForTmuxHint = hostEligibleForTmuxHint,
                    recoveryAction = action,
                    recoveryHostId = ts.host.id,
                    canCreateTmux = canCreateTmuxFromEndNotice(tmuxShown.value),
                    onClose = { requestClose() },
                    onEditHost = onEditHost,
                    onEditHostKeepingSession = onEditHostKeepingSession,
                    onOpenTmux = onOpenRemote,
                    onNewTmux = { showNewTmux = true },
                    onRecover = onRecover,
                    onAllowBackground = { BackgroundKeepalive.requestIgnoreBatteryOptimizations(context) },
                    onReconnect = onReconnect,
                )
            }

            // 底部：文本段展开时就地替换附加键行（同窗口，软键盘不收起再弹起）；否则显示附加键。
            when {
                showComposer -> TextBlockComposer(
                    ground = ground,
                    low = low,
                    onKeyboardRequest = requestKeyboard,
                    focus = composerFocus,
                    value = draft.text,
                    onValueChange = { text -> ts.draft.update { it.copy(text = text) } },
                    onDismiss = { closeComposer() },
                    onSend = { text, appendEnter ->
                        if (text.isNotEmpty() || appendEnter) view.mokePrepareForUserInput()
                        ts.draft.value = Draft()
                        // What was only filled in is most often followed by a key.
                        closeComposer(typing = !appendEnter)
                        ts.transport.submit(text, appendEnter) {
                            // By now another page may be showing the session, or none.
                            ts.draft.update { Draft(listOf(text, it.text).filter(String::isNotEmpty).joinToString("\n"), returned = true) }
                        }
                    },
                )
                extraKeysVisible -> ExtraKeys(
                    rows = extraKeyRows,
                    ground = ground,
                    low = low,
                    mods = mods,
                    panelOpen = keysOpen,
                    keyHeight = extraKeyConfig.height,
                    onKey = { key -> mods = sendKey(ts.transport, controller, { mods }, key) },
                    onToggleMod = { kind -> mods = applyMod(controller, mods, kind, hold = false) },
                    onHoldMod = { kind -> mods = applyMod(controller, mods, kind, hold = true) },
                    onAction = { id ->
                        when (id) {
                            ACTION_COMPOSER -> {
                                openComposer()
                            }
                            ACTION_PANEL -> keysOpen = !keysOpen
                        }
                    },
                )
            }
            // From the lowest part of the screen a swipe leads home, and the keys are swiped up too.
            if (extraKeysVisible || showComposer) {
                Spacer(
                    Modifier.layout { measurable, _ ->
                        val height = homeGestureSpacePx(
                            navBottom = systemBarsInsets.getBottom(this),
                            imeBottom = imeInsets.getBottom(this),
                            gestureBottom = gestureInsets.getBottom(this),
                            keyMarginPx = 5.dp.roundToPx(),
                        )
                        val placeable = measurable.measure(Constraints.fixed(0, height))
                        layout(placeable.width, placeable.height) { placeable.placeRelative(0, 0) }
                    },
                )
            }
        }
    }

    if (showTitleDialog) {
        val prefix by ts.customPrefix.collectAsState()
        val customTitle by ts.customTitle.collectAsState()
        val automaticPrefix by ts.automaticPrefix.collectAsState()
        val automaticTitle by ts.automaticTitle.collectAsState()
        SessionTitleDialog(
            initialPrefix = prefix.orEmpty(), initialTitle = customTitle.orEmpty(),
            automaticPrefix = automaticPrefix, automaticTitle = automaticTitle,
            onConfirm = { newPrefix, newTitle ->
                ts.setTitleOverrides(newPrefix, newTitle)
                showTitleDialog = false
            },
            onDismiss = { showTitleDialog = false },
        )
    }

    if (showInputDialog) {
        TerminalInputDialog(
            keyboardMode = keyboardMode,
            swipeMode = swipeMode,
            isTelnet = ts.host.isTelnet,
            telnetCharset = telnetCharset,
            telnetBackspace = telnetBackspace,
            onKeyboard = { showInputDialog = false; controller.showKeyboard() },
            onKeyboardMode = onKeyboardMode,
            onSwipeMode = { swipeMode = it; view.setMokeScrollMode(it.ordinal) },
            onTelnetCharset = ts::setTelnetCharset,
            onTelnetBackspace = ts::setTelnetBackspace,
            onDismiss = { showInputDialog = false },
        )
    }

    closeTarget?.let { target ->
        WithTmuxState(ts) { tmuxState ->
            SessionCloseDialog(
                target = target,
                state = sessionClosePresentationState(tmuxState, target, observeCurrent),
                onDisconnect = { closeTarget = null; onClose() },
                onEnd = onEndTmux,
                onDismiss = { closeTarget = null },
                onRefresh = onTmuxRefresh,
            )
        }
    }
    if (showNewTmux) {
        WithTmuxState(ts) { tmuxState ->
            TmuxNameDialog(
                initial = "",
                state = tmuxState,
                onDismiss = { showNewTmux = false },
                onSubmit = onTmuxNew,
                onSuccess = { showNewTmux = false },
                fromEndNotice = true,
            )
        }
    }
}

@OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
@Composable
internal fun TerminalEndBar(
    sessionKey: Any,
    endNotice: TerminalEndNotice,
    ground: Color,
    horizontalCutout: WindowInsets,
    connectFailed: Boolean,
    endedInBackground: Boolean,
    endedByRestraint: Boolean,
    ignoringBatteryOptimizations: Boolean,
    hostEligibleForTmuxHint: Boolean,
    recoveryAction: NetworkRecovery?,
    recoveryHostId: String,
    canCreateTmux: Boolean,
    onClose: () -> Unit,
    onEditHost: () -> Unit,
    onEditHostKeepingSession: () -> Unit,
    onOpenTmux: () -> Unit,
    onNewTmux: () -> Unit,
    onRecover: (NetworkRecovery) -> Unit,
    onAllowBackground: () -> Unit,
    onReconnect: () -> Unit,
) {
    val restraintEligible = endedByRestraint && !ignoringBatteryOptimizations && canReconnectFromNotice(endNotice)
    val restraintShowing = if (restraintEligible) rememberOneTimeShowing(RestraintSlot, sessionKey) else null
    val tmuxHintEligible = shouldOfferTmuxHint(endNotice, endedInBackground, hostEligibleForTmuxHint)
    val tmuxHintShowing = if (tmuxHintEligible) rememberOneTimeShowing(TmuxHintSlot, sessionKey) else null
    val showTmuxHint = tmuxHintShowing?.held == true
    val hasNote = restraintShowing?.held == true || showTmuxHint
    Surface(Modifier.fillMaxWidth(), color = ground, contentColor = MaterialTheme.colorScheme.onSurface) { Column {
        HorizontalDivider()
        CenteredItem(
            maxWidth = MokeDimens.terminalControlsMaxWidth,
            modifier = Modifier.windowInsetsPadding(horizontalCutout),
        ) {
            EndBarLayout(
                hasNote = hasNote,
                modifier = Modifier.fillMaxWidth().padding(start = 14.dp, end = 8.dp, top = 4.dp, bottom = 4.dp),
                text = {
                    Text(
                        stringResource(when (endNotice) {
                            TerminalEndNotice.REMOTE_ENDED -> R.string.tmux_remote_ended
                            TerminalEndNotice.TARGET_CHANGED -> R.string.tmux_target_changed
                            TerminalEndNotice.LEFT_TMUX -> R.string.tmux_left
                            TerminalEndNotice.CONNECTION_FAILED -> R.string.session_connect_failed
                            TerminalEndNotice.DISCONNECTED -> R.string.session_disconnected
                            TerminalEndNotice.CONNECTION_ENDED -> R.string.session_ended
                        }),
                        style = MaterialTheme.typography.bodyLarge,
                        fontWeight = FontWeight.Medium,
                    )
                    restraintShowing?.let { OneTimeNoteText(R.string.session_restrained, it) }
                    tmuxHintShowing?.let { OneTimeNoteText(R.string.session_tmux_hint, it) }
                },
                actions = {
                    TextButton(onClick = onClose) { Text(stringResource(R.string.action_close)) }
                    if (endNotice == TerminalEndNotice.TARGET_CHANGED) {
                        TextButton(onClick = onEditHost) { Text(stringResource(R.string.action_edit_host)) }
                        MokeButton(onClick = onOpenTmux) { Text(stringResource(R.string.tmux_select_session)) }
                    } else if (endNotice == TerminalEndNotice.REMOTE_ENDED) {
                        MokeButton(onClick = onNewTmux, enabled = canCreateTmux) {
                            Text(stringResource(R.string.tmux_new))
                        }
                    } else if (canReconnectFromNotice(endNotice)) {
                        // Unknown connection loss is reconnectable, but is not proof of recovered work.
                        if (connectFailed && recoveryAction != null && recoveryAction.kind != RecoveryKind.RETRY) {
                            TextButton(onClick = { onRecover(recoveryAction) }) { Text(stringResource(recoveryActionLabel(recoveryAction, recoveryHostId))) }
                        } else {
                            if (endedInBackground && !ignoringBatteryOptimizations) {
                                TextButton(onClick = onAllowBackground) {
                                    Text(stringResource(R.string.action_allow_background))
                                }
                            }
                            if (showTmuxHint) {
                                TextButton(onClick = onEditHostKeepingSession) {
                                    Text(stringResource(R.string.action_edit_host))
                                }
                            }
                        }
                        MokeButton(onClick = onReconnect) { Text(stringResource(R.string.reconnect)) }
                    }
                },
            )
        }
    } }
}

@OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
@Composable
private fun EndBarLayout(
    hasNote: Boolean,
    modifier: Modifier = Modifier,
    text: @Composable () -> Unit,
    actions: @Composable () -> Unit,
) {
    Layout(
        modifier = modifier,
        content = {
            Column(Modifier.padding(vertical = 6.dp)) { text() }
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(4.dp, Alignment.End),
                itemVerticalAlignment = Alignment.CenterVertically,
            ) { actions() }
        },
    ) { measurables, constraints ->
        val maxWidth = constraints.maxWidth
        val gap = 4.dp.roundToPx()
        val minTextWidth = (if (hasNote) 200.dp else 120.dp).roundToPx()
        val textMeasurable = measurables[0]
        val actionsMeasurable = measurables[1]
        val actionsSingleLineWidth = actionsMeasurable.maxIntrinsicWidth(Constraints.Infinity)
        val actionsBudget = (maxWidth - gap - minTextWidth).coerceAtLeast(0)
        if (actionsSingleLineWidth <= actionsBudget) {
            val actionsPlaceable = actionsMeasurable.measure(Constraints(maxWidth = actionsBudget))
            val textWidth = (maxWidth - gap - actionsPlaceable.width).coerceAtLeast(0)
            val textPlaceable = textMeasurable.measure(Constraints(minWidth = textWidth, maxWidth = textWidth))
            val height = maxOf(textPlaceable.height, actionsPlaceable.height)
            layout(maxWidth, height) {
                textPlaceable.placeRelative(0, (height - textPlaceable.height) / 2)
                actionsPlaceable.placeRelative(maxWidth - actionsPlaceable.width, (height - actionsPlaceable.height) / 2)
            }
        } else {
            val textPlaceable = textMeasurable.measure(Constraints(minWidth = maxWidth, maxWidth = maxWidth))
            val actionsPlaceable = actionsMeasurable.measure(Constraints(minWidth = maxWidth, maxWidth = maxWidth))
            val height = textPlaceable.height + actionsPlaceable.height
            layout(maxWidth, height) {
                textPlaceable.placeRelative(0, 0)
                actionsPlaceable.placeRelative(0, textPlaceable.height)
            }
        }
    }
}

/** 每次读取都会变的完整状态，只让 [content] 跟着重组。 */
@Composable
private fun WithTmuxState(ts: TermSession, content: @Composable (com.briqt.moke.terminal.TmuxUiState) -> Unit) {
    val state by ts.tmuxState.collectAsState()
    content(state)
}

/** As wide as if what it is in had not kept [by] free at both sides. */
private fun Modifier.outset(by: Dp) = layout { measurable, constraints ->
    val more = by.roundToPx() * 2
    val placed = measurable.measure(constraints.copy(minWidth = constraints.minWidth + more, maxWidth = constraints.maxWidth + more))
    layout(placed.width - more, placed.height) { placed.placeRelative(-more / 2, 0) }
}

/**
 * 全键盘面板的进出场：整块从下方滑入/滑出。面板自身高度恒定，动画期间没有内容重排，
 * 不会出现边框与内容各走各的。
 *
 * 单独拆一个 composable 而不是就地写 `AnimatedVisibility`：终端页外层是 Column、内层是 Box，
 * `ColumnScope.AnimatedVisibility` 这个重载会被优先选中，而 DslMarker 又不允许隐式用外层
 * 的 ColumnScope——在这里没有作用域接收者，直接落到顶层重载。
 */
@Composable
private fun KeyboardPanelOverlay(
    visible: Boolean,
    sections: List<KeySection>,
    mods: Modifiers,
    keyHeight: ExtraKeyHeight,
    onKey: (KeyId) -> Unit,
    onToggleMod: (ModKind) -> Unit,
    onHoldMod: (ModKind) -> Unit,
    onAction: (String) -> Unit = {},
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
) {
    AnimatedVisibility(
        visible = visible,
        enter = slideInVertically(animationSpec = tween(160)) { it } + fadeIn(tween(120)),
        exit = slideOutVertically(animationSpec = tween(140)) { it } + fadeOut(tween(100)),
        // It comes out from under the row of keys, and is not to be seen between them.
        modifier = modifier.clipToBounds(),
    ) {
        KeyboardPanel(
            sections = sections,
            mods = mods,
            keyHeight = keyHeight,
            onKey = onKey,
            onToggleMod = onToggleMod,
            onHoldMod = onHoldMod,
            onAction = onAction,
            onDismiss = onDismiss,
        )
    }
}

/**
 * 按当前修饰把一个附加键编码后写入会话，并消费一次性修饰（锁定态保留）。
 * 引擎就绪后由内核按当前终端模式编码。
 * [mods] 在组合文字发出后才读：点亮修饰后打的字会用掉一次性 Ctrl/Alt，这个键就不再带它；Shift 只归附加键，仍留给这个键。
 */
internal fun sendKey(terminal: KernelTerminal, controller: TerminalController, mods: () -> Modifiers, key: KeyId): Modifiers {
    val shift = mods().shift
    controller.submitComposition()
    val input = ExtraInput(key, mods().copy(shift = shift))
    controller.view?.mokePrepareForUserInput()
    terminal.send(input.input())
    // 附加键消费掉一次性修饰后必须同步 controller，否则输入法打的下一个字母会被重复加上 Ctrl。
    return input.consumed().also { syncMods(controller, it) }
}

/**
 * 点一下切换一次性/关，按住锁定。并把 Ctrl/Alt 同步给 controller（输入法打字那条路要用）。
 * 点亮 Ctrl/Alt 前先发出组合文字，修饰只作用于之后打的字；已有修饰亮着时，组合中的字归它，不在这里发出。
 */
internal fun applyMod(
    controller: TerminalController,
    mods: Modifiers,
    kind: ModKind,
    hold: Boolean,
): Modifiers {
    if (kind != ModKind.Shift && !mods.ctrlOn && !mods.altOn) controller.submitComposition()
    return (if (hold) mods.hold(kind) else mods.tap(kind)).also { syncMods(controller, it) }
}

/**
 * 把修饰状态下发给 [TerminalController]（TerminalView 在处理输入法/硬件按键时读它）。
 * Shift 不下发：那条路只影响硬件键盘按 kcm 取字，软键盘的大小写归输入法自己管，
 * moke 的 Shift 只作用于附加键与宏（Shift+Tab、Shift+方向）。
 */
private fun syncMods(controller: TerminalController, mods: Modifiers) {
    controller.ctrlActive = mods.ctrlOn
    controller.altActive = mods.altOn
    controller.ctrlLocked = mods.ctrl == ModState.Locked
    controller.altLocked = mods.alt == ModState.Locked
}

/** 配色方案 id → 终端底色（ARGB int）。方案里存的是 #rrggbb 字符串，解析失败兜底纯黑。 */
/** What surrounds the terminal is one with it, as long as its own text can be read there. */
@Composable
private fun terminalGround(schemeId: String): Color {
    val ground = Color(schemeBgColor(schemeId))
    return if (contrast(MaterialTheme.colorScheme.onSurfaceVariant, ground) >= 4.5f) ground else MaterialTheme.colorScheme.surface
}

internal fun contrast(a: Color, b: Color): Float {
    val (low, high) = listOf(a.luminance(), b.luminance()).sorted()
    return (high + 0.05f) / (low + 0.05f)
}

@Composable
private fun HideStatusBar(hide: Boolean) {
    val view = LocalView.current
    if (hide) DisposableEffect(view) {
        val window = generateSequence(view.context) { (it as? android.content.ContextWrapper)?.baseContext }
            .filterIsInstance<android.app.Activity>().firstOrNull()?.window
        val bars = window?.let { androidx.core.view.WindowInsetsControllerCompat(it, view) }
        bars?.systemBarsBehavior = androidx.core.view.WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        bars?.hide(androidx.core.view.WindowInsetsCompat.Type.statusBars())
        onDispose { bars?.show(androidx.core.view.WindowInsetsCompat.Type.statusBars()) }
    }
}

private fun schemeBgColor(schemeId: String): Int =
    runCatching { android.graphics.Color.parseColor(TerminalThemes.byId(schemeId).bg) }
        .getOrDefault(android.graphics.Color.BLACK)

/** 字间距倍数（1.0=正常）→ Android Paint 的 letterSpacing（em）。±0.1 倍 ≈ ±0.05em，微调而不过火。 */
fun letterSpacingEm(mul: Float): Float = (mul - 1f) * 0.5f

/** 字号显示：整数省略小数（11），半档保留一位（11.5）。 */
fun fmtFontSize(sp: Float): String =
    if (sp % 1f == 0f) sp.toInt().toString() else String.format("%.1f", sp)

/**
 * 终端单行顶栏：返回 · 会话名 · 协议 · 延迟/状态 · ⋮。
 * 高度仍是图标热区（49dp）加状态栏，不再为第二行身份信息加高。延迟仅 SSH 实时探测。
 */
@Composable
private fun TerminalTopBar(
    sessionKey: Any,
    controller: TerminalController,
    canSendPaste: Boolean,
    title: String,
    protocol: String,
    isTelnet: Boolean,
    alive: Boolean,
    fontSizeSp: Float,
    extraKeysVisible: Boolean,
    forwardCount: Int,
    ground: Color,
    panes: Boolean,
    panelOpen: Boolean,
    onSwitch: (() -> Unit)?,
    othersWant: Boolean,
    onOpenPanel: (SidePanel) -> Unit,
    onOpenRemote: (() -> Unit)?,
    onPaste: (Boolean, TerminalController.PasteConsentToken?) -> Unit,
    onOpenSearch: () -> Unit,
    onUpload: (() -> Unit)?,
    onFontSize: (Float) -> Unit,
    onInput: () -> Unit,
    onToggleExtraKeys: () -> Unit,
    onSetTitle: () -> Unit,
    onClose: () -> Unit,
    onBack: () -> Unit,
) {
    val menu: @Composable () -> Unit = {
        // 会话工具 · 视图与输入 · 关闭连接（交互原则 P5）。
        TerminalTopBarOverflowMenu(
            sessionKey = sessionKey,
            controller = controller,
            canSendPaste = canSendPaste,
            isTelnet = isTelnet,
            fontSizeSp = fontSizeSp,
            extraKeysVisible = extraKeysVisible,
            onPaste = onPaste,
            onOpenSearch = onOpenSearch,
            onUpload = onUpload,
            onOpenForwards = { onOpenPanel(SidePanel.FORWARDS) },
            onOpenRemote = onOpenRemote,
            onSetTitle = onSetTitle,
            onFontSize = onFontSize,
            onInput = onInput,
            onToggleExtraKeys = onToggleExtraKeys,
            onClose = onClose,
        )
    }
    // Open, they are the tabs of the panel instead.
    val tools: @Composable () -> Unit = {
        // 端口转发在手机上只在有转发时出现（交互原则 P1），角标是转发条数。
        if (!panes && forwardCount > 0) BarTool(MokeIcons.SwapHoriz, stringResource(R.string.menu_port_forward), forwardCount) { onOpenPanel(SidePanel.FORWARDS) }
        BarTool(MokeIcons.FolderFill, stringResource(R.string.files_open)) { onOpenPanel(SidePanel.FILES) }
        if (panes) BarTool(MokeIcons.SwapHoriz, stringResource(R.string.menu_port_forward), forwardCount) { onOpenPanel(SidePanel.FORWARDS) }
    }
    Surface(color = ground, contentColor = MaterialTheme.colorScheme.onSurface) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .windowInsetsPadding(
                    WindowInsets.systemBars.union(WindowInsets.displayCutout)
                        .only(WindowInsetsSides.Horizontal + WindowInsetsSides.Top)
                )
                // 与其它页顶栏（TopAppBar expandedHeight）一致，避免详情页顶栏偏高。
                .height(MokeDimens.terminalTopBarHeight)
                .padding(start = 4.dp, end = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (!panes) IconButton(onClick = onBack) {
                Icon(MokeIcons.ArrowBack, contentDescription = stringResource(R.string.action_back))
            }
            Box(Modifier.weight(1f)) {
                val switchLabel = stringResource(R.string.session_switch)
                Row(
                    modifier = Modifier
                        .clip(MokeShapes.card)
                        .then(if (onSwitch != null) Modifier.clickable(onClickLabel = switchLabel, role = androidx.compose.ui.semantics.Role.Button, onClick = onSwitch) else Modifier)
                        .fillMaxHeight()
                        .padding(start = if (panes) 14.dp else 4.dp, end = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        title,
                        style = MaterialTheme.typography.titleSmall,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        // Most often it ends with the folder one is in.
                        overflow = TextOverflow.MiddleEllipsis,
                        modifier = Modifier.weight(1f, fill = false).semantics { heading() },
                    )
                    Box(Modifier.padding(start = 8.dp)) { ProtocolBadge(protocol) }
                    if (!alive) Text(
                        "· " + stringResource(R.string.offline),
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = FontWeight.Normal,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        modifier = Modifier.padding(start = 6.dp),
                    )
                    if (onSwitch != null) Box(Modifier.padding(start = 4.dp)) {
                        Icon(MokeIcons.KeyboardArrowDown, contentDescription = null, Modifier.size(18.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                        if (othersWant) AttentionMark(R.string.sessions_need_you, Modifier.align(Alignment.TopEnd).offset(x = 5.dp, y = (-2).dp), size = 6.dp)
                    }
                }
            }
            if (panes) {
                menu()
                if (!isTelnet && !panelOpen) {
                    Box(Modifier.padding(horizontal = 4.dp).size(1.dp, 20.dp).background(MaterialTheme.colorScheme.outlineVariant))
                    tools()
                }
            } else {
                if (!isTelnet) tools()
                menu()
            }
        }
    }
}

@Composable
private fun BarTool(icon: androidx.compose.ui.graphics.vector.ImageVector, label: String, count: Int = 0, onClick: () -> Unit) {
    Box(contentAlignment = Alignment.Center) {
        IconButton(onClick = onClick, modifier = Modifier.semantics { if (count > 0) stateDescription = count.toString() }) {
            Icon(icon, contentDescription = label, tint = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        // Outside of the button, which is round and would cut a corner off.
        if (count > 0) CountBadge(count.toString(), Modifier.offset(x = 4.dp, y = (-7).dp).clearAndSetSemantics {})
    }
}

@Composable
internal fun TerminalTopBarOverflowMenu(
    sessionKey: Any,
    controller: TerminalController,
    canSendPaste: Boolean,
    isTelnet: Boolean,
    fontSizeSp: Float,
    extraKeysVisible: Boolean,
    onPaste: (Boolean, TerminalController.PasteConsentToken?) -> Unit,
    onOpenSearch: () -> Unit = {},
    onUpload: (() -> Unit)? = null,
    onOpenForwards: () -> Unit = {},
    onOpenRemote: (() -> Unit)? = null,
    onSetTitle: () -> Unit = {},
    onFontSize: (Float) -> Unit = {},
    onInput: () -> Unit = {},
    onToggleExtraKeys: () -> Unit = {},
    onClose: () -> Unit = {},
) {
    val hostView = LocalView.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val clipVersion by controller.clipboardVersion.collectAsState()
    var menuOpen by remember(sessionKey, controller) { mutableStateOf(false) }
    var pasteSession by remember(sessionKey, controller) {
        mutableStateOf<TerminalController.BoundPasteSession?>(null)
    }
    fun openMenu() {
        pasteSession?.revoke()
        pasteSession = controller.createBoundPasteSession(
            bound = true,
            initiallyFocused = hostView.hasWindowFocus(),
            awaitPopupFocus = true,
        )
        menuOpen = true
    }
    fun closeMenu() {
        menuOpen = false
        pasteSession?.revoke()
        pasteSession = null
    }
    DisposableEffect(sessionKey, controller, lifecycleOwner, hostView) {
        val observer = androidx.lifecycle.LifecycleEventObserver { _, event ->
            if (event == androidx.lifecycle.Lifecycle.Event.ON_PAUSE ||
                event == androidx.lifecycle.Lifecycle.Event.ON_STOP
            ) {
                pasteSession?.revoke()
            }
        }
        val hostFocusListener = ViewTreeObserver.OnWindowFocusChangeListener { focused ->
            pasteSession?.onHostFocusChanged(focused)
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        if (hostView.viewTreeObserver.isAlive) {
            hostView.viewTreeObserver.addOnWindowFocusChangeListener(hostFocusListener)
        }
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            if (hostView.viewTreeObserver.isAlive) {
                hostView.viewTreeObserver.removeOnWindowFocusChangeListener(hostFocusListener)
            }
            pasteSession?.revoke()
        }
    }
    Box {
        IconButton(
            onClick = ::openMenu,
            modifier = Modifier.testTag("top_bar_overflow"),
        ) {
            Icon(
                MokeIcons.MoreVert,
                contentDescription = stringResource(R.string.action_more),
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        MokeDropdownMenu(
            expanded = menuOpen,
            onDismissRequest = ::closeMenu,
        ) {
            val activePasteSession = pasteSession
            val popupView = LocalView.current
            var popupWindowFocused by remember(activePasteSession, popupView) {
                mutableStateOf(popupView.hasWindowFocus())
            }
            DisposableEffect(activePasteSession, popupView, hostView) {
                if (popupView.hasWindowFocus()) {
                    popupWindowFocused = true
                    activePasteSession?.onPopupFocusChanged(true)
                }
                if (!hostView.hasWindowFocus()) {
                    activePasteSession?.onHostFocusChanged(false)
                }
                val popupFocusListener = ViewTreeObserver.OnWindowFocusChangeListener { focused ->
                    popupWindowFocused = focused
                    activePasteSession?.onPopupFocusChanged(focused)
                }
                popupView.viewTreeObserver.addOnWindowFocusChangeListener(popupFocusListener)
                onDispose {
                    if (popupView.viewTreeObserver.isAlive) {
                        popupView.viewTreeObserver.removeOnWindowFocusChangeListener(popupFocusListener)
                    }
                    activePasteSession?.revoke()
                }
            }
            val pasteState = remember(activePasteSession, popupWindowFocused, clipVersion) {
                activePasteSession?.currentState(
                    windowFocused = popupWindowFocused,
                    clipVersion = clipVersion,
                ) ?: controller.selectionPasteState(mintConsentToken = false)
            }
            MenuItem(
                text = { Text(stringResource(R.string.terminal_find)) },
                leadingIcon = { Icon(MokeIcons.Search, contentDescription = null, modifier = Modifier.size(20.dp)) },
                onClick = { closeMenu(); onOpenSearch() },
            )
            val itemAnnouncesUpload = pasteState.announcesUpload
            androidx.compose.runtime.key(itemAnnouncesUpload) {
                val pasteLabelRes = if (itemAnnouncesUpload) {
                    R.string.attach_paste_upload
                } else {
                    R.string.paste_text
                }
                MenuItem(
                    text = { Text(stringResource(pasteLabelRes)) },
                    leadingIcon = { Icon(MokeIcons.ContentPaste, contentDescription = null, modifier = Modifier.size(20.dp)) },
                    enabled = canSendPaste && pasteState.canPaste,
                    modifier = Modifier.testTag("menu_paste"),
                    onClick = {
                        val token = if (itemAnnouncesUpload) {
                            activePasteSession?.activeToken(popupFocused = popupView.hasWindowFocus())
                        } else {
                            null
                        }
                        closeMenu()
                        onPaste(itemAnnouncesUpload, token)
                    },
                )
            }
            if (!isTelnet) {
                if (onUpload != null) MenuItem(
                    text = { Text(stringResource(R.string.attach_menu)) },
                    leadingIcon = { Icon(MokeIcons.AttachFile, null, Modifier.size(20.dp)) },
                    onClick = { closeMenu(); onUpload() },
                )
                // 端口转发的主入口（交互原则 P2）；顶栏图标与 localhost 链接都只是它的快捷方式。
                MenuItem(
                    text = { Text(stringResource(R.string.menu_port_forward)) },
                    leadingIcon = { Icon(MokeIcons.SwapHoriz, contentDescription = null, modifier = Modifier.size(20.dp)) },
                    onClick = { closeMenu(); onOpenForwards() },
                )
            }
            // 会话标题：自定义标题（覆盖动态标题）。
            MenuItem(
                text = { Text(stringResource(R.string.session_set_title)) },
                leadingIcon = { Icon(MokeIcons.Edit, contentDescription = null, modifier = Modifier.size(20.dp)) },
                onClick = { closeMenu(); onSetTitle() },
            )
            if (onOpenRemote != null) MenuItem(
                text = { Text(stringResource(R.string.tmux_open)) },
                leadingIcon = { Icon(MokeIcons.Dashboard, contentDescription = null, modifier = Modifier.size(20.dp)) },
                onClick = { closeMenu(); onOpenRemote() },
            )
            MenuLine()
            // 字号步进（点 ± 不关闭菜单，便于连续调整；带 20dp 前置图标与下方菜单项像素级左对齐）。
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 48.dp)
                    .padding(start = 12.dp, end = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(
                    MokeIcons.FormatSize,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(20.dp),
                )
                Text(
                    stringResource(R.string.font_size),
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(start = 16.dp).weight(1f),
                )
                IconButton(onClick = { onFontSize(fontSizeSp - 0.5f) }, modifier = Modifier.size(36.dp)) {
                    Icon(MokeIcons.Remove, contentDescription = stringResource(R.string.action_of, stringResource(R.string.font_size), stringResource(R.string.decrease)), tint = MaterialTheme.colorScheme.onSurface, modifier = Modifier.size(18.dp))
                }
                Text(fmtFontSize(fontSizeSp), style = MaterialTheme.typography.bodyMedium, maxLines = 1, textAlign = androidx.compose.ui.text.style.TextAlign.Center, modifier = Modifier.widthIn(min = 44.dp))
                IconButton(onClick = { onFontSize(fontSizeSp + 0.5f) }, modifier = Modifier.size(36.dp)) {
                    Icon(MokeIcons.Add, contentDescription = stringResource(R.string.action_of, stringResource(R.string.font_size), stringResource(R.string.increase)), tint = MaterialTheme.colorScheme.onSurface, modifier = Modifier.size(18.dp))
                }
                IconButton(
                    onClick = { onFontSize(TerminalController.DEFAULT_FONT_SIZE_SP) },
                    enabled = fontSizeSp != TerminalController.DEFAULT_FONT_SIZE_SP,
                    modifier = Modifier.size(36.dp),
                ) {
                    Icon(MokeIcons.RestartAlt, contentDescription = stringResource(R.string.reset_font_size), modifier = Modifier.size(18.dp))
                }
            }
            MenuItem(
                text = { Text(stringResource(R.string.terminal_input)) },
                leadingIcon = { Icon(MokeIcons.KeyboardAlt, contentDescription = null, modifier = Modifier.size(20.dp)) },
                onClick = { closeMenu(); onInput() },
            )
            // 显示 / 隐藏底部快捷键条。
            MenuItem(
                text = { Text(if (extraKeysVisible) stringResource(R.string.hide_extra_keys) else stringResource(R.string.show_extra_keys)) },
                leadingIcon = {
                    Icon(
                        if (extraKeysVisible) MokeIcons.KeyboardHide else MokeIcons.Keyboard,
                        contentDescription = null,
                        modifier = Modifier.size(20.dp),
                    )
                },
                onClick = { closeMenu(); onToggleExtraKeys() },
            )
            MenuLine()
            // The shared close layer separates disconnecting from ending the verified remote session.
            MenuItem(
                text = { Text(stringResource(R.string.close_connection), color = MaterialTheme.colorScheme.error) },
                leadingIcon = { Icon(MokeIcons.Close, contentDescription = null, tint = MaterialTheme.colorScheme.error, modifier = Modifier.size(20.dp)) },
                onClick = { closeMenu(); onClose() },
            )
        }
    }
}

private val NO_FORWARDS = kotlinx.coroutines.flow.MutableStateFlow(emptyList<PortForwards.Entry>())

/** 交给系统默认浏览器打开链接；没有能处理的应用时给提示而不是崩溃。 */
private fun openUrl(context: Context, url: String) = openWebUrl(context, url)

/** 链接或路径菜单的状态；[bound] 为真时随长按选区存在，否则是单击弹出、会自动收起的。 */
private class EntityMenuState(
    val selection: ContentSelection,
    val bound: Boolean,
    val session: EntityMenuSession = EntityMenuSession(selection.hit),
)


/** 单击弹出的链接菜单从未被触碰时的自动收起时长。 */
private const val LINK_BAR_VISIBLE_MS = 8000L

/** 「跳到底部」浮动按钮：仅在滚屏离开底部时淡入。 */
@Composable
private fun JumpToBottomButton(visible: MutableTransitionState<Boolean>, onClick: () -> Unit, modifier: Modifier = Modifier) {
    AnimatedVisibility(visibleState = visible, enter = fadeIn(tween(120)), exit = fadeOut(tween(120)), modifier = modifier) {
        Surface(
            color = MaterialTheme.colorScheme.inverseSurface.copy(alpha = 0.92f),
            contentColor = MaterialTheme.colorScheme.inverseOnSurface,
            shape = MokeShapes.floating,
            onClick = onClick,
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
            ) {
                Icon(
                    MokeIcons.KeyboardDoubleArrowDown,
                    contentDescription = null,
                    modifier = Modifier.size(18.dp),
                )
                Text(
                    stringResource(R.string.scroll_jump_bottom),
                    style = MaterialTheme.typography.labelLarge,
                    modifier = Modifier.padding(start = 6.dp),
                )
            }
        }
    }
}

private enum class TerminalHint { Jump, Contact, Swipe }

@Composable
internal fun BoxScope.TerminalHints(
    health: MoshHealth?,
    swipe: ScrollMode,
    jump: Boolean,
    onJump: () -> Unit,
    onAutomatic: () -> Unit,
) {
    val waiting = when (health?.status) {
        MoshStatus.WAITING -> stringResource(R.string.mosh_waiting_first)
        MoshStatus.NO_CONTACT -> stringResource(R.string.mosh_waiting_server, health.ageSeconds.toLong())
        MoshStatus.NO_REPLY -> stringResource(R.string.mosh_waiting_ack, health.ageSeconds.toLong())
        MoshStatus.CONNECTING, MoshStatus.ONLINE, MoshStatus.CLOSING, null -> null
    }
    val failure = when (health?.sendFailure?.takeIf { health.status != MoshStatus.CLOSING }) {
        MoshSendFailure.NO_NETWORK -> stringResource(R.string.mosh_no_network)
        MoshSendFailure.HOST_UNREACHABLE -> stringResource(R.string.mosh_host_unreachable)
        null -> null
    }
    val message = when {
        failure == null -> waiting
        waiting == null -> stringResource(R.string.mosh_send_resumes, failure)
        else -> "$failure · $waiting"
    }
    // Reserve the corner until the jump button has finished fading out.
    val button = remember { MutableTransitionState(jump) }
    button.targetState = jump
    val bottomOccupied = jump || !button.isIdle
    val showSwipe = swipe != ScrollMode.SMART && (message == null || !bottomOccupied)
    Layout(
        modifier = Modifier.matchParentSize(),
        content = {
            JumpToBottomButton(
                visible = button,
                onClick = onJump,
                modifier = Modifier.layoutId(TerminalHint.Jump).padding(end = 12.dp, bottom = 12.dp),
            )
            if (message != null) {
                Text(
                    text = message,
                    color = MaterialTheme.colorScheme.inverseOnSurface,
                    style = MaterialTheme.typography.labelLarge,
                    modifier = Modifier
                        .layoutId(TerminalHint.Contact)
                        .padding(vertical = 10.dp)
                        .background(MaterialTheme.colorScheme.inverseSurface.copy(alpha = 0.92f), MokeShapes.floating)
                        .padding(horizontal = 14.dp, vertical = 8.dp),
                )
            }
            if (showSwipe) {
                TemporarySwipeHint(swipe, onAutomatic, Modifier.layoutId(TerminalHint.Swipe).padding(12.dp))
            }
        },
    ) { children, constraints ->
        val width = constraints.maxWidth
        val height = constraints.maxHeight
        // Measure complete hints, including their margins. Clipping the text
        // to the remaining height would make even a partial line look like a fit.
        fun child(id: TerminalHint) = children.firstOrNull { it.layoutId == id }
        val jumpButton = child(TerminalHint.Jump)?.measure(Constraints(maxWidth = width, maxHeight = height))
        val manual = child(TerminalHint.Swipe)?.measure(Constraints(maxWidth = width))?.takeIf { it.height <= height }
        val margin = 12.dp.roundToPx()
        val above = height - (jumpButton?.height ?: 0)
        val beside = width - (jumpButton?.width ?: 0)
        val contact = child(TerminalHint.Contact)?.let { hint ->
            val full = width - 2 * margin
            val narrow = width - 2 * 56.dp.roundToPx()
            val available = when {
                jumpButton != null && full > 0 && hint.minIntrinsicHeight(full) > above -> beside - 2 * margin
                manual != null && narrow > 0 && hint.minIntrinsicHeight(narrow) <= height - manual.height -> narrow
                else -> full
            }
            if (available > 0) hint.measure(Constraints(maxWidth = available)) else null
        }?.takeIf { it.height <= height }
        layout(width, height) {
            jumpButton?.placeRelative(width - jumpButton.width, height - jumpButton.height)
            if (contact != null) {
                val center = (width - contact.width) / 2
                when {
                    manual != null && contact.height + manual.height <= height -> {
                        manual.placeRelative(width - manual.width, 0)
                        contact.placeRelative(center, height - contact.height)
                    }
                    contact.height <= above -> contact.placeRelative(center, 0)
                    contact.width + 2 * margin <= beside ->
                        contact.placeRelative(minOf(center, beside - margin - contact.width), 0)
                }
            } else if (manual != null) {
                if (manual.height <= above) manual.placeRelative(width - manual.width, 0)
                else if (manual.width <= beside) manual.placeRelative(beside - manual.width, 0)
            }
        }
    }
}

/** 捏合缩放提示：字号 sp + 相对默认的百分比；非默认时提供「恢复默认」。 */
@Composable
private fun ZoomHint(sp: Float, onResetDefault: () -> Unit, modifier: Modifier = Modifier) {
    val pct = Math.round(sp * 100 / TerminalController.DEFAULT_FONT_SIZE_SP)
    Surface(
        color = MaterialTheme.colorScheme.inverseSurface.copy(alpha = 0.92f),
        contentColor = MaterialTheme.colorScheme.inverseOnSurface,
        shape = MokeShapes.floating,
        modifier = modifier,
    ) {
        Row(
            modifier = Modifier.padding(start = 14.dp, end = 6.dp, top = 4.dp, bottom = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Text(stringResource(R.string.zoom_hint, fmtFontSize(sp), pct), fontWeight = FontWeight.Medium)
            if (sp != TerminalController.DEFAULT_FONT_SIZE_SP) {
                TextButton(onClick = onResetDefault) {
                    Text(stringResource(R.string.reset_default), color = MaterialTheme.colorScheme.inverseOnSurface)
                }
            }
        }
    }
}
