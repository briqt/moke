package com.briqt.moke.terminal.attach

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.net.Uri
import android.widget.Toast
import com.briqt.moke.R
import com.briqt.moke.core.uniffi.attachmentCandidate
import com.briqt.moke.core.uniffi.attachmentDirectory
import com.briqt.moke.core.uniffi.attachmentInsertion
import com.briqt.moke.core.uniffi.attachmentName
import com.briqt.moke.localized
import com.briqt.moke.net.connectFailureText
import com.briqt.moke.terminal.KernelScreen
import com.briqt.moke.terminal.KernelSshTransport
import com.briqt.moke.terminal.RefusedTransport
import com.briqt.moke.terminal.TermSession
import com.briqt.moke.terminal.TerminalAlerts
import com.briqt.moke.terminal.sftp.SftpSession
import com.briqt.moke.terminal.sftp.UnsafeAttachmentDirectory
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
import kotlinx.coroutines.job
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
 * Uploads pasted or shared files to the session's host, under `/tmp/moke-<user>/`, then inserts their
 * paths without a newline when the session is still exactly where the user left it.
 *
 * One batch per session at a time, and a batch is all or nothing: if any file fails, the files it already
 * wrote are removed, so a retry never leaves numbered copies behind. Each batch opens its own SFTP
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
    internal var uploaderForTest: (suspend (TermSession, List<Uri>, Batch) -> Pair<String, List<String>>)? = null
    internal fun hasActiveBatch(id: String): Boolean = batches[id]?.job?.isActive == true
    private class Source(val uris: List<Uri>, val input: AttachmentInput?)
    private val sources = ConcurrentHashMap<String, Source>()
    private val pending = ConcurrentHashMap<String, List<Uri>>()

    // Confirmation, progress and failure temporarily cover an unhandled receipt.
    private val receipts = ConcurrentHashMap<String, AttachmentStatus.Uploaded>()

    private fun preserveReceipt(ts: TermSession) {
        val receipt = ts.attachments.value as? AttachmentStatus.Uploaded ?: return
        if (!receipt.inserted) receipts[ts.id] = receipt
    }

    /** One upload run. Its identity guards every status write, so a cancelled run never touches the next one. */
    internal class Batch {
        lateinit var job: Job
        @Volatile var abortConnection: (() -> Unit)? = null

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

        fun cancel(scope: CoroutineScope, timeoutMs: Long = FORCE_ABORT_MS): Job {
            job.cancel()
            return scope.launch {
                // A cancelled job is inactive even while a blocking write is still running.
                withTimeoutOrNull(timeoutMs) { job.join() }
                if (!job.isCompleted) abortConnection?.invoke()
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

    /** Returns false when the session cannot take files now; the reason is shown to the user. */
    internal fun start(
        ts: TermSession,
        uris: List<Uri>,
        onRejected: ((Int) -> Unit)? = null,
        input: AttachmentInput? = ts.attachmentInput(),
    ): Boolean {
        if (!admissible(ts, uris, onRejected)) return false
        preserveReceipt(ts)
        pending.remove(ts.id)
        sources[ts.id] = Source(uris, input)
        // The picker has already returned. Any subsequent background trip invalidates this batch.
        val lastBackground = TerminalAlerts.lastBackgroundedAtElapsedMs
        val context = (ts.session.emulator as? KernelScreen)?.context()
        val batch = Batch()
        ts.attachments.value = AttachmentStatus.Uploading(uris.size, 0L, null)
        // Registered before it runs, so the batch can always tell whether it is still the session's current one.
        batch.job = scope.launch(start = CoroutineStart.LAZY) {
            val uploader = uploaderForTest
            val result = runCatching {
                withContext(Dispatchers.IO) {
                    if (uploader != null) uploader(ts, uris, batch) else upload(ts, uris, batch)
                }
            }
            if (batches[ts.id] !== batch) return@launch
            result.onSuccess { (directory, paths) ->
                val inserted = TerminalAlerts.appVisible && TerminalAlerts.visibleSessionId == ts.id &&
                    TerminalAlerts.lastBackgroundedAtElapsedMs == lastBackground &&
                    input != null && ts.attachmentInput() == input &&
                    if (ts.transport is KernelSshTransport) {
                        context != null && context.visible && context == (ts.session.emulator as? KernelScreen)?.context() &&
                            canTake(ts) && ts.transport.insert(attachmentInsertion(paths), context)
                    } else tryInsert(ts, paths)
                if (!batches.remove(ts.id, batch) || !isCurrent(ts)) return@launch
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
        start(ts, source.uris, input = source.input)
    }

    fun cancel(ts: TermSession) {
        if (ts.attachments.value !is AttachmentStatus.Uploading) return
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

    private fun tryInsert(ts: TermSession, paths: List<String>): Boolean =
        canTake(ts) && ts.dataReady.value && ts.controller.tryPasteText(ts.session, attachmentInsertion(paths))

    /** The user asked for the paths, so they go into whatever the session shows now. */
    private val inserting = ConcurrentHashMap.newKeySet<String>()
    fun insert(ts: TermSession) {
        val done = ts.attachments.value as? AttachmentStatus.Uploaded ?: return
        if (done.inserted) return
        if (ts.transport is KernelSshTransport) {
            if (!inserting.add(ts.id)) return
            scope.launch {
                try {
                    if (canTake(ts) && ts.transport.insert(attachmentInsertion(done.paths), null)) {
                        ts.attachments.compareAndSet(done, done.copy(inserted = true, copyFailed = false))
                        ts.controller.view?.mokePrepareForUserInput()
                    } else toast(if (canTake(ts)) R.string.attach_insert_failed else R.string.attach_session_gone)
                } finally { inserting.remove(ts.id) }
            }
            return
        }
        if (tryInsert(ts, done.paths)) ts.attachments.compareAndSet(done, done.copy(inserted = true, copyFailed = false))
        else toast(if (canTake(ts)) R.string.attach_insert_failed else R.string.attach_session_gone)
    }

    fun copy(ts: TermSession) = copy(ts) { text ->
        val clipboard = appContext.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        clipboard.setPrimaryClip(ClipData.newPlainText("moke", text))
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

    /**
     * Cancels between chunks so the batch can still delete what it wrote over its live connection; the
     * connection is forced closed only if a write hangs past [FORCE_ABORT_MS].
     */
    private fun stop(id: String) {
        batches.remove(id)?.cancel(scope)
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

    private suspend fun upload(ts: TermSession, uris: List<Uri>, batch: Batch): Pair<String, List<String>> {
        val directory = attachmentDirectory(ts.host.username) ?: throw AttachmentProblem(R.string.attach_missing_user)
        val described = uris.map {
            currentCoroutineContext().ensureActive()
            runCatching { Attachments.describe(appContext, it) }.getOrElse { throw AttachmentProblem(R.string.attach_unreadable) }
        }
        val totalBytes = knownTotalBytes(described.map { it.size })
        val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.ROOT).format(Date())
        val job = currentCoroutineContext().job
        fun checkCurrent() {
            job.ensureActive()
            if (!isCurrent(ts)) throw CancellationException("session closed")
        }
        checkCurrent()
        val session = SftpSession(ts.host, ts.jumpHost, appContext, ts.network, ts.scopeKey.networkEpoch)
        batch.abortConnection = session::abort
        return try {
            session.use { remote ->
                checkCurrent()
                remote.ensurePrivateDirectory(directory)
                val written = ArrayList<String>()
                try {
                    var finished = 0L
                    described.forEachIndexed { index, source ->
                        checkCurrent()
                        val fallback = if (described.size == 1) "attachment-$stamp" else "attachment-$stamp-${index + 1}"
                        val name = attachmentName(source.displayName, source.mime, fallback)
                        var bytes = 0L
                        val path = (0u until MAX_NAME_ATTEMPTS).firstNotNullOfOrNull { attempt ->
                            checkCurrent()
                            val candidate = "$directory/${attachmentCandidate(name, attempt)}"
                            candidate.takeIf {
                                remote.uploadNewPrivate(
                                    directory,
                                    candidate,
                                    open = {
                                        appContext.contentResolver.openInputStream(source.uri)
                                            ?: throw AttachmentProblem(R.string.attach_unreadable)
                                    },
                                    onProgress = { n ->
                                        bytes = n
                                        batch.reportProgress(
                                            scope, AttachmentStatus.Uploading(described.size, finished + n, totalBytes), ts.attachments,
                                        ) { batches[ts.id] }
                                    },
                                    cancelled = { !job.isActive },
                                )
                            }
                        } ?: throw AttachmentProblem(R.string.attach_no_name)
                        written += path
                        finished += bytes
                    }
                } catch (e: Throwable) {
                    // All or nothing. A directory that stopped being ours is left alone: its paths are not trusted.
                    if (e !is UnsafeAttachmentDirectory) written.forEach { runCatching { remote.removeOwned(it) } }
                    throw e
                }
                directory to written.toList()
            }
        } finally {
            batch.abortConnection = null
        }
    }

    private fun message(error: Throwable): String = when (error) {
        is AttachmentProblem -> appContext.localized(error.text)
        is UnsafeAttachmentDirectory -> appContext.localized(R.string.attach_unsafe_dir, error.path)
        is SecurityException -> appContext.localized(R.string.attach_unreadable)
        else -> appContext.localized(R.string.attach_failed, error.connectFailureText(appContext))
    }

    private fun toast(text: Int) {
        Toast.makeText(appContext, appContext.localized(text), Toast.LENGTH_SHORT).show()
    }

    private class AttachmentProblem(val text: Int) : Exception()

    private companion object {
        const val MAX_NAME_ATTEMPTS = 100u
        const val FORCE_ABORT_MS = 3_000L
    }
}
