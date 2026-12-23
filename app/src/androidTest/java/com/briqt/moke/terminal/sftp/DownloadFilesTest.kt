package com.briqt.moke.terminal.sftp

import android.content.res.AssetFileDescriptor
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import android.system.Os
import android.system.OsConstants
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.briqt.moke.core.uniffi.HostAnswer
import com.briqt.moke.core.uniffi.LocalRefusal
import java.io.File
import java.io.IOException
import java.util.UUID
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class DownloadFilesTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val resolver = context.contentResolver
    private val documents = TransferDocuments(resolver, TransferMessages(context)) { error("Unexpected tree") }

    private inline fun download(name: String, check: (Uri) -> Unit) {
        val uri = documents.createTarget(name, null).uri
        try {
            check(uri)
        } finally {
            resolver.delete(uri, null, null)
        }
    }

    @Test(timeout = 30_000)
    fun preservesDownloadNames() {
        for (suffix in listOf(".log", "", ".archive.tar.gz")) {
            val name = "download-${UUID.randomUUID()}$suffix"
            download(name) { assertEquals(name, documents.queryNameSize(it).first) }
        }
    }

    @Test(timeout = 30_000)
    fun discardsOnlyEntriesItInsertedIntoSystemDownloads() {
        download("download-${UUID.randomUUID()}.log") { uri ->
            // The queue recognizes a file it may delete by this prefix.
            assertTrue(uri.toString().startsWith(TransferDocuments.systemDownloads()))
            // The provider renames the second of two equal names, and a deletion must name the right one.
            val name = documents.displayName(uri)!!
            download(name) { second ->
                assertNotEquals(name, documents.displayName(second))
                checkNotNull(resolver.openOutputStream(second)).use { it.write(ByteArray(3)) }
                assertEquals(3uL, (documents.measure(second.toString()) as HostAnswer.Stat).length)
            }
            // A file that is not as expected stays.
            val now = documents.measure(uri.toString()) as HostAnswer.Stat
            val changed = checkNotNull(now.modified)
            assertEquals(0uL, now.length)
            assertEquals(now, documents.discard(uri.toString(), 1u, changed) { true })
            assertEquals(now, documents.discard(uri.toString(), 0u, changed - 1) { true })
            assertEquals(HostAnswer.Failed, documents.discard(uri.toString(), 0u, changed) { false })
            assertEquals(HostAnswer.Done, documents.discard(uri.toString(), 0u, changed) { true })
            assertEquals(HostAnswer.Refused(LocalRefusal.MISSING), documents.measure(uri.toString()))
            assertNull(documents.displayName(uri))
            assertEquals(0, resolver.query(uri, arrayOf(MediaStore.MediaColumns._ID), null, null, null)?.use { it.count } ?: 0)
            assertEquals(HostAnswer.Refused(LocalRefusal.MISSING), documents.discard(uri.toString(), 0u, changed) { true })
        }
        val other = "content://com.android.externalstorage.documents/document/primary%3ADownload%2Fitem"
        assertEquals(HostAnswer.Refused(LocalRefusal.DENIED), documents.discard(other, 0u, 0) { true })
    }

    @Test(timeout = 30_000)
    fun reopensPartialDownloadForSamplingAndAppending(): Unit = runBlocking {
        val copies = CopyResults()
        val prefix = ByteArray(4096) { (it % 251).toByte() }
        val tail = byteArrayOf(9, 8, 7)
        download("download-${UUID.randomUUID()}.log") { uri ->
            suspend fun write(root: ULong, append: Boolean, bytes: ByteArray) {
                var monitored = false
                val files = DownloadFiles(resolver, copies, root) { target, mode ->
                    resolver.openAssetFileDescriptor(target, mode)?.also {
                        monitored = it.parcelFileDescriptor.canDetectErrors()
                    }
                }
                val id = 1uL
                copies.register(root, setOf(uri.toString()))
                var left = 0L
                try {
                    if (append) assertEquals(prefix.size.toLong(), files.length(uri))
                    val answer = files.output(uri, id, append) {}
                    check(answer is HostAnswer.File) { "Open refused (append=$append) $answer" }
                    ParcelFileDescriptor.adoptFd(answer.fd).use { descriptor ->
                        assertTrue(answer.seekable)
                        assertTrue(answer.syncable)
                        if (monitored) assertTrue(answer.adapted)
                        val fd = descriptor.fileDescriptor
                        if (append) {
                            assertEquals(prefix.size.toLong(), descriptor.statSize)
                            val sample = ByteArray(prefix.size)
                            assertEquals(sample.size, Os.pread(fd, sample, 0, sample.size, 0L))
                            assertArrayEquals(prefix, sample)
                            assertEquals(prefix.size.toLong(), Os.lseek(fd, prefix.size.toLong(), OsConstants.SEEK_SET))
                        }
                        assertEquals(bytes.size, Os.write(fd, bytes, 0, bytes.size))
                        left = Os.fstat(fd).st_mtim.run { tv_sec * 1_000_000_000 + tv_nsec }
                        Os.fsync(fd)
                        if (!append) withTimeout(5_000) { copies.drain(root, pipesOnly = true) }
                    }
                    withTimeout(5_000) {
                        if (!append) copies.drain(root)
                        if (answer.adapted) {
                            assertEquals(HostAnswer.Done, copies.finish(root, id, false))
                            assertEquals(HostAnswer.Done, copies.finish(root, id, true))
                        }
                    }
                    val expected = if (append) prefix.size + tail.size else prefix.size
                    assertEquals(expected.toLong(), files.length(uri))
                    // The writer knows its file by the last write. Closing it, or the provider, must not change that.
                    assertEquals(HostAnswer.Stat(null, left, expected.toULong()), documents.measure(uri.toString()))
                } finally {
                    copies.forget(root).forEach { it.close() }
                }
            }
            write(1u, false, prefix)
            write(2u, true, tail)
            assertArrayEquals(prefix + tail, resolver.openInputStream(uri)!!.use { it.readBytes() })
        }
    }

    @Test(timeout = 15_000)
    fun aMonitoredDownloadReportsProviderCloseFailure(): Unit = runBlocking {
        val root = 1uL
        val copies = CopyResults()
        download("download-${UUID.randomUUID()}.log") { uri ->
            val files = DownloadFiles(resolver, copies, root) { _, mode ->
                val asset = checkNotNull(resolver.openAssetFileDescriptor(uri, mode))
                // Exercise the error path even on systems that omit close notifications.
                val descriptor = asset.parcelFileDescriptor
                val monitored = if (descriptor.canDetectErrors()) descriptor else
                    ParcelFileDescriptor.wrap(descriptor, Handler(Looper.getMainLooper())) {}
                object : AssetFileDescriptor(monitored, asset.startOffset, asset.declaredLength) {
                    override fun close() {
                        super.close()
                        throw IOException("Close failed")
                    }
                }
            }
            copies.register(root, setOf(uri.toString()))
            try {
                for ((id, target) in listOf(uri, documentOf("com.android.externalstorage.documents")).withIndex()) {
                    val answer = files.output(target, id.toULong(), append = false) {}
                    check(answer is HostAnswer.File)
                    ParcelFileDescriptor.adoptFd(answer.fd).use {
                        assertTrue(answer.seekable)
                        assertTrue(answer.syncable)
                        assertTrue(answer.adapted)
                    }
                    withTimeout(5_000) {
                        assertEquals(HostAnswer.Refused(LocalRefusal.UNREADABLE), copies.finish(root, id.toULong(), false))
                        assertEquals(HostAnswer.Done, copies.finish(root, id.toULong(), true))
                    }
                }
            } finally {
                copies.forget(root).forEach { it.close() }
            }
        }
    }

    @Test(timeout = 15_000)
    fun onlyFoldersOnThisDeviceContinueAMonitoredFile(): Unit = runBlocking {
        val copies = CopyResults()
        for ((root, authority) in listOf("com.android.externalstorage.documents", "com.example.documents").withIndex()) {
            val local = root == 0
            val file = File.createTempFile("download", null, context.cacheDir)
            try {
                val target = documentOf(authority)
                val files = DownloadFiles(resolver, copies, root.toULong()) { _, mode ->
                    val flags = ParcelFileDescriptor.parseMode(mode)
                    AssetFileDescriptor(ParcelFileDescriptor.open(file, flags, Handler(Looper.getMainLooper())) {}, 0, -1)
                }
                copies.register(root.toULong(), setOf(target.toString()))
                try {
                    val created = files.output(target, 1u, append = false) {}
                    check(created is HostAnswer.File)
                    ParcelFileDescriptor.adoptFd(created.fd).use {
                        assertTrue(created.adapted)
                        assertEquals(local, created.seekable)
                        assertEquals(local, created.syncable)
                        assertEquals(4, Os.write(it.fileDescriptor, "data".toByteArray(), 0, 4))
                    }
                    withTimeout(5_000) { assertEquals(HostAnswer.Done, copies.finish(root.toULong(), 1u, false)) }
                    val reopened = files.output(target, 2u, append = true) {}
                    if (local) {
                        check(reopened is HostAnswer.File)
                        ParcelFileDescriptor.adoptFd(reopened.fd).use {
                            assertTrue(reopened.seekable && reopened.syncable)
                            assertEquals(4L, Os.lseek(it.fileDescriptor, 0, OsConstants.SEEK_END))
                            assertEquals(1, Os.write(it.fileDescriptor, "+".toByteArray(), 0, 1))
                        }
                        withTimeout(5_000) { assertEquals(HostAnswer.Done, copies.finish(root.toULong(), 2u, false)) }
                        assertEquals("data+", file.readText())
                    } else {
                        assertEquals(HostAnswer.Refused(LocalRefusal.UNREADABLE), reopened)
                        assertEquals("data", file.readText())
                    }
                } finally {
                    copies.forget(root.toULong()).forEach { it.close() }
                }
            } finally {
                file.delete()
            }
        }
    }

    private fun documentOf(authority: String): Uri = Uri.parse("content://$authority/tree/a/document/a%2Fitem")
}
