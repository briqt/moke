package com.briqt.moke.terminal.sftp

import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import com.briqt.moke.MokeApplication
import com.briqt.moke.core.uniffi.UniffiLib
import com.briqt.moke.core.uniffi.uniffiCallbackInterfaceSshHooks
import com.briqt.moke.data.Host
import com.briqt.moke.data.summary
import com.briqt.moke.terminal.KnownHosts
import com.briqt.moke.terminal.withTrustedHostKey
import com.briqt.moke.ui.PreviewTestStorage
import java.io.File
import java.security.MessageDigest
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Optional round trip through the host bindings and a disposable server. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = MokeApplication::class, shadows = [PreviewTestStorage::class])
class SftpTransferIntegrationTest {
    @org.junit.After fun closeKernel() = com.briqt.moke.ui.finishTerminalApplication()

    @Test fun staleReplacementRequiresFreshApprovalAndBothDirectionsPreserveBytes(): Unit = runBlocking(Dispatchers.IO) {
        val server = System.getenv("MOKE_SSH_IT")
        assumeTrue(server != null)
        uniffiCallbackInterfaceSshHooks.register(UniffiLib)
        val app = ApplicationProvider.getApplicationContext<MokeApplication>()
        val host = Host(
            host = server!!.substringBeforeLast(':').removeSurrounding("[", "]"),
            port = server.substringAfterLast(':').toInt(),
            username = checkNotNull(System.getenv("MOKE_SSH_IT_USER")),
            password = checkNotNull(System.getenv("MOKE_SSH_IT_PASS")),
        )
        assertTrue(app.kernelStores.updateHosts { listOf(host) })
        val name = "transfer-${UUID.randomUUID()}"
        val source = File(app.cacheDir, name)
        val sink = File(app.cacheDir, "$name-out")
        val queue = app.transfers
        try {
            withTrustedHostKey(KnownHosts.idOf(host.host, host.port)) {
                source.writeBytes(ByteArray(524_305) { (it % 251).toByte() })
                SftpSession(host.summary(), null, app).use { peer ->
                    val dir = peer.homePath()
                    val path = peer.createEmptyFile(dir, name).path
                    try {
                        val stale = checkNotNull(peer.inspectUpload(path))
                        checkNotNull(peer.transferClient().open(path, setOf(SftpOpenMode.WRITE))).use {
                            it.write(0, byteArrayOf(1))
                        }
                        assertEquals(EnqueueResult.Added, queue.enqueueUpload(
                            host.summary(), listOf(Uri.fromFile(source)), dir, listOf(name),
                            UploadDestination.from(host.summary(), null, null), mapOf(name to stale),
                        ))
                        suspend fun settled() = withTimeout(10_000) {
                            queue.tasks.first { rows -> rows.any { it.name == name && !it.active } }.single { it.name == name }
                        }
                        val conflict = settled()
                        assertEquals(conflict.error, TransferState.FAILED, conflict.state)
                        val ticket = checkNotNull(conflict.restartId) { conflict.error }
                        queue.retry(conflict.id, ticket + 1)
                        assertEquals(conflict, settled())
                        assertEquals(1L, peer.inspectUpload(path)?.size)
                        queue.retry(conflict.id, ticket)
                        val done = settled()
                        assertEquals(done.error, TransferState.DONE, done.state)
                        assertEquals(source.length(), done.done)
                        val download = done.copy(direction = TransferDirection.DOWNLOAD, done = 0, localUri = "")
                        val callbacks = object : TransferManager.AttemptCallbacks {
                            override val isAborted = false
                            override fun updateTask(transform: (TransferTask) -> TransferTask) {}
                            override fun reportProgress(done: Long) {}
                            override fun currentTask() = download
                            override fun attachCloseable(resource: AutoCloseable, abortAsync: (AutoCloseable) -> Unit) {}
                            override fun detachCloseable(resource: AutoCloseable) = true
                        }
                        val io = TransferIo(app.contentResolver, peer, download, callbacks) {}
                        assertEquals(source.length(), io.download { Uri.fromFile(sink) })
                        val digest = MessageDigest.getInstance("SHA-256")
                        assertArrayEquals(digest.digest(source.readBytes()), digest.digest(sink.readBytes()))
                        queue.remove(done.id)
                    } finally {
                        peer.deleteEntry(path, isDir = false, isLink = false)
                    }
                }
            }
        } finally {
            source.delete()
            sink.delete()
        }
    }
}
