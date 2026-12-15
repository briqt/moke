package com.briqt.moke.terminal.sftp

import android.content.ContentResolver
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import android.system.Os
import com.briqt.moke.core.uniffi.TransferAction
import com.briqt.moke.core.uniffi.TransferEffect
import com.briqt.moke.core.uniffi.TransferInput
import com.briqt.moke.core.uniffi.TransferPlan
import com.briqt.moke.core.uniffi.TransferResult
import com.briqt.moke.core.uniffi.TransferSource
import com.briqt.moke.core.uniffi.TransferStage
import com.briqt.moke.core.uniffi.UploadCheckpoint
import com.briqt.moke.core.uniffi.planTransfer
import java.io.Closeable
import java.io.FileInputStream
import java.io.InputStream
import java.io.OutputStream
import kotlinx.coroutines.CancellationException

internal class UploadPermission(
    val destination: UploadDestination,
    var replacement: SftpAttributes?,
) {
    var source: TransferSource? = null
    var restartTarget: SftpAttributes? = null
    private var proof: UploadCheckpoint? = null
    private var released = false

    fun checkpoint() = synchronized(this) {
        if (released) throw TransferFailure(TransferResult.Cancelled)
        proof ?: UploadCheckpoint().also { proof = it }
    }

    fun release() {
        val old = synchronized(this) {
            released = true
            proof.also { proof = null }
        }
        old?.close()
    }
}

internal fun ContentResolver.uploadSource(uri: Uri): TransferSource {
    val source = TransferSource(uri.toString(), null, null, null, null)
    try {
        query(uri, arrayOf(OpenableColumns.SIZE, DocumentsContract.Document.COLUMN_LAST_MODIFIED), null, null, null)
            ?.use { c ->
                if (c.moveToFirst()) {
                    fun field(name: String) = c.getColumnIndex(name).takeIf { it >= 0 && !c.isNull(it) }
                        ?.let { c.getLong(it).knownLength() }
                    source.size = field(OpenableColumns.SIZE)
                    source.modified = field(DocumentsContract.Document.COLUMN_LAST_MODIFIED)
                }
            }
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        // Some providers support streams but no metadata.
    }
    return source
}

private fun TransferPlan.checked(): TransferPlan = when (action) {
    TransferAction.CONFIRM -> needsConfirmation()
    TransferAction.CHANGED -> throw TransferFailure(TransferResult.Changed)
    TransferAction.UNVERIFIABLE -> throw TransferFailure(TransferResult.Unverifiable)
    else -> this
}

private inline fun <T> checkpointRead(block: () -> T): T = try {
    block()
} catch (e: CancellationException) {
    throw e
} catch (_: Exception) {
    needsConfirmation()
}

private fun ContentResolver.length(uri: Uri): Long? = try {
    openFileDescriptor(uri, "r")?.use { it.statSize.knownLength() }
} catch (e: CancellationException) {
    throw e
} catch (_: Exception) {
    null
}

/** All resources here belong to one attempt on the serial worker. */
internal class TransferIo(
    private val resolver: ContentResolver,
    private val session: SftpSession,
    private val task: TransferTask,
    private val callbacks: TransferManager.AttemptCallbacks,
    private val revalidateRoute: suspend () -> Unit,
) {
    private val path = task.remotePath
    private val client get() = session.transferClient()

    private inline fun <C : Closeable, T> C.owned(block: (C) -> T): T {
        callbacks.attachCloseable(this) { it.close() }
        try {
            if (callbacks.isAborted) throw TransferFailure(TransferResult.Cancelled)
            return block(this)
        } finally {
            if (callbacks.detachCloseable(this)) close()
        }
    }

    private fun stream(plan: TransferPlan) =
        TransferStream(plan.offset, plan.total, callbacks::reportProgress) { callbacks.isAborted }

    private suspend fun beforeWrite() {
        if (callbacks.isAborted) throw TransferFailure(TransferResult.Cancelled)
        revalidateRoute()
        if (callbacks.isAborted) throw TransferFailure(TransferResult.Cancelled)
    }

    private inline fun transfer(io: TransferStream, copy: () -> Unit): Long {
        try {
            copy()
            return io.finish()
        } catch (e: CancellationException) {
            throw e
        } catch (e: TransferFailure) {
            throw e
        } catch (_: Exception) {
            throw io.failure()
        }
    }

    suspend fun upload(permission: UploadPermission, replacement: SftpAttributes?): Long {
        val uri = Uri.parse(task.localUri)
        val source = resolver.uploadSource(uri)
        val saved = permission.source
        if (saved == null && task.done == 0L) permission.source = source
        val remote = session.inspectUpload(path)
        val plan = planTransfer(TransferInput(
            true, task.done, task.total.knownLength(), source, saved, remote != null, remote?.size,
            replacement != null, true,
        )).checked()
        val expected = if (plan.offset == 0L) replacement else remote
        val io = stream(plan)
        callbacks.updateTask { it.copy(total = plan.total ?: -1) }
        return transfer(io) {
            val input: InputStream = if (plan.offset == 0L) {
                checkNotNull(resolver.openInputStream(uri))
            } else checkpointRead {
                ParcelFileDescriptor.AutoCloseInputStream(checkNotNull(resolver.openFileDescriptor(uri, "r")))
            }
            input.owned {
                val sample = if (plan.offset == 0L) byteArrayOf() else checkpointRead {
                    (input as FileInputStream).uploadSample(plan)
                }
                val current = resolver.uploadSource(uri)
                if (source != current) needsConfirmation()
                beforeWrite()
                val batch = permission.checkpoint()
                if (plan.action != TransferAction.VERIFY) io.facts.effect = TransferEffect.UNKNOWN
                val opened = try {
                    client.openUpload(path, expected, plan, sample, batch)
                } catch (e: SftpStatusException) {
                    if (e.statusCode == SftpStatus.NO_SUCH_FILE || plan.offset > 0 && e.statusCode == SftpStatus.PERMISSION_DENIED) {
                        needsConfirmation()
                    }
                    throw e
                }
                opened.use { file ->
                    io.facts.effect = TransferEffect.POSSIBLY_PARTIAL
                    io.upload(input) { offset, bytes -> file.writeBatch(batch, path, offset, bytes) }
                    io.stage = TransferStage.VERIFY
                    io.facts.targetSize = file.fetchAttributes().size
                    io.stage = TransferStage.CLOSE
                    io.facts.effect = TransferEffect.UNKNOWN
                }
            }
            io.stage = TransferStage.VERIFY
            io.facts.effect = TransferEffect.POSSIBLY_PARTIAL
            val finalTarget = client.lstat(path)
            if (finalTarget.type != SftpFileType.REGULAR) throw TransferFailure(TransferResult.Unverifiable)
            val finalSize = finalTarget.size
            if (io.facts.targetSize == null || io.facts.targetSize == io.facts.pos) {
                io.facts.targetSize = finalSize ?: io.facts.targetSize
            }
            val end = resolver.uploadSource(uri)
            if (io.facts.sourceSize == null) io.facts.sourceSize = end.size
            if (source.modified != null && end.modified != null && source.modified != end.modified) {
                throw TransferFailure(TransferResult.Changed)
            }
        }
    }

    suspend fun download(createTarget: (TransferTask) -> Uri): Long {
        val initial = client.stat(path)
        if (initial.mode != null && initial.type != SftpFileType.REGULAR) {
            throw TransferFailure(TransferResult.Unverifiable)
        }
        val file = client.open(path, setOf(SftpOpenMode.READ))
        var stream: TransferStream? = null
        var target: Uri? = null
        try {
            file.use {
                val handle = file.fetchAttributes()
                val owner = if (handle.uid != null && handle.gid != null) handle else initial
                val attrs = handle.copy(
                    size = handle.size ?: initial.size, mtime = handle.mtime ?: initial.mtime,
                    uid = owner.uid, gid = owner.gid, mode = handle.mode ?: initial.mode,
                )
                client.verifyDownload(file, path, initial, 0, byteArrayOf())
                val source = TransferSource(path, attrs.size, attrs.mtime, attrs.uid, attrs.gid)
                val local = task.localUri.takeIf { it.isNotBlank() }?.let(Uri::parse)
                val plan = planTransfer(TransferInput(
                    false, task.done, task.total.knownLength(), source, task.downloadSource(), local != null,
                    local?.let { resolver.length(it) }, false, task.appendSupported,
                )).checked()
                val io = stream(plan)
                stream = io
                if (local == null) {
                    beforeWrite()
                    val created = createTarget(task)
                    target = created
                    callbacks.updateTask {
                        it.copy(localUri = created.toString(), sourceVerified = true,
                            remoteSize = attrs.size ?: -1, remoteMtime = attrs.mtime ?: -1,
                            remoteUid = attrs.uid, remoteGid = attrs.gid, total = plan.total ?: -1)
                    }
                    beforeWrite()
                    client.verifyDownload(file, path, attrs, 0, byteArrayOf())
                    checkNotNull(resolver.openOutputStream(created)).owned { sink -> copyDownload(io, file, sink) }
                } else {
                    target = local
                    val sample = checkpointRead {
                        ParcelFileDescriptor.AutoCloseInputStream(checkNotNull(resolver.openFileDescriptor(local, "r"))).owned {
                            it.channel.downloadSample(plan)
                        }
                    }
                    beforeWrite()
                    if (plan.action == TransferAction.VERIFY) {
                        client.verifyDownload(file, path, attrs, plan.offset, sample)
                        if (resolver.length(local) != plan.offset) needsConfirmation()
                        callbacks.reportProgress(plan.offset)
                        io.download(java.io.ByteArrayOutputStream(), file::read)
                    } else {
                        // "rw" keeps the existing bytes. Require a seekable descriptor and
                        // re-read the tail on that descriptor before any append.
                        val pfd = checkpointRead { checkNotNull(resolver.openFileDescriptor(local, "rw")) }
                        ParcelFileDescriptor.AutoCloseOutputStream(pfd).owned { out ->
                            checkpointRead {
                                val check = ByteArray(sample.size)
                                var read = 0
                                while (read < check.size) {
                                    val n = Os.pread(pfd.fileDescriptor, check, read, check.size - read,
                                        plan.offset - check.size + read)
                                    if (n <= 0) needsConfirmation()
                                    read += n
                                }
                                if (!sample.contentEquals(check) || out.channel.size() != plan.offset) needsConfirmation()
                                out.channel.position(plan.offset)
                                if (out.channel.position() != plan.offset) needsConfirmation()
                            }
                            beforeWrite()
                            client.verifyDownload(file, path, attrs, plan.offset, sample)
                            if (out.channel.size() != plan.offset) needsConfirmation()
                            callbacks.reportProgress(plan.offset)
                            copyDownload(io, file, out)
                        }
                    }
                }
                io.stage = TransferStage.VERIFY
                val end = file.fetchAttributes()
                if (io.facts.sourceSize == null) io.facts.sourceSize = end.size
                val changedTime = attrs.mtime != null && end.mtime != null && attrs.mtime != end.mtime
                val changedOwner = if (attrs.uid != null && attrs.gid != null) {
                    val finalOwner = if (end.uid != null && end.gid != null) end else try {
                        client.stat(path)
                    } catch (e: SftpStatusException) {
                        if (e.statusCode == SftpStatus.NO_SUCH_FILE) throw TransferFailure(TransferResult.Changed)
                        throw e
                    }
                    finalOwner.uid != attrs.uid || finalOwner.gid != attrs.gid
                } else false
                if ((changedTime || changedOwner) && (end.size == null || end.size == io.facts.pos)) {
                    throw TransferFailure(TransferResult.Changed)
                }
                io.stage = TransferStage.CLOSE
            }
            val io = checkNotNull(stream)
            io.facts.targetSize = resolver.length(checkNotNull(target))
            return io.finish()
        } catch (e: CancellationException) {
            throw e
        } catch (e: TransferFailure) {
            throw e
        } catch (e: Exception) {
            throw stream?.failure() ?: e
        }
    }

    private fun copyDownload(io: TransferStream, file: RustSftpFile, sink: OutputStream) {
        io.facts.effect = TransferEffect.POSSIBLY_PARTIAL
        io.download(sink, file::read)
    }
}
