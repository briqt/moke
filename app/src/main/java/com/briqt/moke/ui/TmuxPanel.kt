package com.briqt.moke.ui

import androidx.compose.material3.LocalContentColor
import com.briqt.moke.ui.theme.MokeShapes
import androidx.compose.ui.draw.clip
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.SheetValue
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.briqt.moke.R
import com.briqt.moke.terminal.TmuxPhase
import com.briqt.moke.terminal.TmuxPresence
import com.briqt.moke.terminal.TmuxSelection
import com.briqt.moke.terminal.TmuxSession
import com.briqt.moke.terminal.TmuxUiState
import com.briqt.moke.terminal.selectionFor
import kotlinx.coroutines.launch
import com.briqt.moke.ui.theme.MokeIcons

/** The sheet already displays the coordinator's message above the status row. */
@androidx.annotation.StringRes
internal fun tmuxPanelFallback(state: TmuxUiState): Int? = when {
    state.message != null -> null
    state.phase == TmuxPhase.NOT_INSTALLED -> R.string.tmux_not_installed
    state.phase == TmuxPhase.ERROR -> R.string.tmux_control_unavailable
    else -> null
}

internal data class TmuxManagement(
    val takeOver: suspend (TmuxSelection) -> Boolean,
    val rename: suspend (TmuxSelection, String) -> Boolean,
    val detach: suspend (TmuxSelection) -> Boolean,
    val kill: suspend (TmuxSelection) -> Boolean,
)

private enum class TmuxConfirmAction { TAKE_OVER, DETACH, END }
private data class TmuxConfirmation(val action: TmuxConfirmAction, val target: TmuxRowTarget)

/** The choice of a session in a sheet of its own. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun TmuxSessionSheet(
    state: TmuxUiState,
    targetLabel: String,
    defaultName: String,
    onDismiss: () -> Unit,
    onOpen: suspend (TmuxSelection) -> Boolean,
    onOpened: () -> Unit,
    onNew: suspend (String) -> Boolean,
    onRefresh: (() -> Unit)? = null,
    onReturnCurrent: (() -> Unit)? = null,
    onPlainShell: (() -> Unit)? = null,
    onPresented: (() -> Unit)? = null,
    place: (TmuxSession) -> RemotePlace = { RemotePlace() },
    lastOpened: LastOpenedRemote? = null,
) {
    // confirmValueChange 是面板状态的记忆键：lambda 只能读 State，不能捕获会变的普通值——
    // 否则一点行就换成新 lambda、新建一个隐藏态的面板状态，面板先缩下去再滑上来。
    val held = remember { mutableStateOf(false) }
    val sheetState = rememberModalBottomSheetState(
        skipPartiallyExpanded = true,
        confirmValueChange = { value -> value != SheetValue.Hidden || !held.value },
    )
    LaunchedEffect(sheetState, onPresented) {
        val report = onPresented ?: return@LaunchedEffect
        reportTmuxSheetPresented(snapshotFlow { sheetState.isVisible }, report)
    }
    MokeSheet(onDismissRequest = { if (!held.value) onDismiss() }, sheetState = sheetState) {
        TmuxSessionList(
            state, stringResource(R.string.tmux_select_session), targetLabel, defaultName, held,
            onOpen = onOpen, onOpened = onOpened, onNew = onNew, onRefresh = onRefresh,
            onReturnCurrent = onReturnCurrent, onPlainShell = onPlainShell, place = place,
            lastOpened = lastOpened,
        )
    }
}

/** The list in either sheet: rows, safety gates and the create-and-open editor are the same.
 * [state]'s refreshing flag is projected by the caller to this sheet's explicit request only.
 */
@Composable
internal fun TmuxSessionList(
    state: TmuxUiState,
    title: String,
    targetLabel: String,
    defaultName: String,
    /** Set while the sheet around it has to stay. */
    held: MutableState<Boolean>,
    onBack: (() -> Unit)? = null,
    onOpen: suspend (TmuxSelection) -> Boolean,
    onOpened: () -> Unit,
    onNew: suspend (String) -> Boolean,
    onRefresh: (() -> Unit)? = null,
    onReturnCurrent: (() -> Unit)? = null,
    onPlainShell: (() -> Unit)? = null,
    management: TmuxManagement? = null,
    place: (TmuxSession) -> RemotePlace = { RemotePlace() },
    lastOpened: LastOpenedRemote? = null,
) {
    var creating by remember { mutableStateOf(false) }
    var renameTarget by remember { mutableStateOf<TmuxRowTarget?>(null) }
    var confirmation by remember { mutableStateOf<TmuxConfirmation?>(null) }
    // 正在打开的那一行（key 同列表项）。进度只画在这一行末尾，不往列表里插「处理中」行——插行会让整个面板高度跳一下。
    var openingKey by remember { mutableStateOf<String?>(null) }
    val opening = openingKey != null
    var openFailed by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    SideEffect { held.value = opening || state.busy }
    DisposableEffect(held) { onDispose { held.value = false } }
    val refreshAction: @Composable () -> Unit = {
                // 不属于某一行的操作（新建、改名、结束等对话框之后的收尾）在标题栏右侧固定位置转圈，同样不改面板高度。
                val sheetBusy = state.busy && !opening
                val workingDescription = stringResource(R.string.action_working)
                if (onRefresh != null && canRefreshTmuxObservation(state)) {
                    val refreshDescription = stringResource(R.string.tmux_refresh)
                    val refreshStatus = if (state.refreshing) stringResource(R.string.tmux_checking)
                        else if (sheetBusy) workingDescription else ""
                    IconButton(
                        onClick = onRefresh,
                        enabled = !state.busy && !opening && !state.refreshing,
                        modifier = Modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp).semantics {
                            contentDescription = refreshDescription
                            stateDescription = refreshStatus
                        },
                    ) {
                        if (state.refreshing || sheetBusy) {
                            CircularProgressIndicator(modifier = Modifier.size(24.dp).clearAndSetSemantics {}, strokeWidth = 2.dp)
                        } else {
                            Icon(MokeIcons.Refresh, contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = LocalContentColor.current.alpha))
                        }
                    }
                } else if (sheetBusy) {
                    Box(Modifier.size(48.dp).semantics { contentDescription = workingDescription }, contentAlignment = Alignment.Center) {
                        CircularProgressIndicator(modifier = Modifier.size(24.dp).clearAndSetSemantics {}, strokeWidth = 2.dp)
                    }
                }
    }
    val list: @Composable ColumnScope.() -> Unit = {
            LazyColumn(
                modifier = Modifier.fillMaxWidth().weight(1f, fill = false),
                contentPadding = PaddingValues(bottom = 8.dp),
            ) {
                if (openFailed || state.message != null) {
                    item("message") {
                        InfoNote(state.message ?: stringResource(R.string.tmux_action_failed), error = true,
                            modifier = Modifier.padding(horizontal = NotePad, vertical = 8.dp))
                    }
                }
                when (state.phase) {
                    TmuxPhase.IDLE, TmuxPhase.CHECKING -> item("checking") {
                        TmuxStatusText(stringResource(R.string.tmux_checking), loading = true)
                    }
                    TmuxPhase.NOT_INSTALLED -> tmuxPanelFallback(state)?.let { label ->
                        item("not-installed") { TmuxStatusText(stringResource(label)) }
                    }
                    TmuxPhase.ERROR -> item("error") {
                        tmuxPanelFallback(state)?.let { TmuxStatusText(stringResource(it)) }
                        if (onRefresh != null && canRefreshTmuxObservation(state)) {
                            TextButton(onClick = onRefresh, enabled = !state.busy && !opening && !state.refreshing, modifier = Modifier.heightIn(min = 48.dp)) {
                                Text(stringResource(R.string.tmux_retry))
                            }
                        }
                    }
                    TmuxPhase.READY -> {
                        if (state.presence is TmuxPresence.Unknown && state.message == null) item("unknown") {
                            TmuxStatusText(stringResource(R.string.tmux_current_unknown))
                        }
                        if (state.sessions.isEmpty()) item("empty") {
                            TmuxStatusText(stringResource(R.string.tmux_empty))
                        }
                        val ordered = if (lastOpened != null) {
                            orderPickerRemoteSessions(
                                sessions = state.sessions,
                                savedName = lastOpened.sessionName,
                                savedTargetStamp = lastOpened.targetStamp,
                                currentTargetStamp = lastOpened.currentTargetStamp,
                                targetChanged = state.targetChanged,
                                place = place,
                            )
                        } else {
                            state.sessions.map { PickerRemoteRow(it, place(it), lastOpened = false) }
                        }
                        segments(ordered, key = { it.session.key }) { item ->
                            val row = item.session
                            val rowKey = row.key
                            val selected = state.selectionFor(row)
                            val attached = isCurrentTmuxRow(state, row)
                            val current = attached && onReturnCurrent != null
                            val canReturn = current && !state.busy && !opening
                            val enabled = !opening && state.canManage && selected != null
                            TmuxSessionRow(
                                session = row,
                                place = item.place,
                                lastOpened = item.lastOpened,
                                current = current,
                                attached = attached,
                                // For the moment that something is under way the rows look as they did.
                                enabled = enabled || canReturn || opening || state.busy,
                                loading = openingKey == rowKey,
                                showManagement = management != null,
                                managementEnabled = enabled,
                                onOpen = {
                                    if (canReturn) onReturnCurrent?.invoke()
                                    else if (enabled && selected != null) {
                                        openingKey = rowKey
                                        openFailed = false
                                        scope.launch {
                                            try {
                                                completeTmuxUiAction({ onOpen(selected) }, onOpened, { openFailed = true })
                                            } finally { openingKey = null }
                                        }
                                    }
                                },
                                // Freeze both the identity and the impact shown in each confirmation.
                                target = selected?.let { TmuxRowTarget(it, row.clients, targetLabel) },
                                onRename = { renameTarget = it },
                                onConfirm = { action, target -> confirmation = TmuxConfirmation(action, target) },
                            )
                        }
                    }
                }
            }
    }
    val foot: @Composable () -> Unit = {
        PanelAction(MokeIcons.Add, stringResource(R.string.tmux_new), enabled = canCreateTmuxFromEndNotice(state) && !opening) { creating = true }
        if (onPlainShell != null) TextButton(onClick = onPlainShell, enabled = !opening && !state.busy, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
            Text(stringResource(R.string.tmux_plain_shell))
        }
    }
    val targetDescription = stringResource(R.string.tmux_target, targetLabel)
    Column(Modifier.fillMaxWidth()) {
        SheetTitle(title, targetLabel, targetDescription, onBack?.let { back -> { if (!opening && !state.busy) back() } }) { refreshAction() }
        // The sheet supplies bounded window/IME constraints. Only the list takes remaining space;
        // it wraps short lists instead of reserving a fixed-height empty region.
        Column(Modifier.fillMaxWidth().weight(1f, fill = false).padding(horizontal = RowSide)) { list() }
        PanelFoot { foot() }
    }
    if (creating) {
        TmuxNameDialog(
            initial = defaultName,
            state = state,
            onDismiss = { creating = false },
            onSubmit = onNew,
            onSuccess = { creating = false; onOpened() },
        )
    }
    renameTarget?.let { target ->
        TmuxNameDialog(
            initial = target.selection.session.name,
            originalName = target.selection.session.name,
            state = state,
            onDismiss = { renameTarget = null },
            onSubmit = { management?.rename?.invoke(target.selection, it) == true },
            onSuccess = { renameTarget = null },
        )
    }
    confirmation?.let { pending ->
        val target = pending.target
        val name = target.selection.session.name
        val action = pending.action
        AsyncTmuxConfirmDialog(
            title = stringResource(when (action) {
                TmuxConfirmAction.TAKE_OVER -> R.string.tmux_take_over_confirm_title
                TmuxConfirmAction.DETACH -> R.string.tmux_detach_confirm_title
                TmuxConfirmAction.END -> R.string.tmux_kill_confirm_title
            }),
            message = stringResource(R.string.tmux_target, target.targetLabel) + "\n\n" + when (action) {
                TmuxConfirmAction.TAKE_OVER -> pluralStringResource(R.plurals.tmux_take_over_confirm_message, target.clients, target.clients, name)
                TmuxConfirmAction.DETACH -> pluralStringResource(R.plurals.tmux_detach_confirm_message, target.clients, target.clients, name)
                TmuxConfirmAction.END -> stringResource(R.string.tmux_kill_confirm_message, name) +
                    if (target.clients > 0) "\n" + pluralStringResource(R.plurals.tmux_end_clients, target.clients, target.clients) else ""
            },
            confirmLabel = stringResource(when (action) {
                TmuxConfirmAction.TAKE_OVER -> R.string.tmux_take_over
                TmuxConfirmAction.DETACH -> R.string.tmux_detach
                TmuxConfirmAction.END -> R.string.tmux_kill
            }),
            state = state,
            destructive = action == TmuxConfirmAction.END,
            onDismiss = { confirmation = null },
            onConfirm = {
                when (action) {
                    TmuxConfirmAction.TAKE_OVER -> management?.takeOver?.invoke(target.selection)
                    TmuxConfirmAction.DETACH -> management?.detach?.invoke(target.selection)
                    TmuxConfirmAction.END -> management?.kill?.invoke(target.selection)
                } == true
            },
            onSuccess = { confirmation = null; if (action == TmuxConfirmAction.TAKE_OVER) onOpened() },
        )
    }
}

@Composable
private fun TmuxStatusText(text: String, loading: Boolean = false) {
    Row(Modifier.fillMaxWidth().padding(horizontal = NotePad, vertical = 8.dp), horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
        if (loading) CircularProgressIndicator(modifier = Modifier.size(20.dp), strokeWidth = 2.dp)
        Text(text, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

/** How many windows it has and where else it is open, which goes without saying for one window that is nowhere else. */
@Composable
internal fun remoteDetail(session: TmuxSession, elsewhere: Int = 0): String? = listOfNotNull(
    if (session.windows > 1) pluralStringResource(R.plurals.tmux_windows, session.windows, session.windows) else null,
    if (elsewhere == 1) stringResource(R.string.tmux_elsewhere)
    else if (elsewhere > 1) pluralStringResource(R.plurals.tmux_clients, elsewhere, elsewhere) else null,
).takeIf { it.isNotEmpty() }?.joinToString(" · ")

@Composable
private fun TmuxSessionRow(
    session: TmuxSession,
    place: RemotePlace,
    lastOpened: Boolean = false,
    current: Boolean,
    /** The connection that the list comes from is in it, even if another session is in front. */
    attached: Boolean,
    enabled: Boolean,
    loading: Boolean,
    showManagement: Boolean,
    managementEnabled: Boolean,
    onOpen: () -> Unit,
    target: TmuxRowTarget?,
    onRename: (TmuxRowTarget) -> Unit,
    onConfirm: (TmuxConfirmAction, TmuxRowTarget) -> Unit,
) {
    var menuExpanded by remember { mutableStateOf(false) }
    var menuTarget by remember { mutableStateOf<TmuxRowTarget?>(null) }
    val workingDescription = stringResource(R.string.action_working)
    val here = current || place.here
    val trailingLabel = when {
        current -> R.string.tmux_current
        place.here -> R.string.tmux_opened
        lastOpened -> R.string.tmux_last_opened
        else -> null
    }
    ListRow(
        mark = { StateDot(here) },
        title = session.name,
        subtitle = session.doing,
        kept = remoteDetail(session, place.elsewhere),
        strong = true,
        current = current,
        enabled = enabled,
        cut = TextOverflow.MiddleEllipsis,
        onClickLabel = stringResource(if (current) R.string.tmux_return else R.string.tmux_attach),
        onClick = onOpen,
        modifier = Modifier.semantics { if (loading) stateDescription = workingDescription },
    ) {
        if (trailingLabel != null) Text(
            stringResource(trailingLabel),
            style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1,
            modifier = Modifier.padding(start = 6.dp, end = if (showManagement || loading) 12.dp else 22.dp),
        )
        // 打开中：在本行末尾转圈（占「更多」按钮的位置，行高不变）。
        if (loading) Box(Modifier.size(48.dp), contentAlignment = Alignment.Center) {
            CircularProgressIndicator(modifier = Modifier.size(20.dp).clearAndSetSemantics {}, strokeWidth = 2.dp)
        } else if (showManagement) Box {
            IconButton(onClick = {
                if (target != null) {
                    menuTarget = target
                    menuExpanded = true
                }
            }, enabled = managementEnabled,
                modifier = Modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp)) {
                Icon(MokeIcons.MoreVert, contentDescription = stringResource(R.string.tmux_more_for, session.name), tint = MaterialTheme.colorScheme.outline)
            }
            // Keep the captured content through the row menu's fade-only exit transition.
            TmuxRowDropdownMenu(expanded = menuExpanded, onDismissRequest = { menuExpanded = false }) {
                menuTarget?.let { frozen ->
                    val menu = tmuxRowMenuState(frozen, target, managementEnabled, attached)
                    fun choose(action: (TmuxRowTarget) -> Unit) {
                        menu.target?.let {
                            menuExpanded = false
                            action(it)
                        }
                    }
                    Text(frozen.selection.session.name, style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp))
                    MenuItem(
                        text = { Text(stringResource(R.string.tmux_rename)) },
                        leadingIcon = { Icon(MokeIcons.Edit, contentDescription = null) },
                        enabled = menu.canManage,
                        onClick = { choose(onRename) },
                    )
                    MenuItem(
                        text = { Text(stringResource(R.string.tmux_take_over)) },
                        leadingIcon = { Icon(MokeIcons.Login, contentDescription = null) },
                        enabled = menu.canTakeOver,
                        onClick = { choose { onConfirm(TmuxConfirmAction.TAKE_OVER, it) } },
                    )
                    MenuItem(
                        text = { Text(stringResource(R.string.tmux_detach)) },
                        leadingIcon = { Icon(MokeIcons.LinkOff, contentDescription = null) },
                        enabled = menu.canDetach,
                        onClick = { choose { onConfirm(TmuxConfirmAction.DETACH, it) } },
                    )
                    MenuLine()
                    MenuItem(
                        text = { Text(stringResource(R.string.tmux_kill), color = MaterialTheme.colorScheme.error) },
                        leadingIcon = { Icon(MokeIcons.Close, contentDescription = null, tint = MaterialTheme.colorScheme.error) },
                        enabled = menu.canManage,
                        onClick = { choose { onConfirm(TmuxConfirmAction.END, it) } },
                    )
                }
            }
        }
    }
}

/** A small, IME-resized editor; a failed request never discards the user's draft. */
@Composable
internal fun TmuxNameDialog(
    initial: String,
    state: TmuxUiState,
    onDismiss: () -> Unit,
    onSubmit: suspend (String) -> Boolean,
    onSuccess: () -> Unit,
    originalName: String? = null,
    fromEndNotice: Boolean = false,
) {
    val draft = remember { TmuxNameDraft(initial, selectAll = originalName == null) }
    var submitted by remember { mutableStateOf(false) }
    var submitting by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val target = remember { EditorTarget() }
    androidx.compose.runtime.LaunchedEffect(Unit) { target.reveal() }
    val validName = FormValidation.tmuxName(draft.value.text)
    val allowed = when {
        originalName != null -> state.canManage
        fromEndNotice -> canCreateTmuxFromEndNotice(state)
        else -> canCreateTmuxFromEndNotice(state)
    }
    fun submit() {
        if (submitting || !allowed) return
        submitted = true
        if (!validName) { scope.launch { target.reveal() }; return }
        submitting = true
        failed = false
        scope.launch {
            try {
                completeTmuxUiAction({ onSubmit(draft.value.text.trim()) }, onSuccess, { failed = true })
            } finally { submitting = false }
        }
    }
    MokeDialog(
        onDismissRequest = { if (!submitting) onDismiss() },
        title = { Text(stringResource(if (originalName == null) R.string.tmux_new else R.string.tmux_rename_title), style = MaterialTheme.typography.titleMedium) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (originalName != null) Text(originalName, style = MaterialTheme.typography.bodyMedium)
                FormTextField(
                    value = draft.value, onValueChange = draft::update, label = stringResource(R.string.tmux_name_hint),
                    error = if (!validName) stringResource(R.string.tmux_name_invalid) else null, submitted = submitted,
                    enabled = !submitting && !state.busy,
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                    keyboardActions = KeyboardActions(onDone = { submit() }), modifier = Modifier.editorTarget(target),
                )
                if (failed || state.message != null) InfoNote(state.message ?: stringResource(R.string.form_action_failed), error = true)
            }
        },
        confirmButton = {
            TextButton(enabled = !submitting && allowed, onClick = { submit() }, modifier = Modifier.heightIn(min = 48.dp)) {
                Text(stringResource(if (submitting) R.string.action_working else if (originalName == null) R.string.tmux_create_open else R.string.action_rename))
            }
        },
        dismissButton = {
            TextButton(enabled = !submitting, onClick = onDismiss, modifier = Modifier.heightIn(min = 48.dp)) { Text(stringResource(R.string.action_cancel)) }
        },
    )
}

@Composable
private fun AsyncTmuxConfirmDialog(
    title: String,
    message: String,
    confirmLabel: String,
    state: TmuxUiState,
    destructive: Boolean,
    onDismiss: () -> Unit,
    onConfirm: suspend () -> Boolean,
    onSuccess: () -> Unit,
) {
    var submitting by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    MokeDialog(
        onDismissRequest = { if (!submitting) onDismiss() },
        title = { Text(title, style = MaterialTheme.typography.titleMedium) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(message)
                if (failed || state.message != null) InfoNote(state.message ?: stringResource(R.string.tmux_action_failed), error = true)
            }
        },
        confirmButton = {
            TextButton(enabled = !submitting && state.canManage, modifier = Modifier.heightIn(min = 48.dp), onClick = {
                if (!submitting) {
                    submitting = true
                    failed = false
                    scope.launch {
                        try {
                            completeTmuxUiAction(onConfirm, onSuccess, { failed = true })
                        } finally { submitting = false }
                    }
                }
            }) {
                Text(if (submitting) stringResource(R.string.action_working) else confirmLabel,
                    color = if (destructive) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface)
            }
        },
        dismissButton = {
            TextButton(enabled = !submitting, onClick = onDismiss, modifier = Modifier.heightIn(min = 48.dp)) { Text(stringResource(R.string.action_cancel)) }
        },
    )
}
