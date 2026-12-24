package com.briqt.moke.ui

import android.net.Uri
import com.briqt.moke.MokeApplication
import com.briqt.moke.R
import com.briqt.moke.data.HostSummary
import com.briqt.moke.data.Route
import com.briqt.moke.localized
import com.briqt.moke.net.NetworkCuts
import com.briqt.moke.net.recovery
import com.briqt.moke.net.refusalText
import com.briqt.moke.terminal.SessionManager
import com.briqt.moke.terminal.TermSession
import com.briqt.moke.terminal.sftp.EnqueueResult
import com.briqt.moke.terminal.sftp.FileOrigin
import com.briqt.moke.terminal.sftp.FileRoute
import com.briqt.moke.terminal.sftp.RemoteEntry
import com.briqt.moke.terminal.sftp.fileRoute
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.yield
import kotlinx.coroutines.withContext

/** Whose files are looked at. Each place has its own directory, open document and connection. */
sealed interface FilesPlace {
    val sessionId: String?
    data class OfHost(val hostId: String) : FilesPlace { override val sessionId get() = null }
    data class OfSession(override val sessionId: String) : FilesPlace
    /** The document that was opened from a path in the terminal. */
    data class FromTerminal(override val sessionId: String) : FilesPlace
}

/** The files of one [FilesPlace]. It stays while its session does, connected only while it is on screen. */
class FilesModel internal constructor(
    private val application: MokeApplication,
    private val scope: CoroutineScope,
    private val sessions: SessionManager,
    private val place: FilesPlace? = null,
    private val notice: (String?) -> Unit,
) {
    private val transfers = application.transfers
    private val controller = FilesController(application, scope) { notice(str(R.string.files_listing_elsewhere)) }
    private fun str(id: Int, vararg args: Any): String = application.localized(id, *args)

    val state: StateFlow<FilesUiState> = controller.state
    val viewer: StateFlow<FileViewerUiState> = controller.viewerState
    /** The network the page goes through, also before it connected, when the kernel does not know of it yet. */
    val network: StateFlow<String?> = controller.activeNetwork
    /** The listing is there, but the connection it came over is not. */
    val paused: Boolean get() = controller.isPaused

    private var leaving: Job? = null
    /** What was asked to be opened, until that is where the settings are known to lead. */
    private var asked: (() -> Unit)? = null
    /** Whether it is on screen. */
    internal var visible = false
        private set

    /**
     * Where [host] leads by now. The files of a session stay on its server, whatever its host was changed to and whoever
     * is at the address since. Before the session is there it has none.
     */
    private suspend fun configOf(host: HostSummary): FilesConfig {
        val saved = application.fileRoute(host.id)
        currentCoroutineContext().ensureActive()
        val route = saved.route
        val ok = route as? Route.Ok
        val session = if (place is FilesPlace.OfSession) sessions.get(place.sessionId) else null
        val here = ok == null || place !is FilesPlace.OfSession || session != null && leadsTo(session, saved)
        val ready = session?.dataReady?.value == true
        if (here && session != null && !ready) holdWhenReady(session)
        return FilesConfig(
            ok?.host ?: host, ok?.jump, ok?.network, if (here) route.refusalText(application) else str(R.string.route_changed),
            route.recovery, saved.epoch, saved.root, if (here && ready) session?.transport?.server() else null,
        )
    }

    /** Files that were opened first are held to the server [session] gets to. */
    private fun holdWhenReady(session: TermSession) {
        holding?.cancel()
        holding = scope.launch {
            yield()
            session.dataReady.first { it }
            session.transport.server()?.let(controller::holdTo)
        }
    }
    private var holding: Job? = null

    private fun leadsTo(ts: TermSession, saved: FileRoute): Boolean =
        sessions.previewRoute(ts, saved.route, saved.epoch)?.let { it.network == null || ts.fileBinding == saved.root } == true

    /** Shows the files again as they were left, or in the directory the terminal of [from] has changed to since. */
    fun show(host: HostSummary, from: TermSession?) {
        visible = true
        leaving?.cancel()
        val before = state.value
        if (before.host?.id != host.id || before.path.isBlank() && !viewer.value.active) return open(host, from)
        if (!paused) return
        opening?.cancel()
        opening = scope.launch {
            controller.revisit(configOf(host), from)
        }
    }

    /** A document from the terminal of [ts] is looked at again. It is read now if it was left before that. */
    fun showAgain(ts: TermSession) {
        visible = true
        leaving?.cancel()
        val path = viewer.value.path
        if (controller.unread) opening = scope.launch { if (!preview(ts, path, retry = true) { viewer.value.path == path }) controller.unreadable() }
    }

    /** Connects again after [hide] or a login, or to where its host leads by now. What is on its way is not touched. */
    fun reconnect() {
        visible = true
        leaving?.cancel()
        if (opening?.isActive == true) return
        asked?.let { return it() }
        if (paused) state.value.host?.let { show(it, null) }
    }

    /** Lets go of the connection and keeps what is shown. [soon]: only after a while, since it may be looked at again. */
    fun hide(soon: Boolean = false) {
        visible = false
        leaving?.cancel()
        opening?.cancel()
        invalidateUploadSelection()
        leaving = scope.launch(start = CoroutineStart.UNDISPATCHED) {
            if (soon) delay(LINGER_MS)
            // What is being written is seen through.
            viewer.first { !it.saving }
            controller.leave()
        }
    }

    internal fun keyCleared(id: String) { if (controller.keyCleared(id)) invalidateUploadSelection() }
    internal fun cut(cuts: NetworkCuts) = controller.cut(cuts)

    /** An upload arrived in [directory]. */
    internal fun uploaded(hostId: String, directory: String) {
        val now = state.value
        // The files went to the listed directory itself, which may be shown by a path through a link.
        val shown = now.path == directory || now.origin?.directory?.own == directory
        if ((hostId.isEmpty() || now.host?.id == hostId && shown) && controller.canAutoRefresh &&
            pendingUploadTarget == null && _uploadConflict.value == null) refresh(auto = true)
    }

    /** Starts in the current directory of [from]. */
    fun open(host: HostSummary, from: TermSession? = null) = openPage(host, from, false)

    private var opening: kotlinx.coroutines.Job? = null

    private fun openPage(host: HostSummary, from: TermSession?, selectRecent: Boolean) {
        if (host.isTelnet) return
        close()
        asked = { openPage(host, from, selectRecent) }
        controller.expect(host)
        opening = scope.launch {
            val config = configOf(host)
            val source = if (selectRecent && config.refusal == null) {
                selectHostCwdSession(sessions.sessions.value, config.targetStamp, config.networkEpoch)
            } else from
            asked = null
            controller.open(config, source)
        }
    }

    internal suspend fun preview(
        ts: TermSession, path: String, retry: Boolean = false, stillVisible: () -> Boolean,
    ): Boolean {
        if (!path.startsWith('/') || path.startsWith("//")) return false
        // A path is opened where it was seen, whoever is at the address by now.
        val server = ts.transport.server() ?: return false
        val saved = application.fileRoute(ts.host.id)
        val route = sessions.previewRoute(ts, saved.route, saved.epoch)?.takeIf { leadsTo(ts, saved) } ?: return false
        if (!stillVisible()) return false
        if (retry) {
            val document = viewer.value
            if (!document.active || document.path != path || document.loading || document.saving ||
                controller.terminalPreviewSessionId != ts.id) return false
            controller.resume(FilesConfig(route.host, route.jump, route.network, networkEpoch = saved.epoch, binding = saved.root))
            controller.retryViewer()
        } else {
            invalidateUploadSelection()
            leaving?.cancel()
            controller.openTerminalViewer(ts, route, path, server)
        }
        return true
    }

    /** Whether what is listed is on the server [ts] is on, so that a path means the same there. */
    internal suspend fun listsFor(ts: TermSession): Boolean = state.value.origin?.server.let { it != null && it == ts.transport.server() }

    /** Starts in the directory of the session with this host that was last active, if there is one. */
    fun openRecent(host: HostSummary) = openPage(host, null, true)

    private fun invalidateUploadSelection() {
        pendingUploadTarget = null
        _uploadConflict.value = null
    }
    fun close() {
        leaving?.cancel()
        opening?.cancel()
        opening = null
        holding?.cancel()
        asked = null
        invalidateUploadSelection()
        controller.close()
    }
    suspend fun pauseForRecovery(networkId: String? = null): Boolean {
        invalidateUploadSelection()
        opening?.cancel()
        val ready = controller.pauseForRecovery(networkId = networkId)
        if (!ready) notice(str(R.string.files_recovery_pending))
        return ready
    }
    fun navigate(path: String, origin: FileOrigin?) { invalidateUploadSelection(); controller.navigate(path, origin) }
    fun refresh() { invalidateUploadSelection(); refresh(auto = false) }

    private fun refresh(auto: Boolean) {
        asked?.let { return if (auto) Unit else it() }
        val before = state.value
        val host = before.host ?: return
        if (auto && !controller.canAutoRefresh) return
        val target = if (auto) controller.captureUploadTarget(before.path, before.origin) ?: return else null
        opening?.cancel()
        // Ends with the page: nothing connects again behind it.
        opening = scope.launch {
            val config = configOf(host)
            if (state.value !== before || target != null && (config.refusal != null || !target.destination.matches(Route.Ok(config.host, config.jump, config.network)))) return@launch
            controller.retry(config)
        }
    }

    suspend fun resumeForRecovery(hostId: String, forDocument: Boolean = false): Boolean {
        if (controller.terminalPreviewSessionId != null) return false
        val before = state.value
        val host = before.host?.takeIf { it.id == hostId } ?: return false
        val config = configOf(host)
        if (state.value !== before) return false
        controller.resume(config, forDocument)
        return true
    }

    suspend fun goto(path: String, origin: FileOrigin?): Boolean { invalidateUploadSelection(); return controller.goto(path, origin) }
    suspend fun mkdir(name: String, origin: FileOrigin?): Boolean { invalidateUploadSelection(); return controller.mkdir(name, origin) }
    suspend fun createFile(name: String, origin: FileOrigin?): Boolean {
        invalidateUploadSelection()
        return controller.createFile(name, origin)
    }
    suspend fun rename(entry: RemoteEntry, newName: String): Boolean {
        invalidateUploadSelection()
        return controller.rename(entry, newName)
    }
    suspend fun delete(entry: RemoteEntry): Boolean {
        invalidateUploadSelection()
        return controller.delete(entry)
    }
    fun openDocument(entry: RemoteEntry) {
        invalidateUploadSelection()
        controller.openViewer(entry)
    }
    fun closeDocument() = controller.closeViewer()
    suspend fun retryDocument(hostId: String) {
        val document = viewer.value
        if (!document.active || document.loading || document.saving || controller.terminalPreviewSessionId != null) return
        if (resumeForRecovery(hostId, forDocument = controller.documentHasServer) && viewer.value === document) controller.retryViewer()
    }

    fun refreshDocument() = controller.refreshViewer()
    fun continuePreview() = controller.continueLargePreview()
    fun cancelLargePreview(): Boolean = controller.cancelLargePreview()
    fun loadTail() = controller.loadViewerTail()
    fun setDocMode(mode: DocViewMode) = controller.setViewerDocMode(mode)
    fun savedShown(savedCount: Int) = controller.viewerSavedShown(savedCount)
    fun editorLost() = controller.viewerEditorLost()
    fun toggleWrap() = controller.toggleViewerWrap()
    fun updateEditorState(savedCount: Int, dirty: Boolean, canUndo: Boolean, canRedo: Boolean) =
        controller.updateViewerEditorState(savedCount, dirty, canUndo, canRedo)
    fun saveText(content: String) = controller.saveViewerText(content)
    fun confirmConflictOverwrite(requestId: Long) = controller.confirmViewerConflictOverwrite(requestId)
    fun dismissConflict(requestId: Long) = controller.dismissViewerConflict(requestId)
    fun clearSaveError() = controller.clearViewerSaveError()
    fun recoveryClosed() = controller.viewerRecoveryClosed()
    suspend fun downloadForExternalApp(remotePath: String, fileName: String, origin: FileOrigin?): java.io.File? =
        controller.downloadForExternalApp(remotePath, fileName, origin)
    fun clearError() = controller.clearError()
    /** An upload that waits for the user to allow overwriting. */
    private val _uploadConflict = MutableStateFlow<UploadConflict?>(null)
    val uploadConflict: StateFlow<UploadConflict?> = _uploadConflict.asStateFlow()

    private var pendingUploadTarget: UploadTarget? = null

    /** Capture before the document picker: its result cannot choose a different page or directory. */
    fun prepareUpload(directory: String, origin: FileOrigin?): Boolean {
        _uploadConflict.value = null
        pendingUploadTarget = controller.captureUploadTarget(directory, origin)
        return pendingUploadTarget != null
    }

    fun uploadHere(uris: List<Uri>) {
        val target = pendingUploadTarget
        pendingUploadTarget = null
        if (uris.isEmpty() || target == null) return
        scope.launch {
            val names = withContext(Dispatchers.IO) { uris.map { displayNameOfUri(it) } }
            if (!controller.isUploadTargetCurrent(target)) {
                notice(str(R.string.files_upload_location_changed))
                return@launch
            }
            if (names.distinct().size != names.size) {
                notice(str(R.string.files_upload_duplicate_name))
                return@launch
            }
            val inspection = controller.inspectUpload(target, names) ?: return@launch
            if (inspection.clashes.isEmpty()) startUpload(uris, inspection, confirmed = false)
            else _uploadConflict.value = UploadConflict(uris, inspection.clashes, inspection)
        }
    }

    fun confirmUploadOverwrite(pending: UploadConflict) {
        if (!_uploadConflict.compareAndSet(pending, null)) return
        val inspection = pending.inspection ?: return
        scope.launch { startUpload(pending.uris, inspection, confirmed = true) }
    }

    fun dismissUploadConflict(pending: UploadConflict) { _uploadConflict.compareAndSet(pending, null) }

    private suspend fun startUpload(uris: List<Uri>, inspection: UploadInspection, confirmed: Boolean) {
        val target = inspection.target
        val saved = sessions.storedRouteOf(target.hostId)
        val route = saved.route
        if (route is Route.InvalidNetwork) {
            if (state.value.host?.id == target.hostId) refresh(auto = false)
            return
        }
        if (!controller.isUploadTargetCurrent(target) || route !is Route.Ok || !target.destination.matches(route)) {
            notice(str(R.string.files_upload_location_changed))
            return
        }
        val added = transfers.enqueueUpload(
            route.host, uris, target.place, names = inspection.names, destination = target.destination, server = target.origin.server,
            confirmed = if (confirmed) inspection.confirmedTargets else emptyMap(), folder = target.folder,
            current = { controller.isUploadTargetCurrent(target) },
        )
        handleEnqueue(target.hostId, added)
    }

    private fun handleEnqueue(hostId: String, result: EnqueueResult) {
        when (result) {
            EnqueueResult.Added -> Unit
            EnqueueResult.InvalidNames -> notice(str(R.string.files_upload_name_invalid))
            EnqueueResult.TargetChanged -> notice(str(R.string.files_upload_location_changed))
            is EnqueueResult.Refused -> {
                if (state.value.host?.id == hostId) refresh(auto = false)
            }
        }
    }

    /** SAF URI 的显示名（拿不到就退回最后一段路径，与传输层同一口径）。 */
    private fun displayNameOfUri(uri: Uri): String {
        val ctx = application
        val fromCursor = runCatching {
            ctx.contentResolver.query(uri, arrayOf(android.provider.OpenableColumns.DISPLAY_NAME), null, null, null)
                ?.use { c -> if (c.moveToFirst() && !c.isNull(0)) c.getString(0) else null }
        }.getOrNull()
        return fromCursor ?: uri.lastPathSegment?.substringAfterLast('/') ?: "file"
    }

    /**
     * The file whose [content] was on show, from the server that was read from. The viewer may show something newer by now,
     * so nothing of this is looked up there.
     */
    fun downloadViewed(content: com.briqt.moke.terminal.sftp.RemoteFileContent, treeUri: Uri?) {
        val file = content.snapshot
        download(RemoteEntry(
            name = file.name, path = file.path, isDir = false, isLink = file.isSymlink, size = file.size, mtime = file.mtime,
            permissions = file.permissions, origin = content.origin,
        ), treeUri)
    }

    /** [treeUri] 为 null=用默认落点（下载/Moke Terminal）。 */
    fun download(entry: RemoteEntry, treeUri: Uri?) {
        val host = state.value.host ?: return
        val destination = controller.captureDownloadTarget(entry.origin?.target) ?: return
        scope.launch {
            val result = transfers.enqueueDownload(host, entry, treeUri, destination)
            when {
                result == EnqueueResult.TargetChanged -> notice(str(R.string.route_changed))
                // The listing under an open document is not where to say it.
                result is EnqueueResult.Refused && viewer.value.active ->
                    notice(result.route.refusalText(application))
                else -> handleEnqueue(host.id, result)
            }
        }
    }

    private companion object { const val LINGER_MS = 30_000L }
}
