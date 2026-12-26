package com.briqt.moke.ui

import android.content.Intent
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.core.net.toUri
import com.briqt.moke.R
import com.briqt.moke.net.NetworkRecovery
import com.briqt.moke.net.RecoveryKind
import com.briqt.moke.terminal.TermSession
import kotlinx.coroutines.launch

/** The files of a [place]: of a host, or of the session [ts] beside or in place of its terminal. */
@Composable
internal fun FilesPage(
    app: AppPages,
    place: FilesPlace,
    ts: TermSession?,
    form: FilesForm,
    onOpenDocument: (hostId: String) -> Unit,
    /** Sends what is given to the terminal and shows it, unless a draft is in the way. */
    onSentToTerminal: () -> Unit,
    onBack: () -> Unit,
    /** The document that is open beside them. */
    openPath: String? = null,
) {
    val vm = app.vm
    val nav = app.nav
    val files = vm.files(place)
    val context = LocalContext.current
    val state by files.state.collectAsState()
    val tasks by vm.transfers.tasks.collectAsState()
    val sort by vm.filesSort.collectAsState()
    val showHidden by vm.filesShowHidden.collectAsState()
    val treeUri by vm.downloadTreeUri.collectAsState()
    val uploadConflict by files.uploadConflict.collectAsState()
    val storage by vm.transfers.storage.collectAsState()
    val scope = rememberCoroutineScope()
    var recovering by remember(files) { mutableStateOf(false) }
    val page = nav.screen
    val recover: (NetworkRecovery) -> Unit = { recovery ->
        if (!recovering) app.change(context, recovery.kind) {
            recovering = true
            scope.launch {
                try {
                    // Release the old SFTP lease before login can start a replacement identity.
                    if (!files.pauseForRecovery(recovery.network?.id) || nav.screen !== page) return@launch
                    app.change(context, recovery.kind) { when (recovery.kind) {
                        RecoveryKind.LOGIN_NETWORK, RecoveryKind.VIEW_NETWORK, RecoveryKind.EDIT_NETWORK -> nav.ask { app.editNetwork(recovery) }
                        RecoveryKind.EDIT_HOST -> files.state.value.host?.let { nav.ask { app.editHost(app.recoveryHost(it, recovery)) } }
                        RecoveryKind.RETRY -> {
                            vm.refreshNetworkReads()
                            if (nav.screen === page) files.refresh()
                        }
                        RecoveryKind.USE_SSH -> Unit
                    } }
                } finally { recovering = false }
            }
        }
    }
    // 用户在文件页主动选的下载目录：持久化读写授权，之后静默落盘。
    val treePicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri != null) {
            runCatching {
                context.contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
            }
            vm.setDownloadTree(uri.toString())
        }
    }
    val canSend = ts != null && key(ts.id) {
        val alive by ts.alive.collectAsState()
        val dataReady by ts.dataReady.collectAsState()
        val tmuxState by ts.tmuxShown.collectAsState()
        alive && dataReady && !tmuxState.targetChanged
    }
    FilesScreen(
        state = state,
        tasks = tasks,
        sort = sort,
        showHidden = showHidden,
        form = if (form == FilesForm.PAGE && nav.room.panes) FilesForm.WIDE else form,
        openPath = openPath,
        listState = remember(state.host?.id, state.path) { LazyListState() },
        transferBarVisit = rememberTransferBarVisitState(state.host?.id, tasks),
        onNavigate = files::navigate,
        onRefresh = { files.refresh() },
        onGoto = files::goto,
        // The new file opens where another document may be.
        onBeforeNewFile = { then -> nav.ask(then = then) },
        onCreateFile = { name, origin ->
            val before = files.viewer.value.opened
            val created = files.createFile(name, origin)
            if (created && files.viewer.value.let { it.active && it.opened != before }) files.state.value.host?.let { onOpenDocument(it.id) }
            created
        },
        onMkdir = files::mkdir,
        onRename = { entry, newName -> files.rename(entry, newName) },
        onDelete = { entry -> files.delete(entry) },
        onOpenFile = { entry -> nav.ask { files.openDocument(entry); files.state.value.host?.let { onOpenDocument(it.id) } } },
        onOpenExternal = { entry -> files.downloadForExternalApp(entry.path, entry.name, entry.origin) },
        onSort = { vm.setFilesSort(it) },
        onShowHidden = { vm.setFilesShowHidden(it) },
        onUpload = { files.uploadHere(it) },
        onBeforePickUpload = files::prepareUpload,
        overwrite = uploadConflict,
        onOverwriteConfirm = { files.confirmUploadOverwrite(it) },
        onOverwriteCancel = { files.dismissUploadConflict(it) },
        // 用户自己指定过目录 → 用它；否则默认落「下载/Moke Terminal」，不打断
        onDownload = { entry -> files.download(entry, treeUri.takeIf { it.isNotBlank() }?.toUri()) },
        onPickDownloadDir = { treePicker.launch(null) },
        onSendToTerminal = if (canSend && ts != null) {
            { path: String -> scope.launch {
                if (files.listsFor(ts)) nav.ask { vm.sendToTerminal(ts.id, path); onSentToTerminal() }
                else Toast.makeText(context, R.string.session_other_server, Toast.LENGTH_LONG).show()
            } }
        } else null,
        onClearError = { files.clearError() },
        onRecover = recover,
        storage = storage,
        onRetryStorage = vm.transfers::retryStorage,
        onTaskResume = vm::resumeTransfer,
        onTaskCancel = { vm.cancelTransfer(it) },
        onTaskRemove = { vm.removeTransfer(it) },
        onTaskDiscard = { vm.discardTransfer(it) },
        taskFileName = vm::transferFileName,
        onClearFinished = { vm.clearFinishedTransfers() },
        onBack = onBack,
    )
}

/** An open document. */
@Composable
internal fun DocumentPage(app: AppPages, page: Screen.FileViewer) {
    val vm = app.vm
    val nav = app.nav
    val files = vm.files(page.place)
    val direct = page as? Screen.FileViewer.FromTerminal
    val context = LocalContext.current
    val state by files.viewer.collectAsState()
    val treeUri by vm.downloadTreeUri.collectAsState()
    val primaryFontId by vm.primaryFontId.collectAsState()
    val fallbackFontId by vm.fallbackFontId.collectAsState()
    val schemeId by vm.effectiveSchemeId.collectAsState()
    val scope = rememberCoroutineScope()
    var recovering by remember(page) { mutableStateOf(false) }
    DisposableEffect(page) { onDispose { app.networkOver = null } }
    fun once(action: suspend () -> Unit) {
        if (recovering) return
        recovering = true
        scope.launch { try { action() } finally { recovering = false } }
    }
    val recover: (NetworkRecovery) -> Unit = { recovery ->
        once {
            if (!files.pauseForRecovery(recovery.network?.id) || nav.screen !== page) return@once
            // The app may have been taken over from meanwhile.
            if (nav.moved) return@once files.recoveryClosed()
            val document = files.viewer.value
            if (document.content != null) {
                // A save started meanwhile has a connection of its own again.
                if (!document.saving) app.networkOver = recovery.network
                return@once
            }
            val back = if (direct == null) page.back else page
            if (direct == null) files.closeDocument()
            when (recovery.kind) {
                RecoveryKind.LOGIN_NETWORK, RecoveryKind.VIEW_NETWORK, RecoveryKind.EDIT_NETWORK -> app.editNetwork(recovery, back)
                RecoveryKind.EDIT_HOST -> files.state.value.host?.let { app.editHost(app.recoveryHost(it, recovery), back) }
                RecoveryKind.RETRY, RecoveryKind.USE_SSH -> Unit
            }
        }
    }
    // An editor that is on its way out must not speak for the document that took its place.
    fun shown() = files.viewer.value.opened == state.opened
    key(state.opened) { FileViewerScreen(
        state = state,
        current = { files.viewer.value },
        hostId = page.hostId,
        primaryFontId = vm.fonts.effectivePrimaryId(primaryFontId),
        fallbackFontId = vm.fonts.effectiveFallbackId(fallbackFontId),
        schemeId = schemeId,
        openFontStream = vm.fonts::openFontStream,
        onRetry = {
            once {
                if (nav.screen !== page) return@once
                val before = files.viewer.value
                if (before.recovery?.kind == RecoveryKind.RETRY) {
                    vm.refreshNetworkReads()
                    if (nav.screen !== page || files.viewer.value !== before) return@once
                }
                if (direct == null) {
                    files.retryDocument(page.hostId)
                    return@once
                }
                val ts = vm.sessions.get(direct.back.sessionId)
                val retried = ts != null && files.preview(ts, direct.path, retry = true) { nav.screen === page }
                if (!retried && nav.screen === page) Toast.makeText(context, R.string.terminal_preview_unavailable, Toast.LENGTH_SHORT).show()
            }
        },
        onRefresh = { files.refreshDocument() },
        onContinuePreview = { files.continuePreview() },
        onCancelLargePreview = { files.cancelLargePreview() },
        onLoadTail = { files.loadTail() },
        onSetDocMode = { files.setDocMode(it) },
        onToggleWrap = { files.toggleWrap() },
        onEditorState = { saved, dirty, undo, redo -> if (shown()) files.updateEditorState(saved, dirty, undo, redo) },
        onSavedShown = { if (shown()) files.savedShown(it) },
        onEditorLost = { if (shown()) files.editorLost() },
        onSave = { content -> if (shown()) files.saveText(content) },
        onConfirmConflictOverwrite = { files.confirmConflictOverwrite(it) },
        onDismissConflict = { files.dismissConflict(it) },
        onClearSaveError = { files.clearSaveError() },
        onDownload = { files.downloadViewed(it, treeUri.takeIf(String::isNotBlank)?.toUri()) },
        onDownloadExternal = { files.downloadForExternalApp(it.snapshot.path, it.snapshot.name, it.origin) },
        onRecover = { recovery -> app.change(context, recovery.kind) { recover(recovery) } },
        onBack = {
            app.leave(page, page.back)
            if (direct == null) files.closeDocument() else vm.closeFiles(page.place)
        },
    ) }
    app.networkOver?.let { entry ->
        FullScreenLayer {
            NetworkEditor(vm, entry.kind, entry.id) {
                app.networkOver = null
                files.recoveryClosed()
            }
        }
    }
}
