package com.briqt.moke.terminal.sftp

import android.content.pm.ProviderInfo
import android.net.Uri
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.test.core.app.ApplicationProvider
import com.briqt.moke.MokeApplication
import com.briqt.moke.R
import com.briqt.moke.core.uniffi.HostAnswer
import com.briqt.moke.core.uniffi.HostRequest
import com.briqt.moke.core.uniffi.HostWork
import com.briqt.moke.core.uniffi.OpenMode
import com.briqt.moke.data.Host
import com.briqt.moke.data.StoreResult.Saved
import com.briqt.moke.data.summary
import com.briqt.moke.localized
import com.briqt.moke.terminal.FileRequests
import com.briqt.moke.terminal.HostKeyPrompt
import com.briqt.moke.terminal.KnownHosts
import com.briqt.moke.ui.PreviewTestStorage
import com.briqt.moke.ui.finishTerminalApplication
import com.sun.jna.NativeLibrary
import java.io.File
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.concurrent.thread
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * Two disposable servers take turns behind one address while transfers wait in the list. The queue, its records and the
 * network are the application's. Only the documents on this side are plain files.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = MokeApplication::class, shadows = [PreviewTestStorage::class])
class TransferServerTest {
    private val app = ApplicationProvider.getApplicationContext<MokeApplication>()
    @After fun finish() = finishTerminalApplication()

    private class Documents(private val dir: File) : FileRequests {
        override suspend fun answer(source: ULong, resource: ULong, job: HostWork, hand: (AutoCloseable) -> Unit): HostAnswer {
            val request = job.request
            val uri = when (request) {
                is HostRequest.FileStat -> request.uri
                is HostRequest.FileOpen -> request.uri
                is HostRequest.FileCreate -> "content://documents/" + UUID.randomUUID()
                else -> error("unexpected provider call")
            }
            val file = dir.resolve(uri.substringAfterLast('/'))
            if (request is HostRequest.FileStat) return HostAnswer.Stat(file.length().toULong(), 9, file.length().toULong())
            if (request is HostRequest.FileCreate) check(file.createNewFile())
            val writable = request is HostRequest.FileCreate || (request as HostRequest.FileOpen).mode == OpenMode.READ_WRITE
            val lib = NativeLibrary.getProcess()
            val fd = lib.getFunction("open").invokeInt(arrayOf<Any>(file.path, if (writable) 2 else 0))
            check(fd >= 0)
            hand(AutoCloseable { lib.getFunction("close").invokeInt(arrayOf(fd)) })
            return HostAnswer.File(resource, fd, uri, 0u, true, true, false, "".takeIf { request is HostRequest.FileCreate }, null, null)
        }
    }

    private class Relay : AutoCloseable {
        private val local = ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))
        private val sockets = CopyOnWriteArrayList<Socket>()
        @Volatile private var server = ""
        val port get() = local.localPort

        /** Another machine takes the address over. */
        fun lead(to: String) {
            server = to
            sockets.forEach { it.close() }
        }

        init {
            thread(isDaemon = true) {
                while (true) {
                    val peer = try { local.accept() } catch (_: IOException) { return@thread }
                    val there = try { socket(server) } catch (_: IOException) { peer.close(); continue }
                    sockets += listOf(peer, there)
                    for ((from, to) in listOf(peer to there, there to peer)) thread(isDaemon = true) {
                        try { from.getInputStream().copyTo(to.getOutputStream()) } catch (_: IOException) { /* Closed. */ }
                        from.close()
                        to.close()
                    }
                }
            }
        }
        private fun socket(at: String) = Socket(at.substringBeforeLast(':'), at.substringAfterLast(':').toInt())
        override fun close() {
            local.close()
            sockets.forEach { it.close() }
        }
    }

    private inner class Machines(val dir: File, private val relay: Relay, private val servers: List<String>, val host: Host, private val jump: Host?) {
        val name = "transfer-${UUID.randomUUID()}"
        val records = stringPreferencesKey("tasks_json")
        private val job = SupervisorJob()
        private val file = dir.resolve("queue.preferences_pb")
        val data = PreferenceDataStoreFactory.create(scope = CoroutineScope(job + Dispatchers.IO)) { file }
        private val previous = app.kernelHost.storeRequests
        private val gate = KnownHosts.idOf("127.0.0.1", relay.port)
        val questions = CopyOnWriteArrayList<String>()
        lateinit var queue: KernelTransfers
        lateinit var home: String
        val task get() = queue.tasks.value.last()
        val otherServer = app.localized(R.string.transfer_other_server)

        fun start() {
            app.kernelHost.storeRequests = app.transferFixture(data, file)
            queue = KernelTransfers(app, {}, Documents(dir))
        }
        suspend fun restart() {
            withTimeout(20_000) { queue.stop() }
            queue = KernelTransfers(app, {}, Documents(dir))
            withTimeout(20_000) { queue.storage.first { it is TransferStorage.Ready } }
        }
        suspend fun stop() = withContext(NonCancellable) {
            try { withTimeout(20_000) { queue.stop() } } finally {
                app.kernelHost.storeRequests = previous
                withTimeout(5_000) { job.cancelAndJoin() }
            }
        }

        /** The user clears what is recorded for the address, and trusts whoever is there from now on. */
        suspend fun lead(to: Int, clear: Boolean = true) {
            relay.lead(servers[to])
            val known = app.knownHosts.stored(gate)
            if (clear && known != null) assertEquals(KnownHosts.Commit.Written, app.kernelStores.fingerprint(gate, known))
        }
        suspend fun <T> page(work: suspend (KernelFiles) -> T): T = KernelFiles(host.summary(), jump?.summary(), app).use { work(it) }
        suspend fun listing() = page { it.list(it.homePath()) }
        suspend fun settled(): TransferTask = withTimeout(30_000) { queue.tasks.first { it.isNotEmpty() && !it.last().active } }.last()
        suspend fun again() = queue.retry(task.id).let { settled() }
        suspend fun upload(listing: RemoteListing): TransferTask {
            dir.resolve("input").writeText("for the first")
            assertEquals(EnqueueResult.Added, queue.enqueueUpload(
                host.summary(), listOf(Uri.parse("content://documents/input")), home, listOf(name),
                UploadDestination.from(host.summary(), jump?.summary(), null), checkNotNull(listing.origin).server,
            ))
            return settled()
        }
        suspend fun download(entry: RemoteEntry): TransferTask {
            assertEquals(EnqueueResult.Added, queue.enqueueDownload(
                host.summary(), entry, null, UploadDestination.from(host.summary(), jump?.summary(), null),
            ))
            return settled()
        }
    }

    private fun withMachines(jump: Boolean = false, work: suspend Machines.() -> Unit): Unit = runBlocking(Dispatchers.IO) {
        val servers = listOf("MOKE_SSH_IT", "MOKE_SSH_IT_JUMP").map { System.getenv(it) }
        val behind = System.getenv("MOKE_SSH_IT_BEHIND")
        assumeTrue(servers.all { it != null } && (!jump || behind != null))
        shadowOf(app.packageManager).addOrUpdateProvider(ProviderInfo().apply {
            authority = "documents"
            packageName = "documents"
            name = "documents.Provider"
        })
        Relay().use { relay ->
            fun login(host: String, port: Int) = Host(host = host, port = port, username = "dev", password = "devpass")
            val gate = login("127.0.0.1", relay.port)
            // The first server is reached through either of the two, itself included.
            val host = if (jump) login(behind.substringBeforeLast(':'), behind.substringAfterLast(':').toInt()).copy(jumpHostId = gate.id) else gate
            for (each in listOf(gate, host).distinct()) assertTrue(app.kernelStores.putHost(each, false) is Saved)
            val dir = File(app.cacheDir, UUID.randomUUID().toString()).apply { check(mkdir()) }
            val machines = Machines(dir, relay, servers, host, gate.takeIf { jump })
            val answering = launch(Dispatchers.Default) {
                HostKeyPrompt.pending.collect { if (it != null) { machines.questions += it.target; HostKeyPrompt.resolve(it.id, true) } }
            }
            try {
                machines.start()
                machines.lead(0)
                machines.home = machines.page { it.homePath() }
                machines.work()
            } finally {
                withContext(NonCancellable) {
                    for (at in if (jump) listOf(0) else listOf(0, 1)) runCatching {
                        machines.lead(at)
                        machines.page { page ->
                            page.list(page.homePath()).let { list -> list.entries.filter { it.name == machines.name }.forEach {
                                page.deleteEntry(it.path, isDir = false, isLink = false, checkNotNull(list.origin).server)
                            } }
                        }
                    }
                    machines.stop()
                    answering.cancelAndJoin()
                    dir.deleteRecursively()
                }
            }
        }
    }
    private suspend fun Machines.holds() = listing().entries.any { it.name == name }
    private suspend fun Machines.put(text: String): RemoteEntry {
        page { page ->
            val server = checkNotNull(page.list(home).origin).server
            val made = page.createEmptyFile(home, name, server).first
            page.saveTextFile(made.path, checkNotNull(made.evidence), text, DecodedText("", TextCharset.UTF_8, false, LineEnding.LF), false, server)
        }
        return listing().entries.single { it.name == name }
    }

    /** Neither clearing the key nor trusting the next machine sends what waits in the list there. */
    private suspend fun Machines.refusedOnTheNext(first: TransferTask) {
        fun refused(task: TransferTask) {
            assertEquals(TransferState.FAILED to otherServer, task.state to task.error)
            assertNull("only its own server helps", task.restartId)
            assertEquals(first.done to first.localUri, task.done to task.localUri)
        }
        refused(first)
        assertEquals("nobody was asked to trust the next machine", emptyList<String>(), questions.toList())
        lead(1)
        refused(again())
        assertEquals(emptyList<String>(), questions.toList())
        // The next one is trusted, as after the list of its files was opened.
        listing()
        questions.clear()
        refused(again())
        assertEquals(emptyList<String>(), questions.toList())
    }

    @Test(timeout = 120_000)
    fun anUploadGoesOnlyToTheServerItWasAddedFor() = withMachines {
        val listed = listing()
        questions.clear()
        lead(1, clear = false)
        refusedOnTheNext(upload(listed))
        assertFalse(holds())
        lead(0)
        assertEquals(again().error, TransferState.DONE, task.state)
        assertTrue(holds())
        // Added from the list of the next machine, it goes there.
        lead(1)
        assertEquals(upload(listing()).error, TransferState.DONE, task.state)
        assertTrue(holds())
    }

    @Test(timeout = 120_000)
    fun aDownloadComesOnlyFromTheServerItWasAddedFor() = withMachines {
        lead(1)
        put("the second one")
        lead(0)
        val entry = put("the first one!")
        questions.clear()
        lead(1, clear = false)
        refusedOnTheNext(download(entry))
        lead(0)
        val done = again()
        assertEquals(done.error, TransferState.DONE, done.state)
        assertEquals("the first one!", dir.resolve(done.localUri.substringAfterLast('/')).readText())
    }

    @Test(timeout = 120_000)
    fun aTransferStaysWithItsJumpHostAsWell() = withMachines(jump = true) {
        val listed = listing()
        questions.clear()
        lead(1, clear = false)
        refusedOnTheNext(upload(listed))
        lead(0)
        assertFalse(holds())
        assertEquals(again().error, TransferState.DONE, task.state)
        assertTrue(holds())
    }

    /** Written by a version that kept no server, half downloaded, and continued by this one. */
    @Test(timeout = 120_000)
    fun anOldRecordGoesOnAndIsKeptToTheServerItReaches() = withMachines {
        val text = "0123456789".repeat(20_000)
        val entry = put(text)
        val whole = download(entry)
        assertEquals(whole.error, TransferState.DONE, whole.state)
        val local = dir.resolve(whole.localUri.substringAfterLast('/'))
        withTimeout(20_000) { queue.stop() }
        local.writeText(text.take(100_000))
        val old = whole.copy(state = TransferState.RUNNING, done = 100_000).legacyDownload()
        assertFalse(old.has("hostKeys"))
        data.edit { it[records] = "[$old]" }
        restart()
        assertEquals(TransferState.FAILED, settled().state)
        // This attempt gives up over the file on this side. The server is known by then.
        local.appendText("changed")
        assertEquals(TransferState.FAILED, again().state)
        val server = checkNotNull(listing().origin).server
        val kept = withTimeout(20_000) { data.data.first { it[records].orEmpty().contains("hostKeys") } }
        assertEquals(server.target, JSONArray(kept[records]).getJSONObject(0).getJSONObject("hostKeys").getString("target"))
        local.writeText(text.take(100_000))
        restart()
        lead(1)
        put(text)
        assertEquals(TransferState.FAILED to otherServer, again().let { it.state to it.error })
        assertEquals(100_000L, local.length())
        lead(0)
        val done = again()
        assertEquals(done.error, TransferState.DONE, done.state)
        assertEquals(text, local.readText())
    }
}
