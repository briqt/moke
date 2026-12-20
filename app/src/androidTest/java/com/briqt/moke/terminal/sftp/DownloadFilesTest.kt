package com.briqt.moke.terminal.sftp

import android.net.Uri
import android.os.ParcelFileDescriptor
import android.system.Os
import android.system.OsConstants
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.briqt.moke.core.uniffi.HostAnswer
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
    fun reopensPartialDownloadForSamplingAndAppending(): Unit = runBlocking {
        val copies = CopyResults()
        val root = 1uL
        val files = DownloadFiles(resolver, copies, root)
        val prefix = ByteArray(4096) { (it % 251).toByte() }
        val tail = byteArrayOf(9, 8, 7)
        download("download-${UUID.randomUUID()}.log") { uri ->
            copies.register(root, setOf(uri.toString()))
            try {
                suspend fun write(id: ULong, append: Boolean, bytes: ByteArray): Boolean {
                    val answer = files.output(uri, id, append) {}
                    check(answer is HostAnswer.File) { "Open refused (append=$append) $answer" }
                    ParcelFileDescriptor.adoptFd(answer.fd).use { descriptor ->
                        val fd = descriptor.fileDescriptor
                        if (append) {
                            assertEquals(prefix.size.toLong(), descriptor.statSize)
                            val sample = ByteArray(prefix.size)
                            assertEquals(sample.size, Os.pread(fd, sample, 0, sample.size, 0L))
                            assertArrayEquals(prefix, sample)
                            assertEquals(prefix.size.toLong(), Os.lseek(fd, prefix.size.toLong(), OsConstants.SEEK_SET))
                        }
                        assertEquals(bytes.size, Os.write(fd, bytes, 0, bytes.size))
                        if (answer.syncable) Os.fsync(fd)
                    }
                    // An interrupted attempt drains without receiving a normal finish request.
                    if (!append && answer.seekable) withTimeout(5_000) { copies.drain(root) }
                    if (answer.adapted) withTimeout(5_000) {
                        assertEquals(HostAnswer.Done, copies.finish(root, id, false))
                        assertEquals(HostAnswer.Done, copies.finish(root, id, true))
                    }
                    return answer.seekable
                }
                val seekable = write(1u, false, prefix)
                assertEquals(prefix.size.toLong(), files.length(uri))
                if (!seekable) {
                    resolver.openAssetFileDescriptor(uri, "rw")!!.use {
                        val fd = it.parcelFileDescriptor
                        fail("Not seekable. Regular=${OsConstants.S_ISREG(Os.fstat(fd.fileDescriptor).st_mode)}, " +
                            "offset=${it.startOffset}, length=${it.declaredLength}, errors=${fd.canDetectErrors()}")
                    }
                }
                assertTrue(write(2u, true, tail))
                assertEquals((prefix.size + tail.size).toLong(), files.length(uri))
                assertArrayEquals(prefix + tail, resolver.openInputStream(uri)!!.use { it.readBytes() })
            } finally {
                copies.forget(root).forEach { it.close() }
            }
        }
    }
}
