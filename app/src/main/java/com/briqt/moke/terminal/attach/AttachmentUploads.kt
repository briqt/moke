package com.briqt.moke.terminal.attach

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.net.Uri
import android.widget.Toast
import com.briqt.moke.R
import com.briqt.moke.MokeApplication
import com.briqt.moke.core.uniffi.AttachSource
import com.briqt.moke.core.uniffi.AttachResult
import com.briqt.moke.core.uniffi.TerminalContext
import com.briqt.moke.core.uniffi.OperationId
import com.briqt.moke.data.Route
import com.briqt.moke.core.uniffi.attachmentDirectory
import com.briqt.moke.core.uniffi.attachmentInsertion
import com.briqt.moke.localized
import com.briqt.moke.net.connectCheck
import com.briqt.moke.net.connectFailureText
import com.briqt.moke.net.failure
import com.briqt.moke.terminal.KernelScreen
import com.briqt.moke.terminal.KernelTerminal
import com.briqt.moke.terminal.RefusedTransport
import com.briqt.moke.terminal.TermSession
import com.briqt.moke.terminal.TerminalAlerts
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.cancellation.CancellationException

/** What the terminal shows about the latest batch of files pasted or shared into one session. */
sealed interface AttachmentStatus {
    /** Files came from a paste that never said it would upload: nothing leaves the device until confirmed. */
    data class Confirm(val files: Int) : AttachmentStatus
    data class Uploading(val files: Int, val bytes: Long, val totalBytes: Long?) : AttachmentStatus
    /** [inserted]: the paths were typed into the session; otherwise the user can insert or copy them. */
    data class Uploaded(
        val paths: List<String>,
        val directory: String,
        val inserted: Boolean,
        val batchId: Any = Any(),
        val copyFailed: Boolean = false,
    ) : AttachmentStatus
    data class Failed(val message: String, val canRetry: Boolean) : AttachmentStatus
}

/**
 * Uploads pasted or shared files to the session's host, under `/tmp/moke-terminal-<user>/`, then inserts their
 * paths without a newline when the session is still exactly where the user left it.
 *
 * One batch per session at a time. A failed batch returns no paths and attempts to remove files
 * whose directory and ownership can still be verified. Each batch opens its own SFTP
 * connection bound to the session's route and network epoch, so SSH, mosh and SSH-instead-of-mosh sessions
 * behave the same; Telnet has no upload.
 */
class AttachmentUploads(
    context: Context,
    private val scope: CoroutineScope,
    /** Whether this session object is still the live one the manager owns. */
    private val isCurrent: (TermSession) -> Boolean,
) {
    private val appContext = context.applicationContext
    private val batches = ConcurrentHashMap<String, Batch>()
    internal var uploaderForTest: (suspend (TermSession, List<Uri>, Batch) -> AttachResult.Uploaded)? = null
    internal fun hasActiveBatch(id: String): Boolean = batches[id]?.job?.isActive == true
    /** What a retry starts from: also the last trip to the background when the files were accepted. */
    private class Source(val uris: List<Uri>, val input: AttachmentInput?, val background: Long)
    private val sources = ConcurrentHashMap<String, Source>()
    private val pending = ConcurrentHashMap<String, List<Uri>>()

    // Confirmation, progress and failure temporarily cover an unhandled receipt.
    private val receipts = ConcurrentHashMap<String, AttachmentStatus.Uploaded>()

    private fun preserveReceipt(ts: TermSession) {
        val receipt = ts.attachments.value as? AttachmentStatus.Uploaded ?: return
        if (!receipt.inserted) receipts[ts.id] = receipt
    }

    /** One upload run. Its identity guards every status write, so a cancelled run never touches the next one. */
    internal class Batch(
        val session: OperationId? = null,
        var input: AttachmentInput? = null,
        var expected: TerminalContext? = null,
        val background: Long = TerminalAlerts.lastBackgroundedAtElapsedMs,
    ) {
        lateinit var job: Job
        // Once the barrier is queued, cancellation competes with the writer.
        // Keep receiving the kernel's decision even when cancellation loses.
        var withdraw: (() -> Unit)? = null

        private val pendingProgress = AtomicReference<AttachmentStatus.Uploading?>()

        /** Coalesce IO updates and check ownership on the same main scope as cancel and completion. */
        fun reportProgress(
            scope: CoroutineScope,
            progress: AttachmentStatus.Uploading,
            status: MutableStateFlow<AttachmentStatus?>,
            current: () -> Batch?,
        ) {
            if (pendingProgress.getAndSet(progress) != null) return
            scope.launch {
                val latest = pendingProgress.getAndSet(null) ?: return@launch
                if (current() === this@Batch && job.isActive) status.value = latest
            }
        }
    }

    fun canUpload(ts: TermSession): Boolean = !ts.host.isTelnet && ts.transport !is RefusedTransport && ts.keepAliveEligible

    /** A separate upload connection can be used while the terminal is still starting. */
    fun canTake(ts: TermSession): Boolean = isCurrent(ts) && ts.alive.value && !ts.connectFailed.value && canUpload(ts)

    /**
     * Files from a paste. [announced] means the menu the user tapped said it would upload them; any other
     * paste (a menu that said "Paste", a shortcut, a middle click) asks once on the status line first.
     */
    fun offer(ts: TermSession, uris: List<Uri>, announced: Boolean) {
        if (announced) {
            start(ts, uris)
            return
        }
        if (!admissible(ts, uris)) return
        preserveReceipt(ts)
        pending[ts.id] = uris
        ts.attachments.value = AttachmentStatus.Confirm(uris.size)
    }

    fun confirm(ts: TermSession) {
        val uris = pending.remove(ts.id) ?: return
        ts.attachments.value = receipts.remove(ts.id)
        start(ts, uris)
    }

    /**
     * Returns false when the session cannot take files now; the reason is shown to the user. With [opening] the
     * page of the session is about to open: the paths go in once the user sees it, if its input is where it is now.
     */
    internal fun start(
        ts: TermSession,
        uris: List<Uri>,
        onRejected: ((Int) -> Unit)? = null,
        input: AttachmentInput? = ts.attachmentInput(),
        opening: Boolean = false,
    ): Boolean {
        if (!admissible(ts, uris, onRejected)) return false
        val origin = if (opening) ts.attachmentOrigin() else null
        preserveReceipt(ts)
        pending.remove(ts.id)
        // The picker has already returned. Any subsequent background trip invalidates this batch.
        val root = ts.transport.root
        val context = ts.session.emulator?.context()
        val expected = eligibleContext(input, ts.attachmentInput(), root, context)
        val batch = Batch(root, input, expected)
        sources[ts.id] = Source(uris, input, batch.background)
        ts.attachments.value = AttachmentStatus.Uploading(uris.size, 0L, null)
        // Registered before it runs, so the batch can always tell whether it is still the session's current one.
        batch.job = scope.launch(start = CoroutineStart.LAZY) {
            if (origin != null && batch.expected == null) {
                val shown = ts.shown(origin, root)
                batch.input = shown?.first
                batch.expected = shown?.second
                // A place that was lost is lost for another attempt too.
                sources[ts.id] = Source(uris, batch.input, batch.background)
            }
            val uploader = uploaderForTest
            val result = runCatching {
                withContext(Dispatchers.IO) {
                    if (uploader == null) upload(ts, uris, batch) else uploader(ts, uris, batch)
                }
            }
            if (batches[ts.id] !== batch) return@launch
            result.onSuccess { (directory, paths, inserted) ->
                if (!batches.remove(ts.id, batch) || !isCurrent(ts)) return@launch
                sources.remove(ts.id)
                receipts.remove(ts.id)
                ts.attachments.value = AttachmentStatus.Uploaded(paths, directory, inserted)
            }.onFailure { error ->
                if (!batches.remove(ts.id, batch) || !isCurrent(ts)) return@launch
                ts.attachments.value = when (error) {
                    is CancellationException -> receipts.remove(ts.id)
                    else -> AttachmentStatus.Failed(message(error), canRetry = error !is AttachmentProblem && error !is SecurityException && canTake(ts))
                }
            }
        }
        batches[ts.id] = batch
        batch.job.start()
        return true
    }

    fun retry(ts: TermSession) {
        val source = sources[ts.id] ?: return
        ts.attachments.value = receipts.remove(ts.id)
        // A trip to the background since then invalidated that place, and it stays so for later attempts.
        start(ts, source.uris, input = source.input.takeIf { source.background == TerminalAlerts.lastBackgroundedAtElapsedMs })
    }

    fun cancel(ts: TermSession) {
        if (ts.attachments.value !is AttachmentStatus.Uploading) return
        batches[ts.id]?.withdraw?.let { withdraw ->
            withdraw()
            return
        }
        stop(ts.id)
        sources.remove(ts.id)
        ts.attachments.value = receipts.remove(ts.id)
    }

    fun dismiss(ts: TermSession, expected: AttachmentStatus) {
        if (ts.attachments.value !== expected) return
        if (batches[ts.id]?.job?.isActive == true) return
        pending.remove(ts.id)
        sources.remove(ts.id)
        ts.attachments.value = receipts.remove(ts.id)
    }

    /** The user asked for the paths, so they go into whatever the session shows now. */
    private val inserting = ConcurrentHashMap.newKeySet<String>()
    fun insert(ts: TermSession) {
        val done = ts.attachments.value as? AttachmentStatus.Uploaded ?: return
        if (done.inserted) return
        val terminal = ts.transport
        if (!inserting.add(ts.id)) return
        ts.controller.submitComposition()
        scope.launch {
            try {
                if (canTake(ts) && terminal.insert(attachmentInsertion(done.paths), null)) {
                    ts.attachments.compareAndSet(done, done.copy(inserted = true, copyFailed = false))
                    ts.controller.view?.mokePrepareForUserInput()
                } else toast(if (canTake(ts)) R.string.attach_insert_failed else R.string.attach_session_gone)
            } finally { inserting.remove(ts.id) }
        }
    }

    fun copy(ts: TermSession) = copy(ts) { text ->
        val clipboard = appContext.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        clipboard.setPrimaryClip(ClipData.newPlainText("Moke Terminal", text))
    }

    internal fun copy(ts: TermSession, write: (String) -> Unit) {
        val done = ts.attachments.value as? AttachmentStatus.Uploaded ?: return
        try {
            write(done.paths.joinToString(" "))
            dismiss(ts, done)
        } catch (_: RuntimeException) {
            // An automatic receipt must now stay open for another attempt.
            ts.attachments.compareAndSet(done, done.copy(copyFailed = true))
            toast(R.string.attach_copy_failed)
        }
    }

    /** Session closed: stop its batch and forget what it was given. */
    fun forget(id: String) {
        stop(id)
        receipts.remove(id)
        pending.remove(id)
        sources.remove(id)
    }

    private fun stop(id: String) {
        batches.remove(id)?.job?.cancel()
    }

    private fun admissible(ts: TermSession, uris: List<Uri>, onRejected: ((Int) -> Unit)? = null): Boolean {
        val problem = when {
            ts.host.isTelnet -> R.string.attach_telnet
            !canTake(ts) -> R.string.attach_session_gone
            batches[ts.id]?.job?.isActive == true -> R.string.attach_busy
            uris.isEmpty() || !uris.all { Attachments.acceptable(appContext, it) } -> R.string.attach_unreadable
            else -> return true
        }
        when {
            onRejected != null -> onRejected(problem)
            (ts.attachments.value as? AttachmentStatus.Uploaded)?.inserted == false -> toast(problem)
            problem == R.string.attach_session_gone || problem == R.string.attach_busy -> toast(problem)
            else -> ts.attachments.value = AttachmentStatus.Failed(appContext.localized(problem), canRetry = false)
        }
        return false
    }

    private fun current(ts: TermSession, batch: Batch): Boolean =
        batches[ts.id] === batch && batch.job.isActive && canTake(ts) &&
            TerminalAlerts.appVisible && TerminalAlerts.visibleSessionId == ts.id &&
            TerminalAlerts.lastBackgroundedAtElapsedMs == batch.background &&
            batch.input != null && ts.attachmentInput() == batch.input

    internal fun barrier(ts: TermSession, batch: Batch, withdraw: () -> Unit): AttachmentBarrier? {
        val terminal = ts.transport
        val expected = batch.expected ?: return null
        fun eligible() = batch.session != null && terminal.root == batch.session && current(ts, batch) &&
            ts.session.emulator?.context() == expected
        if (!eligible()) return null
        val gate = terminal.barrier() ?: return null
        batch.withdraw = withdraw
        return AttachmentBarrier(gate, ::eligible)
    }

    private suspend fun upload(ts: TermSession, uris: List<Uri>, batch: Batch): AttachResult.Uploaded {
        if (attachmentDirectory(ts.host.username) == null) throw AttachmentProblem(R.string.attach_missing_user)
        val described = uris.map {
            currentCoroutineContext().ensureActive()
            runCatching { Attachments.describe(appContext, it) }.getOrElse { throw AttachmentProblem(R.string.attach_unreadable) }
        }
        val total = knownTotalBytes(described.map { it.size })
        val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.ROOT).format(Date())
        val sources = described.mapIndexed { index, source ->
            val fallback = if (described.size == 1) "attachment-$stamp" else "attachment-$stamp-${index + 1}"
            AttachSource(source.uri.toString(), source.displayName, source.mime, fallback)
        }
        // The terminal may still be starting. Only the server it gets to may have the files.
        val session = batch.session ?: ts.transport.admitted() ?: throw AttachmentProblem(R.string.attach_session_gone)
        if (!isCurrent(ts)) throw CancellationException("session closed")
        val app = appContext as MokeApplication
        val route = Route.Ok(ts.host, ts.jumpHost, ts.network)
        app.connectCheck(ts.host.id, route).failure(ts.host.id)?.let { throw it }
        return uploadAttachments(
            app, route, ts.scopeKey.networkEpoch,
            session, sources, batch.expected, storageRoot = ts.fileBinding,
            barrier = { withdraw -> barrier(ts, batch, withdraw) },
        ) { bytes ->
            batch.reportProgress(scope, AttachmentStatus.Uploading(sources.size, bytes, total), ts.attachments) { batches[ts.id] }
        }
    }

    private fun message(error: Throwable): String = when (error) {
        is AttachmentProblem -> error.directory?.let { appContext.localized(error.text, it) } ?: appContext.localized(error.text)
        is SecurityException -> appContext.localized(R.string.attach_unreadable)
        else -> appContext.localized(R.string.attach_failed, error.connectFailureText(appContext))
    }

    private fun toast(text: Int) {
        Toast.makeText(appContext, appContext.localized(text), Toast.LENGTH_SHORT).show()
    }
}

/** Waits until the user sees this session with its input still at [origin]; null once it is not, or soon after. */
private suspend fun TermSession.shown(origin: AttachmentOrigin, root: OperationId?): Pair<AttachmentInput, TerminalContext>? {
    val screen = session.emulator ?: return null
    fun lost() = origin.lost(userInputCount, attachmentInputTracker.revision())
    return withTimeoutOrNull(OPENING_MS) {
        // Either may come last: the page, or the pane of a multiplexer that was not observed while it was away.
        combine(screen.contexts, tmuxState) { _, _ ->
            val input = attachmentInput()
            eligibleContext(input, input, root, screen.context())?.let { input!! to it }
        }.first { it != null || lost() }
    }?.takeUnless { lost() }
}

private const val OPENING_MS = 3_000L

/** A retried upload carries the original input. Recheck it at admission as well as at settlement. */
internal fun eligibleContext(
    input: AttachmentInput?, current: AttachmentInput?, root: OperationId?, context: TerminalContext?,
): TerminalContext? = context?.takeIf { it.visible && root != null && input != null && input == current }
