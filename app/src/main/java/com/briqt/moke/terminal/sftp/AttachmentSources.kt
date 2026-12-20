package com.briqt.moke.terminal.sftp

import android.content.Context
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.system.Os
import android.system.OsConstants
import com.briqt.moke.core.uniffi.HostAnswer
import com.briqt.moke.core.uniffi.HostRequest
import com.briqt.moke.core.uniffi.LocalRefusal
import com.briqt.moke.core.uniffi.OpenMode
import com.briqt.moke.terminal.attach.Attachments
import java.io.Closeable
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.Executors
import java.util.concurrent.Semaphore
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/** Only the selected sources of the current batch may be opened. */
internal class AttachmentSources(private val context: Context, private val scope: CoroutineScope) {
    internal val copies = CopyResults()

    fun register(root: ULong, uris: Set<String>) = copies.register(root, uris)

    fun forget(root: ULong) {
        copies.forget(root).forEach { source -> scope.launch(Dispatchers.IO) { runCatching { source.close() } } }
    }

    suspend fun finish(root: ULong, request: HostRequest.FileFinish): HostAnswer =
        copies.finish(root, request.resource, request.ack)

    fun open(root: ULong, id: ULong, request: HostRequest.FileOpen, hand: (AutoCloseable) -> Unit): HostAnswer {
        val uri = Uri.parse(request.uri)
        if (request.mode != OpenMode.READ || !copies.allowed(root, request.uri) || !Attachments.acceptable(context, uri)) {
            return HostAnswer.Refused(LocalRefusal.DENIED)
        }
        return try {
            val asset = context.contentResolver.openAssetFileDescriptor(uri, "r")
                ?: return HostAnswer.Refused(LocalRefusal.UNREADABLE)
            var transferred = false
            try {
                val descriptor = asset.parcelFileDescriptor
                val regular = !descriptor.canDetectErrors() && asset.startOffset == 0L && asset.declaredLength < 0 &&
                    OsConstants.S_ISREG(Os.fstat(descriptor.fileDescriptor).st_mode)
                val fd = if (regular) {
                    descriptor.detachFd().also { transferred = true }
                } else {
                    val pipe = ParcelFileDescriptor.createPipe()
                    val output = ParcelFileDescriptor.AutoCloseOutputStream(pipe[1])
                    try {
                        val input = asset.createInputStream()
                        val accepted = copies.start(root, id, input, output, asset.declaredLength) {
                            if (descriptor.canDetectErrors()) descriptor.checkError()
                        }
                        if (!accepted) return HostAnswer.Refused(LocalRefusal.BUSY)
                        transferred = true
                        pipe[0].detachFd()
                    } finally {
                        if (!transferred) runCatching { output.close() }
                        runCatching { pipe[0].close() }
                    }
                }
                hand(AutoCloseable { PlatformDescriptors.close(fd) })
                HostAnswer.File(id, fd, request.uri, 0uL, regular, regular, !regular, null, null, null)
            } finally {
                if (!transferred) asset.close()
            }
        } catch (_: SecurityException) {
            HostAnswer.Refused(LocalRefusal.DENIED)
        } catch (_: Exception) {
            HostAnswer.Refused(LocalRefusal.UNREADABLE)
        }
    }
}

/** A copy holds one worker until both streams close. Its receipt lives until acknowledgement. */
internal class CopyResults {
    private class Copy(val streams: List<Closeable>, val receipt: Lazy<HostAnswer>? = null) {
        val result = CompletableDeferred<HostAnswer>()
    }
    private class Batch(val allowed: Set<String>) {
        val pending = mutableMapOf<ULong, Copy>()
    }
    private val roots = mutableMapOf<ULong, Batch>()
    private val slots = Semaphore(4)
    private val workers = Executors.newFixedThreadPool(4) { task -> Thread(task, "file-copy").apply { isDaemon = true } }

    @Synchronized fun register(root: ULong, uris: Set<String>) {
        check(root !in roots)
        roots[root] = Batch(uris)
    }

    @Synchronized fun allowed(root: ULong, uri: String) = roots[root]?.allowed?.contains(uri) == true

    // Some bounded provider streams silently clip a write. Reject the
    // overflowing block before it reaches the provider, even if stat is unavailable.
    private fun copyWithinCapacity(input: InputStream, output: OutputStream, capacity: Long) {
        val bytes = ByteArray(DEFAULT_BUFFER_SIZE)
        var remaining = capacity
        while (true) {
            val n = input.read(bytes)
            if (n < 0) return
            check(n > 0 && n <= remaining)
            output.write(bytes, 0, n)
            remaining -= n
        }
    }

    // Keep the provider's close/error channel while the kernel owns a duplicate
    // of the same open file. Finish and drain share one close and one receipt.
    @Synchronized fun retain(root: ULong, id: ULong, provider: Closeable, checkProvider: () -> Unit): Boolean {
        val batch = roots[root] ?: return false
        if (batch.pending.size >= 16 || id in batch.pending) return false
        val receipt = lazy {
            try {
                provider.use { checkProvider() }
                HostAnswer.Done
            } catch (_: SecurityException) {
                HostAnswer.Refused(LocalRefusal.DENIED)
            } catch (_: Exception) {
                HostAnswer.Refused(LocalRefusal.UNREADABLE)
            }
        }
        batch.pending[id] = Copy(listOf(Closeable { receipt.value }), receipt)
        return true
    }

    @Synchronized fun start(
        root: ULong, id: ULong, input: InputStream, output: OutputStream,
        declaredLength: Long = -1L, outputCapacity: Long = -1L, checkSource: () -> Unit = {},
    ): Boolean {
        val batch = roots[root] ?: return false
        if (batch.pending.size >= 16 || id in batch.pending || !slots.tryAcquire()) return false
        val copy = Copy(listOf(output, input))
        batch.pending[id] = copy
        try {
            workers.execute {
                val answer = try {
                    output.use { sink ->
                        input.use {
                            if (outputCapacity >= 0) {
                                copyWithinCapacity(it, sink, outputCapacity)
                            } else {
                                val copied = it.copyTo(sink)
                                check(declaredLength < 0 || copied == declaredLength)
                            }
                            checkSource()
                        }
                    }
                    HostAnswer.Done
                } catch (_: SecurityException) {
                    HostAnswer.Refused(LocalRefusal.DENIED)
                } catch (_: Exception) {
                    HostAnswer.Refused(LocalRefusal.UNREADABLE)
                } finally {
                    slots.release()
                }
                copy.result.complete(answer)
            }
        } catch (failure: Exception) {
            batch.pending.remove(id)
            slots.release()
            throw failure
        }
        return true
    }

    suspend fun finish(root: ULong, id: ULong, ack: Boolean): HostAnswer {
        val entry = synchronized(this) {
            val pending = roots[root]?.pending
            val copy = pending?.get(id)
            if (ack) {
                if (copy?.result?.isCompleted == true) pending.remove(id)
                return HostAnswer.Done
            }
            copy
        } ?: return HostAnswer.Refused(LocalRefusal.OTHER)
        entry.receipt?.let { entry.result.complete(it.value) }
        return entry.result.await()
    }

    /** A cancelled transfer still owns the destination until its copy worker exits. */
    suspend fun drain(root: ULong, pipesOnly: Boolean = false) = kotlinx.coroutines.coroutineScope {
        val pending = synchronized(this@CopyResults) {
            roots[root]?.pending?.values.orEmpty().filter { !pipesOnly || it.receipt == null }
        }
        for (copy in pending) {
            if (!copy.result.isCompleted) {
                val receipt = copy.receipt
                if (receipt != null) {
                    launch(Dispatchers.IO) { copy.result.complete(receipt.value) }
                } else {
                    for (stream in copy.streams) launch(Dispatchers.IO) { runCatching { stream.close() } }
                }
            }
        }
        for (copy in pending) copy.result.await()
    }

    @Synchronized fun forget(root: ULong): List<Closeable> = roots.remove(root)?.pending?.values.orEmpty()
        .filter { it.result.complete(HostAnswer.Refused(LocalRefusal.OTHER)) }
        .flatMap { it.streams }
}
