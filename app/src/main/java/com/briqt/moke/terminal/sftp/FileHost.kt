package com.briqt.moke.terminal.sftp

import android.os.ParcelFileDescriptor
import com.briqt.moke.core.uniffi.HostAnswer
import com.briqt.moke.core.uniffi.HostRequest
import com.briqt.moke.core.uniffi.HostWork
import com.briqt.moke.core.uniffi.LocalRefusal
import com.briqt.moke.terminal.FileRequests
import java.io.File
import java.io.IOException

/** Opens the descriptors the host hands over, and closes those the kernel never took. */
internal interface Descriptors {
    /** A new descriptor writing [file] from its start, owned by the caller. */
    fun create(file: File): Int
    fun close(fd: Int)
}

internal object PlatformDescriptors : Descriptors {
    override fun create(file: File): Int = ParcelFileDescriptor.open(
        file,
        ParcelFileDescriptor.MODE_WRITE_ONLY or ParcelFileDescriptor.MODE_CREATE or ParcelFileDescriptor.MODE_TRUNCATE,
    ).detachFd()

    override fun close(fd: Int) = ParcelFileDescriptor.adoptFd(fd).close()
}

/**
 * Answers the file requests of file owners whose roots are still live. It creates the private copies of their
 * reads; it also opens the sources of attachment batches.
 */
internal class FileHost(
    private val viewer: ViewerFiles,
    private val live: suspend (ULong) -> Boolean,
    private val descriptors: Descriptors = PlatformDescriptors,
    private val sources: AttachmentSources? = null,
) : FileRequests {
    override suspend fun answer(source: ULong, resource: ULong, job: HostWork, hand: (AutoCloseable) -> Unit): HostAnswer {
        val request = job.request
        if (request is HostRequest.FileFinish) return sources?.finish(source, request) ?: refused(LocalRefusal.OTHER)
        if (!live(source)) return refused(LocalRefusal.OTHER)
        if (request is HostRequest.FileOpen) {
            return sources?.open(source, resource, request, hand) ?: refused(LocalRefusal.OTHER)
        }
        if (request !is HostRequest.FileCreate) return refused(LocalRefusal.OTHER)
        val (token, file) = viewer.create(source, request.read, request.kind) ?: return refused(LocalRefusal.OTHER)
        val fd = try {
            descriptors.create(file)
        } catch (_: SecurityException) {
            return refused(LocalRefusal.DENIED)
        } catch (_: IOException) {
            return refused(LocalRefusal.OTHER)
        }
        // A read released while this copy was being opened no longer names it, and never will.
        if (!viewer.holds(source, request.read, token)) {
            descriptors.close(fd)
            viewer.discard(file)
            return refused(LocalRefusal.OTHER)
        }
        // The last step: from here the host closes it unless the kernel takes it over.
        hand(AutoCloseable { descriptors.close(fd) })
        return HostAnswer.File(
            resource = resource,
            fd = fd,
            uri = file.toURI().toString(),
            token = token,
            seekable = true,
            syncable = true,
            adapted = false,
            actualTree = null,
            size = null,
            modified = null,
        )
    }

    private fun refused(reason: LocalRefusal) = HostAnswer.Refused(reason)
}
