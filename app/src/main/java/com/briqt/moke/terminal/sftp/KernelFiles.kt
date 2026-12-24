package com.briqt.moke.terminal.sftp

import android.content.Context
import com.briqt.moke.MokeApplication
import com.briqt.moke.R
import com.briqt.moke.core.uniffi.EffectiveTarget
import com.briqt.moke.core.uniffi.FileException
import com.briqt.moke.core.uniffi.FilePage
import com.briqt.moke.core.uniffi.HostKeys
import com.briqt.moke.core.uniffi.InternalException
import com.briqt.moke.core.uniffi.PageChange
import com.briqt.moke.core.uniffi.PageChanged
import com.briqt.moke.core.uniffi.PageProgress
import com.briqt.moke.core.uniffi.PagePreview
import com.briqt.moke.core.uniffi.PageSnapshot
import com.briqt.moke.core.uniffi.PreviewFormat
import com.briqt.moke.core.uniffi.SaveReason
import com.briqt.moke.core.uniffi.SaveResult
import com.briqt.moke.core.uniffi.SaveStage
import com.briqt.moke.core.uniffi.SshException
import com.briqt.moke.core.uniffi.openFilePage
import com.briqt.moke.data.HostSummary
import com.briqt.moke.data.NetworkSummary
import com.briqt.moke.data.Route
import com.briqt.moke.data.routeSpec
import com.briqt.moke.localized
import com.briqt.moke.net.NetworkCuts
import com.briqt.moke.net.connectCheck
import com.briqt.moke.net.failure
import com.briqt.moke.net.fileDialsDrained
import com.briqt.moke.terminal.FILE_RETIREMENT_MILLIS
import com.briqt.moke.terminal.HostAttempt
import com.briqt.moke.terminal.sshFailure
import com.briqt.moke.terminal.TmuxOwnerProof
import com.briqt.moke.terminal.TmuxRemote
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout

/**
 * A file page the kernel runs: one lazily dialed connection and serial jobs, each with the retry rule of the
 * operation it replaces. Each admission of its root has a host attempt of its own. Closing revokes the page and
 * its prompts at once and forgets its root once the kernel reclaimed it.
 */
internal class KernelFiles(
    host: HostSummary,
    jumpHost: HostSummary?,
    context: Context,
    network: NetworkSummary? = null,
    expectedEpoch: Long? = null,
    storageRoot: com.briqt.moke.core.uniffi.OperationId? = null,
    private val dialsDrained: suspend (String) -> Boolean = { network == null || fileDialsDrained(it) },
    /** The only server anything is listed or read from, if it matters which one. */
    private val only: HostKeys? = null,
) : Closeable {
    private val app = context.applicationContext as MokeApplication
    private val access = app.connectionAccess
    private val expectedBinding = storageRoot ?: app.sessions.fileBinding()
    private val resolveBeforeAdmission = expectedEpoch != null && storageRoot == null
    private val binding = access.bind(Route.Ok(host, jumpHost, network), expectedEpoch)
    internal val networkId = network?.id
    internal fun endedBy(cuts: NetworkCuts) = cuts.cover(expectedBinding, networkId, binding.networkEpoch)
    /** The attempt of the admitted root, or the one the next admission uses. */
    @Volatile private var attempt = HostAttempt(app, access, binding) {}
    internal val authentication: HostAttempt get() = attempt
    internal val authenticationOwner get() = attempt.owner
    private val target = EffectiveTarget(host.routeSpec(), jumpHost?.routeSpec(), network?.routeSpec())
    private val opening = Mutex()
    @Volatile private var page: FilePage? = null
    @Volatile private var root: com.briqt.moke.core.uniffi.OperationId? = null
    private val closed get() = retirement.get() != null
    private val serials = AtomicLong()
    private val reads = AtomicLong()
    private val retirement = AtomicReference<CompletableDeferred<Boolean>?>()

    /** The shared result of the current close, including consumed dial leases. */
    internal val retired: Deferred<Boolean> get() = checkNotNull(retirement.get())

    private suspend fun page(): FilePage = opening.withLock {
        if (closed) throw IOException(app.localized(R.string.ssh_connection_reset))
        page?.let { return@withLock it }
        val admitting = attempt
        val (op, opened) = try {
            app.connectCheck(binding.route.host.id, binding.route).failure(binding.route.host.id)?.let { throw it }
            val route = if (resolveBeforeAdmission) app.fileRoute(binding.route.host.id) else null
            if (route != null && (route.target != target || route.binding?.networkEpoch != binding.networkEpoch ||
                    (networkId != null && expectedBinding != null && expectedBinding != route.root))) {
                throw com.briqt.moke.data.RouteUnavailable(binding.route.host.id, route.route)
            }
            app.kernelHost.submitOwned(admitting) { _, op ->
                val storage = route?.root ?: expectedBinding ?: app.kernelHost.storeRoot
                op to openFilePage(op, target, binding.networkEpoch.toULong(), storage)
            }
        } catch (failure: Throwable) {
            // The refused admission forgot its root and retired its attempt; the next one starts afresh.
            if (!closed) attempt = HostAttempt(app, access, binding) {}
            throw failure
        }
        // Published together, under the lock a close waits for.
        root = op
        page = opened
        opened
    }

    private suspend fun <T> call(block: suspend (FilePage) -> T): T = try {
        val pages = page()
        try {
            block(pages)
        } finally {
            withContext(NonCancellable) { runCatching { pages.notice() }.getOrNull()?.let { notice = it } }
        }
    } catch (failure: FileException) {
        throw translate(failure)
    }

    private fun translate(failure: FileException): Throwable {
        if (failure is FileException.OtherServer) return OtherServerException(app.localized(R.string.sftp_save_other_key))
        if (failure is FileException.OtherConnection) return IOException(app.localized(R.string.sftp_save_answer_stale))
        if (failure is FileException.Stale) return IOException(app.localized(R.string.files_listing_stale))
        if (failure is FileException.PartlyDeleted) return IOException(app.localized(R.string.files_delete_stopped))
        val recorded = (failure as? FileException.Connect)?.dial?.let { attempt.dialRecord(it) }
        return fileFailure(failure, recorded, app.localized(R.string.sftp_operation_failed)) {
            app.sshFailure(it, binding.route.network)
        }
    }

    /** A notice a dial left, such as a newly trusted host key; taken once. */
    @Volatile private var notice: String? = null

    fun consumeNotice(): String? = notice.also { notice = null }

    /** Connects once without retrying a failed handshake. */
    suspend fun ensureConnected() = call { it.connect() }

    suspend fun homePath(): String = call { it.home() }

    suspend fun canonicalize(path: String): String = call { it.canonicalize(path) }

    suspend fun list(path: String): RemoteListing {
        val listing = call { it.list(path) }
        if (only != null && listing.server != only) throw OtherServerException(app.localized(R.string.session_other_server))
        val origin = FileOrigin(target, listing.server, listing.directory)
        return RemoteListing(listing.entries.map {
            RemoteEntry(it.name, it.path, it.isDir, it.isLink, it.size, it.mtime, it.permissions, origin, it.mode)
        }, origin)
    }

    suspend fun stat(path: String): RemoteStat? = call { it.stat(path) }?.let { RemoteStat(it.size, it.mtime, it.isDir) }

    suspend fun inspectSnapshot(path: String): RemoteFileSnapshot = call { it.snapshot(path) }.remote(target)

    /** The directory a change is made in. Only what a listing showed is changed by its name. */
    private fun FileOrigin?.listed() = checkNotNull(this?.directory)

    /** Every change says which [server] showed what it changes, and is made there or nowhere. */
    private suspend fun change(server: HostKeys, change: PageChange): PageChanged {
        val serial = serials.incrementAndGet().toULong()
        return try {
            call { it.change(serial, server, change) }
        } finally {
            page?.ack(serial)
        }
    }

    private fun invalidName() = IllegalArgumentException(app.localized(R.string.files_entry_name_invalid))

    /** Makes [name] in the directory listed at [origin]. */
    suspend fun mkdir(origin: FileOrigin, name: String) {
        if (change(origin.server, PageChange.Mkdir(origin.listed(), name)) == PageChanged.Invalid) throw invalidName()
    }

    /** Creates an empty file in the directory listed at [origin] exclusively, failing on any existing entry. */
    suspend fun createEmptyFile(origin: FileOrigin, rawName: String): Pair<RemoteFileSnapshot, FileOrigin> =
        when (val created = change(origin.server, PageChange.Create(origin.listed(), rawName))) {
            is PageChanged.Created -> created.snapshot.remote(target) to FileOrigin(target, created.snapshot.server)
            PageChanged.Exists -> throw SftpEntryExistsException(app.localized(R.string.files_create_exists))
            else -> throw invalidName()
        }

    /** Renames without replacing an existing entry; returns the new path. */
    suspend fun renameEntry(entry: RemoteEntry, newName: String): String =
        when (val renamed = change(checkNotNull(entry.origin).server, PageChange.Rename(entry.origin.listed(), entry.name, newName))) {
            is PageChanged.Path -> renamed.path
            else -> throw invalidName()
        }

    /** Deletes a file, a link itself, or a real directory post-order, if [entry] still is what it was listed as. */
    suspend fun deleteEntry(entry: RemoteEntry) {
        change(checkNotNull(entry.origin).server, PageChange.Delete(entry.origin.listed(), entry.name, entry.mode))
    }

    /**
     * Sends [content] to [server] and nobody else. An answer to a question goes over the connection it was asked on,
     * [answers], or not at all. Throws only when nothing was written: once the write began the kernel always answers
     * with how it ended.
     */
    suspend fun saveTextFile(
        path: String,
        expected: FileEvidence,
        content: String,
        decodedMeta: DecodedText,
        reviewOnly: Boolean,
        server: HostKeys,
        answers: ULong? = null,
    ): SaveReply {
        require(decodedMeta.canEdit)
        val bytes = TextCodec.encodeText(content, decodedMeta.charset, decodedMeta.hasBom, decodedMeta.lineEnding)
        val draft = MessageDigest.getInstance("SHA-256").digest(bytes)
        return try {
            val saved = change(server, PageChange.Save(expected.request(path, bytes, reviewOnly), answers)) as PageChanged.Saved
            SaveReply(saved.result, draft, saved.content, saved.connection)
        } catch (_: InternalException) {
            // The answer itself was lost. A check cannot have written anything.
            SaveReply(
                if (reviewOnly) SaveResult.NotWritten(SaveStage.VERIFY, SaveReason.Failed, false)
                else SaveResult.Unknown(SaveStage.WRITE, false), draft,
            )
        }
    }

    /**
     * Inspects and loads a file for the built-in viewer under the preview limits. Only the private copy the
     * final pass names is kept. With [server] the file is read from it and nobody else.
     */
    suspend fun inspectAndRead(
        path: String,
        confirmed: Boolean = false,
        onProgress: (Long, Long) -> Unit = { _, _ -> },
        server: HostKeys?,
    ): RemoteFileContent {
        val read = reads.incrementAndGet().toULong()
        val viewer = app.viewerFiles
        try {
            return when (val preview = withProgress(read, onProgress) { call { it.preview(path, confirmed, read, server ?: only) } }) {
                is PagePreview.Confirm ->
                    RemoteFileContent.ConfirmLargePreview(preview.snapshot.remote(target), preview.format, preview.soft, preview.text)
                is PagePreview.OversizedText -> RemoteFileContent.OversizedText(preview.snapshot.remote(target), preview.hard)
                is PagePreview.OversizedMedia ->
                    RemoteFileContent.OversizedMedia(preview.snapshot.remote(target), preview.format, preview.hard)
                is PagePreview.Binary -> RemoteFileContent.Binary(preview.snapshot.remote(target))
                is PagePreview.Text -> RemoteFileContent.Text(
                    preview.snapshot.remote(target).copy(size = preview.size), preview.format, TextCodec.decodeText(preview.bytes),
                    FileOrigin(target, preview.snapshot.server),
                )
                is PagePreview.Stored -> {
                    val file = checkNotNull(viewer.accept(checkNotNull(root).serial, read, preview.token))
                    // Until the content is returned the copy is still this read's to delete.
                    try {
                        val sized = preview.snapshot.remote(target).copy(size = preview.size)
                        when (preview.format) {
                            PreviewFormat.PDF -> RemoteFileContent.PdfDocument(sized, file)
                            PreviewFormat.SVG -> RemoteFileContent.SvgImage(sized, file)
                            PreviewFormat.BITMAP_IMAGE -> RemoteFileContent.BitmapImage(sized, file)
                            else -> {
                                val job = currentCoroutineContext()[Job]
                                val charset = TextCodec.detectFileEncoding(file) { job?.isActive == false }
                                currentCoroutineContext().ensureActive()
                                RemoteFileContent.LargeText(sized, preview.format, file, charset, TextCodec.sampleLineEnding(file, charset))
                            }
                        }
                    } catch (failure: Throwable) {
                        viewer.discard(file)
                        throw failure
                    }
                }
            }
        } finally {
            root?.let { viewer.release(it.serial, read) }
        }
    }

    /** Runs [work] while reporting the progress of [read]. */
    private suspend fun <T> withProgress(read: ULong, onProgress: (Long, Long) -> Unit, work: suspend () -> T): T =
        coroutineScope {
            val reporting = launch {
                val pages = page()
                var seen = PageProgress(0uL, -1, -1)
                while (true) {
                    seen = pages.progress(seen)
                    if (seen.read == read) onProgress(seen.loaded, seen.total)
                }
            }
            try { work() } finally { reporting.cancel() }
        }

    /** The end of a file as text, from a whole line on. With [server] the file is read from it and nobody else. */
    suspend fun readTail(path: String, server: HostKeys?): RemoteFileContent.TailText {
        val tail = call { it.tail(path, server ?: only) }
        return RemoteFileContent.TailText(
            tail.snapshot.remote(target), TextCodec.sliceTailText(tail.bytes, tail.offset > 0), tail.offset,
        )
    }

    /**
     * A private copy of a file another application may read, named [name]; the caller [discard]s it. It is read from
     * [server], where the file was found, and nobody else.
     */
    suspend fun exportShared(path: String, name: String, server: HostKeys): File {
        val read = reads.incrementAndGet().toULong()
        val viewer = app.viewerFiles
        try {
            val token = call { it.export(path, name, read, server) }
            return checkNotNull(viewer.accept(checkNotNull(root).serial, read, token))
        } finally {
            root?.let { viewer.release(it.serial, read) }
        }
    }

    /** The attributes of [name] in the directory listed at [origin], or null when missing; anything but a regular file is unverified. */
    internal suspend fun inspectUpload(origin: FileOrigin, name: String): SftpAttributes? =
        call { it.inspect(origin.listed(), name, origin.server) }?.attributes()?.also {
            if (it.type != SftpFileType.REGULAR || it.size == null || it.mtime == null) {
                throw IOException(app.localized(R.string.transfer_unverified))
            }
        }

    internal suspend fun probe(command: String): String? = call { it.probe(command) }

    /** The directory of the observed non-multiplexed shell, probed over this page's connection. */
    internal suspend fun probeWitnessedShellCwd(nonce: String, expectedOwner: TmuxOwnerProof?): String? {
        val output = runCatching { probe(TmuxRemote.shellCwd(nonce)) }.getOrNull() ?: return null
        return TmuxRemote.parseShellCwd(output, nonce, expectedOwner)
    }

    /** Deletes a private copy this page handed out, off the caller. */
    fun discard(file: File) {
        app.kernelHost.scope.launch(Dispatchers.IO) { app.viewerFiles.discard(file) }
    }

    /** Only the first close cancels prompts and starts cleanup, even when IO and the UI leave together. */
    override fun close() = retire(null)

    /** Only an explicit retry can replace a failed result. Never start a second cleanup while one runs. */
    internal suspend fun retirement(retry: Boolean): Deferred<Boolean> {
        val previous = checkNotNull(retirement.get())
        if (retry && previous.isCompleted && !previous.await()) retire(previous)
        return retired
    }

    private fun retire(previous: CompletableDeferred<Boolean>?) {
        val result = CompletableDeferred<Boolean>()
        if (!retirement.compareAndSet(previous, result)) return
        if (previous == null) attempt.cancel()
        val host = app.kernelHost
        host.scope.launch {
            val success = try {
                val owned = opening.withLock { root }
                if (owned != null) {
                    try {
                        host.closeOwned(owned, attempt)
                    } finally {
                        app.viewerFiles.close(owned.serial)
                    }
                    // A consumed ticket no longer has host work. Its connection can still be closing.
                    val key = checkNotNull(attempt.fileRoot)
                    withTimeout(FILE_RETIREMENT_MILLIS) {
                        while (!dialsDrained(key)) delay(50)
                    }
                }
                true
            } catch (_: Exception) {
                false
            }
            result.complete(success)
        }.invokeOnCompletion { if (it != null) result.complete(false) }
    }
}

/**
 * The exception a failed page job raises, as the operation it replaces did: a failed dial shows what the host
 * recorded for the last dial, otherwise the translated error.
 */
internal fun fileFailure(
    failure: FileException,
    lastDial: Throwable?,
    localMessage: String,
    translate: (SshException) -> Throwable,
): Throwable = when (failure) {
    is FileException.Connect -> lastDial ?: translate(failure.error)
    is FileException.Operation -> translate(failure.error)
    is FileException.Directory -> DirectoryPreviewException()
    is FileException.Cancelled -> CancellationException()
    is FileException.Local, is FileException.Busy, is FileException.Gone, is FileException.OtherServer,
    is FileException.OtherConnection, is FileException.Stale, is FileException.PartlyDeleted -> IOException(localMessage)
}

/** A link its server cannot resolve for saving still previews, without evidence. */
private fun PageSnapshot.remote(target: EffectiveTarget): RemoteFileSnapshot {
    val origin = FileOrigin(target, server)
    evidence?.let { return it.freeze().snapshot().copy(origin = origin) }
    val attributes = attrs.attributes()
    return RemoteFileSnapshot(
        path, RemotePath.name(path), attributes.size ?: -1, attributes.mtime ?: -1,
        attributes.type == SftpFileType.DIRECTORY, link, attributes.permissionsMask, permissionsOf(attributes, link), origin = origin,
    )
}
