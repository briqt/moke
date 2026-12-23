package com.briqt.moke.terminal.sftp

import com.briqt.moke.data.StoreResult.Saved
import android.content.pm.ProviderInfo
import android.net.Uri
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.test.core.app.ApplicationProvider
import com.briqt.moke.MokeApplication
import com.briqt.moke.core.uniffi.*
import com.briqt.moke.data.Host
import com.briqt.moke.data.summary
import com.briqt.moke.terminal.FileRequests
import com.briqt.moke.terminal.KnownHosts
import com.briqt.moke.terminal.withTrustedHostKey
import com.briqt.moke.ui.PreviewTestStorage
import com.sun.jna.NativeLibrary
import java.io.File
import java.security.MessageDigest
import java.util.UUID
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import org.junit.Assert.*
import org.junit.Assume.assumeNotNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** A provider backed by real descriptors. The queue, host reader and network are the application's. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = MokeApplication::class, shadows = [PreviewTestStorage::class])
class SftpTransferIntegrationTest {
    @org.junit.After fun closeKernel() = com.briqt.moke.ui.finishTerminalApplication()

    private class Provider(val dir: File) : FileRequests {
        val pending = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val input = dir.resolve("input")
        val output = dir.resolve("output")
        val original = dir.resolve("original")
        val upload = "content://documents/input"
        val download = "content://documents/output"
        var swap = false
        var hold = false
        override suspend fun answer(source: ULong, resource: ULong, job: HostWork, hand: (AutoCloseable) -> Unit): HostAnswer {
            val request = job.request
            val uri = when (request) {
                is HostRequest.FileStat -> request.uri
                is HostRequest.FileOpen -> request.uri
                is HostRequest.FileCreate -> download
                else -> error("unexpected provider call")
            }
            val file = when (uri) {
                upload -> input
                download -> output
                else -> error("unexpected document")
            }
            if (request is HostRequest.FileStat) {
                return HostAnswer.Stat(file.length().toULong(), 9, file.length().toULong())
            }
            if (request is HostRequest.FileCreate) check(output.createNewFile())
            val writable = request is HostRequest.FileCreate || (request as HostRequest.FileOpen).mode == OpenMode.READ_WRITE
            val swapping = swap && writable
            if (hold) {
                hold = false
                pending.complete(Unit)
                withTimeout(15_000) { release.await() }
            }
            val lib = NativeLibrary.getProcess()
            val fd = lib.getFunction("open").invokeInt(arrayOf<Any>(file.path, if (writable) 2 else 0))
            check(fd >= 0)
            hand(AutoCloseable { lib.getFunction("close").invokeInt(arrayOf(fd)) })
            if (swapping) {
                swap = false
                check(output.renameTo(original))
                output.writeText("different")
            }
            val actualTree = if (request is HostRequest.FileCreate) "" else null
            return HostAnswer.File(resource, fd, uri, 0u, true, true, false, actualTree, null, null)
        }
    }

    @Test(timeout = 120_000)
    fun kernelTransferNeedsFreshApprovalAndResumesThroughTheSameDescriptor(): Unit = runBlocking(Dispatchers.IO) {
        val server = System.getenv("MOKE_SSH_IT")
        assumeNotNull(server)
        val app = ApplicationProvider.getApplicationContext<MokeApplication>()
        val host = Host(
            host = server!!.substringBeforeLast(':').removeSurrounding("[", "]"),
            port = server.substringAfterLast(':').toInt(),
            username = checkNotNull(System.getenv("MOKE_SSH_IT_USER")),
            password = checkNotNull(System.getenv("MOKE_SSH_IT_PASS")),
        )
        assertTrue(app.kernelStores.putHost(host, false) is Saved)
        val name = "transfer-${UUID.randomUUID()}"
        val provider = Provider(File(app.cacheDir, name).apply { check(mkdir()) })
        shadowOf(app.packageManager).addOrUpdateProvider(ProviderInfo().apply {
            authority = "documents"
            packageName = "documents"
            this.name = "documents.Provider"
        })
        val job = SupervisorJob()
        val file = provider.dir.resolve("queue.preferences_pb")
        val data = PreferenceDataStoreFactory.create(scope = CoroutineScope(job + Dispatchers.IO)) { file }
        val previous = app.kernelHost.storeRequests
        app.kernelHost.storeRequests = app.transferFixture(data, file)
        var queue = KernelTransfers(app, {}, provider)
        val target = UploadDestination.from(host.summary(), null, null)
        val digest = MessageDigest.getInstance("SHA-256")
        suspend fun settled(id: String) = withTimeout(20_000) {
            queue.tasks.first { list -> list.any { it.id == id && !it.active } }.single { it.id == id }
        }
        try {
            withTrustedHostKey(KnownHosts.idOf(host.host, host.port)) {
                provider.input.writeBytes(ByteArray(524_305) { (it % 251).toByte() })
                KernelFiles(host.summary(), null, app).use { peer ->
                    val dir = peer.homePath()
                    val (empty, origin) = peer.createEmptyFile(dir, name, peer.list(dir).origin.server)
                    val path = empty.path
                    try {
                        val stale = checkNotNull(peer.inspectUpload(path, origin.server))
                        peer.saveTextFile(path, checkNotNull(empty.evidence), "x", DecodedText("", TextCharset.UTF_8, false, LineEnding.LF), false, origin.server)
                        assertEquals(1L, peer.inspectUpload(path, origin.server)?.size)
                        assertEquals(EnqueueResult.Added, queue.enqueueUpload(
                            host.summary(), listOf(Uri.parse(provider.upload)), dir, listOf(name), target, origin.server, mapOf(name to stale),
                        ))
                        val id = queue.tasks.value.single().id
                        val conflict = settled(id)
                        assertEquals(conflict.error, TransferState.FAILED, conflict.state)
                        val ticket = checkNotNull(conflict.restartId) { conflict.error }
                        queue.retry(id, ticket + 1)
                        assertEquals(conflict, settled(id))
                        assertEquals(1L, peer.inspectUpload(path, origin.server)?.size)
                        queue.retry(id, ticket)
                        val done = settled(id)
                        assertEquals(done.error, TransferState.DONE, done.state)
                        assertEquals(provider.input.length(), done.done)
                        val attrs = checkNotNull(peer.inspectUpload(path, origin.server))
                        val entry = RemoteEntry(name, path, false, false, done.done, checkNotNull(attrs.mtime), "", origin)
                        assertEquals(EnqueueResult.Added, queue.enqueueDownload(host.summary(), entry, null, target))
                        val download = settled(queue.tasks.value.last().id)
                        assertEquals(download.error, TransferState.DONE, download.state)
                        assertEquals(provider.download, download.localUri)
                        assertEquals("", download.actualTreeUri)
                        assertTrue(download.appendSupported)
                        assertArrayEquals(digest.digest(provider.input.readBytes()), digest.digest(provider.output.readBytes()))
                        // Recover a partial document. Interrupt before the provider hands it over.
                        withTimeout(20_000) { queue.stop() }
                        provider.output.writeBytes(provider.input.readBytes().copyOf(100_000))
                        val interrupted = download.copy(state = TransferState.RUNNING, done = 100_000)
                        data.edit { it[stringPreferencesKey("tasks_json")] = "[${interrupted.legacyDownload()}]" }
                        provider.hold = true
                        queue = KernelTransfers(app, {}, provider)
                        assertEquals(TransferState.FAILED, settled(download.id).state)
                        queue.retry(download.id)
                        withTimeout(10_000) { provider.pending.await() }
                        // A resumed download already has a URI. Another tap still targets the same directory.
                        assertEquals(EnqueueResult.Added, queue.enqueueDownload(host.summary(), entry, null, target))
                        assertEquals(download.id, queue.tasks.value.single().id)
                        queue.interruptActive()
                        assertEquals(100_000L, settled(download.id).done)
                        provider.swap = true
                        provider.release.complete(Unit)
                        queue.retry(download.id)
                        assertEquals(TransferState.FAILED, settled(download.id).state)
                        assertEquals("different", provider.output.readText())
                        assertArrayEquals(digest.digest(provider.input.readBytes()), digest.digest(provider.original.readBytes()))
                        assertTrue(provider.output.delete())
                        assertTrue(provider.original.renameTo(provider.output))
                        queue.retry(download.id)
                        val verified = settled(download.id)
                        assertEquals(verified.error, TransferState.DONE, verified.state)
                        assertEquals("", verified.actualTreeUri)
                        assertTrue(verified.appendSupported)
                    } finally { peer.deleteEntry(path, isDir = false, isLink = false, origin.server) }
                }
            }
        } finally {
            provider.release.complete(Unit)
            try { withTimeout(20_000) { queue.stop() } } finally {
                app.kernelHost.storeRequests = previous
                withTimeout(5_000) { job.cancelAndJoin() }
                provider.dir.deleteRecursively()
            }
        }
    }
}
