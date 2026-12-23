package com.briqt.moke.terminal.sftp

import android.content.ContentResolver
import android.content.res.AssetFileDescriptor
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import android.system.Os
import android.system.OsConstants
import com.briqt.moke.MokeApplication
import com.briqt.moke.core.uniffi.*
import com.briqt.moke.terminal.FileRequests
import com.briqt.moke.terminal.attach.Attachments
import java.io.FileNotFoundException
import kotlinx.coroutines.CompletableDeferred

/** One attempt can use only the selected source or its own download document. */
internal class TransferFiles(
    private val app: MokeApplication,
    private val attempt: TransferCall.Attempt,
    private val root: OperationId,
    private val documents: TransferDocuments,
    private val adapter: FileRequests? = null,
) : FileRequests {
    val upload get() = attempt.upload
    private val sources = app.attachmentSources
    private val downloads = DownloadFiles(app.contentResolver, sources.copies, root.serial)
    private val idle = CompletableDeferred<Unit>()
    private var active = 0
    private var sealed = false
    @Volatile private var uri = attempt.uri

    init { sources.register(root.serial, setOf(uri)) }

    /** Seal before checking for outstanding opens so a late provider cannot start another copy. */
    suspend fun drain(pipesOnly: Boolean) {
        synchronized(this) {
            sealed = true
            if (active == 0) idle.complete(Unit)
        }
        idle.await()
        sources.copies.drain(root.serial, pipesOnly)
    }

    fun forget() = sources.forget(root.serial)

    override suspend fun answer(source: ULong, resource: ULong, job: HostWork, hand: (AutoCloseable) -> Unit): HostAnswer {
        val request = job.request
        if (source != root.serial) return denied()
        if (request is HostRequest.FileFinish) return sources.finish(source, request)
        synchronized(this) {
            if (sealed) return denied()
            active++
        }
        return try {
            if (app.kernelHost.start().filesLookup(root) != Phase.OPEN) return denied()
            val selected = Uri.parse(uri)
            when (request) {
                is HostRequest.FileStat -> if (request.uri != uri || !Attachments.acceptable(app, selected)) return denied()
                is HostRequest.FileOpen -> if (request.uri != uri || !Attachments.acceptable(app, selected) ||
                    attempt.upload && request.mode != OpenMode.READ) return denied()
                is HostRequest.FileCreate -> {
                    val kind = request.kind as? CreateKind.Download ?: return denied()
                    if (attempt.upload || uri.isNotEmpty() || kind.name != attempt.name || kind.tree.orEmpty() != attempt.tree ||
                        request.read != attempt.attempt) return denied()
                }
                else -> return denied()
            }
            val answer = adapter?.answer(source, resource, job, hand) ?: when (request) {
                is HostRequest.FileStat -> {
                    if (attempt.upload) {
                        val info = app.contentResolver.uploadSource(selected)
                        HostAnswer.Stat(info.size?.toULong(), info.modified, null)
                    } else {
                        val size = downloads.length(selected)
                        HostAnswer.Stat(null, null, size?.toULong())
                    }
                }
                is HostRequest.FileOpen -> if (request.mode == OpenMode.READ) sources.open(source, resource, request, hand)
                    else downloads.output(selected, resource, append = true, hand = hand)
                is HostRequest.FileCreate -> {
                    val target = documents.createTarget(attempt.name, attempt.tree.ifEmpty { null })
                    if (!Attachments.acceptable(app, target.uri)) return denied()
                    downloads.output(target.uri, resource, append = false, target.tree, hand)
                }
                else -> return denied()
            }
            if (request is HostRequest.FileCreate && answer is HostAnswer.File) uri = answer.uri
            answer
        } catch (_: SecurityException) {
            denied()
        } catch (_: FileNotFoundException) {
            HostAnswer.Refused(LocalRefusal.MISSING)
        } catch (_: Exception) {
            HostAnswer.Refused(LocalRefusal.UNREADABLE)
        } finally {
            synchronized(this) {
                active--
                if (sealed && active == 0) idle.complete(Unit)
            }
        }
    }

    private fun denied() = HostAnswer.Refused(LocalRefusal.DENIED)
}

internal class DownloadFiles(
    private val resolver: ContentResolver,
    private val copies: CopyResults,
    private val root: ULong,
    private val openAsset: (Uri, String) -> AssetFileDescriptor? = resolver::openAssetFileDescriptor,
) {
    fun length(uri: Uri) = resolver.openFileDescriptor(uri, "r")?.use { it.statSize.knownLength() }

    fun output(
        target: Uri, id: ULong, append: Boolean, actualTree: String? = null, hand: (AutoCloseable) -> Unit,
    ): HostAnswer {
        val asset = openAsset(target, if (append) "rw" else "w")
            ?: return HostAnswer.Refused(LocalRefusal.UNREADABLE)
        var transferred = false
        try {
            val descriptor = asset.parcelFileDescriptor
            val monitored = descriptor.canDetectErrors()
            val regular = (!monitored || target.authority in LOCAL_PROVIDERS) &&
                asset.startOffset == 0L && asset.declaredLength < 0 &&
                OsConstants.S_ISREG(Os.fstat(descriptor.fileDescriptor).st_mode)
            val fd = if (regular && monitored) {
                // Detaching the provider's own descriptor would discard its close notification.
                ParcelFileDescriptor.dup(descriptor.fileDescriptor).use { duplicate ->
                    if (!copies.retain(root, id, asset) { descriptor.checkError() }) {
                        return HostAnswer.Refused(LocalRefusal.BUSY)
                    }
                    transferred = true
                    duplicate.detachFd()
                }
            } else if (regular) {
                descriptor.detachFd().also { transferred = true }
            } else {
                if (append) return HostAnswer.Refused(LocalRefusal.UNREADABLE)
                val pipe = ParcelFileDescriptor.createPipe()
                val input = ParcelFileDescriptor.AutoCloseInputStream(pipe[0])
                try {
                    val output = asset.createOutputStream()
                    if (!copies.start(root, id, input, output, outputCapacity = asset.declaredLength) {
                            if (descriptor.canDetectErrors()) descriptor.checkError()
                        }) return HostAnswer.Refused(LocalRefusal.BUSY)
                    transferred = true
                    pipe[1].detachFd()
                } finally {
                    if (!transferred) runCatching { input.close() }
                    runCatching { pipe[1].close() }
                }
            }
            hand(AutoCloseable { PlatformDescriptors.close(fd) })
            return HostAnswer.File(id, fd, target.toString(), 0u, regular, regular, monitored || !regular, actualTree, null, null)
        } finally {
            if (!transferred) asset.close()
        }
    }

    private companion object {
        /** System downloads and folders on this device: they monitor the file itself, not a stand-in for it. */
        val LOCAL_PROVIDERS = setOf(MediaStore.AUTHORITY, "com.android.externalstorage.documents")
    }
}
