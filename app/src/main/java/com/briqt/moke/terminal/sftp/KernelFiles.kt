package com.briqt.moke.terminal.sftp

import android.content.Context
import com.briqt.moke.MokeApplication
import com.briqt.moke.R
import com.briqt.moke.core.uniffi.EffectiveTarget
import com.briqt.moke.core.uniffi.FileException
import com.briqt.moke.core.uniffi.FilePage
import com.briqt.moke.core.uniffi.PageChange
import com.briqt.moke.core.uniffi.PageChanged
import com.briqt.moke.core.uniffi.PagePreview
import com.briqt.moke.core.uniffi.PageSnapshot
import com.briqt.moke.core.uniffi.PreviewFormat
import com.briqt.moke.core.uniffi.SaveResult
import com.briqt.moke.core.uniffi.SshException
import com.briqt.moke.core.uniffi.openFilePage
import com.briqt.moke.data.HostSummary
import com.briqt.moke.data.NetworkSummary
import com.briqt.moke.data.Route
import com.briqt.moke.data.routeSpec
import com.briqt.moke.localized
import com.briqt.moke.terminal.HostAttempt
import com.briqt.moke.terminal.RustSshHooks
import java.io.Closeable
import java.io.IOException
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * A file page the kernel runs: one lazily dialed connection and serial jobs, each with the retry rule of the
 * operation it replaces. Closing revokes the page at once and forgets its root once the kernel reclaimed it.
 */
internal class KernelFiles(
    host: HostSummary,
    jumpHost: HostSummary?,
    context: Context,
    network: NetworkSummary? = null,
    expectedEpoch: Long? = null,
) : Closeable {
    private val app = context.applicationContext as MokeApplication
    private val access = app.connectionAccess
    private val binding = access.bind(Route.Ok(host, jumpHost, network), expectedEpoch)
    private val attempt = HostAttempt(app, access, binding) {}
    internal val authenticationOwner get() = attempt.owner
    private val target = EffectiveTarget(host.routeSpec(), jumpHost?.routeSpec(), network?.routeSpec())
    private val opening = Mutex()
    @Volatile private var page: FilePage? = null
    @Volatile private var root: com.briqt.moke.core.uniffi.OperationId? = null
    @Volatile private var closed = false
    private val serials = AtomicLong()
    private val reads = AtomicLong()

    private suspend fun page(): FilePage = opening.withLock {
        if (closed) throw IOException("session closed")
        page ?: app.kernelHost.submitOwned(attempt) { _, op ->
            root = op
            openFilePage(op, target, binding.networkEpoch.toULong())
        }.also { page = it }
    }

    private suspend fun <T> call(block: suspend (FilePage) -> T): T = try {
        block(page())
    } catch (failure: FileException) {
        throw translate(failure)
    }

    private fun translate(failure: FileException): Throwable =
        fileFailure(failure, attempt.lastDial, app.localized(R.string.sftp_operation_failed)) {
            RustSshHooks(app, access, binding, app.knownHosts) {}.translate(it)
        }

    /** Takes the notice of the last dial, once. */
    suspend fun consumeNotice(): String? = page?.notice()

    /** Connects once without retrying a failed handshake. */
    suspend fun ensureConnected() = call { it.connect() }

    suspend fun homePath(): String = call { it.home() }

    suspend fun canonicalize(path: String): String = call { it.canonicalize(path) }

    suspend fun list(path: String): List<RemoteEntry> = call { it.list(path) }.map {
        RemoteEntry(it.name, it.path, it.isDir, it.isLink, it.size, it.mtime, it.permissions)
    }

    suspend fun stat(path: String): RemoteStat? = call { it.stat(path) }?.let { RemoteStat(it.size, it.mtime, it.isDir) }

    suspend fun inspectSnapshot(path: String): RemoteFileSnapshot = call { it.snapshot(path) }.remote()

    private suspend fun change(change: PageChange): PageChanged {
        val serial = serials.incrementAndGet().toULong()
        return try {
            call { it.change(serial, change) }
        } finally {
            page?.ack(serial)
        }
    }

    suspend fun mkdir(path: String) {
        change(PageChange.Mkdir(path))
    }

    /** Creates an empty file exclusively, failing on any existing entry. */
    suspend fun createEmptyFile(dirPath: String, rawName: String): RemoteFileSnapshot =
        when (val created = change(PageChange.Create(dirPath, rawName))) {
            is PageChanged.Created -> created.snapshot.remote()
            PageChanged.Exists -> throw SftpEntryExistsException(app.localized(R.string.files_create_exists))
            else -> throw IllegalArgumentException("Invalid entry name")
        }

    /** Renames without replacing an existing entry; returns the new path. */
    suspend fun renameEntry(parentDir: String, currentName: String, newName: String): String =
        when (val renamed = change(PageChange.Rename(parentDir, currentName, newName))) {
            is PageChanged.Path -> renamed.path
            else -> throw IllegalArgumentException("Invalid entry name")
        }

    /** Deletes a file, a link itself, or a real directory post-order. */
    suspend fun deleteEntry(path: String, isDir: Boolean, isLink: Boolean) {
        change(PageChange.Delete(path, isDir, isLink))
    }

    suspend fun saveTextFile(
        path: String,
        expected: FileEvidence,
        content: String,
        decodedMeta: DecodedText,
        reviewOnly: Boolean,
    ): SaveResult {
        // A failure before the save was dispatched throws; a dispatched save reports its own stage.
        val request = expected.request(path, content, decodedMeta, reviewOnly)
        return (change(PageChange.Save(request)) as PageChanged.Saved).result
    }

    /**
     * Inspects and loads a file for the built-in viewer under the preview limits. Only the private copy the
     * final pass names is kept.
     */
    suspend fun inspectAndRead(path: String, confirmed: Boolean = false): RemoteFileContent {
        val read = reads.incrementAndGet().toULong()
        val viewer = app.viewerFiles
        try {
            return when (val preview = call { it.preview(path, confirmed, read) }) {
                is PagePreview.Confirm ->
                    RemoteFileContent.ConfirmLargePreview(preview.snapshot.remote(), preview.format, preview.soft, preview.text)
                is PagePreview.OversizedText -> RemoteFileContent.OversizedText(preview.snapshot.remote(), preview.hard)
                is PagePreview.OversizedMedia ->
                    RemoteFileContent.OversizedMedia(preview.snapshot.remote(), preview.format, preview.hard)
                is PagePreview.Binary -> RemoteFileContent.Binary(preview.snapshot.remote())
                is PagePreview.Text -> RemoteFileContent.Text(
                    preview.snapshot.remote().copy(size = preview.size), preview.format, TextCodec.decodeText(preview.bytes),
                )
                is PagePreview.Stored -> {
                    val file = checkNotNull(viewer.accept(checkNotNull(root).serial, read, preview.token))
                    val sized = preview.snapshot.remote().copy(size = preview.size)
                    when (preview.format) {
                        PreviewFormat.PDF -> RemoteFileContent.PdfDocument(sized, file)
                        PreviewFormat.SVG -> RemoteFileContent.SvgImage(sized, file)
                        PreviewFormat.BITMAP_IMAGE -> RemoteFileContent.BitmapImage(sized, file)
                        else -> {
                            val charset = TextCodec.detectFileEncoding(file) { false }
                            RemoteFileContent.LargeText(sized, preview.format, file, charset, TextCodec.sampleLineEnding(file, charset))
                        }
                    }
                }
            }
        } finally {
            root?.let { viewer.release(it.serial, read) }
        }
    }

    override fun close() {
        if (closed) return
        closed = true
        val host = app.kernelHost
        host.scope.launch {
            val owned = opening.withLock { root } ?: return@launch
            host.closeOwned(owned)
            app.viewerFiles.close(owned.serial)
        }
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
    is FileException.Local, is FileException.Busy, is FileException.Gone -> IOException(localMessage)
}

/** A link its server cannot resolve for saving still previews, without evidence. */
private fun PageSnapshot.remote(): RemoteFileSnapshot {
    evidence?.let { return it.freeze().snapshot() }
    val attributes = attrs.attributes()
    return RemoteFileSnapshot(
        path, RemotePath.name(path), attributes.size ?: -1, attributes.mtime ?: -1,
        attributes.type == SftpFileType.DIRECTORY, link, attributes.permissionsMask, permissionsOf(attributes, link),
    )
}
