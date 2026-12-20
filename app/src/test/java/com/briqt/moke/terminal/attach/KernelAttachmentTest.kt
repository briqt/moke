package com.briqt.moke.terminal.attach

import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import com.briqt.moke.MokeApplication
import com.briqt.moke.core.uniffi.AttachSource
import com.briqt.moke.core.uniffi.HostAnswer
import com.briqt.moke.core.uniffi.HostRequest
import com.briqt.moke.core.uniffi.HostWork
import com.briqt.moke.data.Host
import com.briqt.moke.data.Route
import com.briqt.moke.data.summary
import com.briqt.moke.terminal.FileRequests
import com.briqt.moke.terminal.HostKeyPrompt
import com.briqt.moke.terminal.sftp.KernelFiles
import com.briqt.moke.terminal.sftp.RemoteFileContent
import com.briqt.moke.ui.PreviewTestStorage
import com.briqt.moke.ui.finishTerminalApplication
import com.sun.jna.NativeLibrary
import java.io.File
import java.util.UUID
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Assume.assumeNotNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = MokeApplication::class, shadows = [PreviewTestStorage::class])
class KernelAttachmentTest {
    private val app = ApplicationProvider.getApplicationContext<MokeApplication>()

    private fun host(): Host {
        val server = System.getenv("MOKE_SSH_IT")
        assumeNotNull(server)
        return Host(host = server!!.substringBeforeLast(':'), port = server.substringAfterLast(':').toInt(),
            username = checkNotNull(System.getenv("MOKE_SSH_IT_USER")), password = checkNotNull(System.getenv("MOKE_SSH_IT_PASS")))
    }

    /** Only replace the device provider. Hand the real kernel a newly owned descriptor. */
    private class Source(val file: File) : FileRequests {
        override suspend fun answer(source: ULong, resource: ULong, job: HostWork, hand: (AutoCloseable) -> Unit): HostAnswer {
            val request = job.request as HostRequest.FileOpen
            check(request.uri == file.path)
            val lib = NativeLibrary.getProcess()
            val fd = lib.getFunction("open").invokeInt(arrayOf(file.path, 0))
            check(fd >= 0)
            hand(AutoCloseable { lib.getFunction("close").invokeInt(arrayOf(fd)) })
            return HostAnswer.File(resource, fd, file.path, 0u, true, true, false, null, null)
        }
    }

    @Test(timeout = 90_000)
    fun attachmentBatchUploadsThroughTheKernel(): Unit = runBlocking {
        val host = host()
        assertTrue(app.hostStore.save(listOf(host)))
        val old = app.kernelHost.fileRequests
        val trust = HostKeyPrompt.autoTrust
        val file = File.createTempFile("source", ".txt", app.cacheDir)
        try {
            file.writeText("one batch")
            app.kernelHost.fileRequests = Source(file)
            HostKeyPrompt.autoTrust = true
            val route = Route.Ok(host.summary(), null, null)
            val source = AttachSource(file.path, "${UUID.randomUUID()}.txt", "text/plain", "file")
            withTimeout(30_000) {
                val result = uploadAttachments(app, route, 0, null, listOf(source, source)) {}
                assertFalse(result.inserted)
                assertEquals(2, result.paths.distinct().size)
                KernelFiles(host.summary(), null, app).use { reader ->
                    for (path in result.paths) {
                        assertTrue(path.startsWith(result.directory + "/"))
                        val content = reader.inspectAndRead(path) as RemoteFileContent.Text
                        assertEquals("one batch", content.decoded.text)
                        reader.deleteEntry(path, isDir = false, isLink = false)
                    }
                }
            }
        } finally {
            file.delete()
            HostKeyPrompt.autoTrust = trust
            app.kernelHost.fileRequests = old
            finishTerminalApplication()
        }
    }
}
