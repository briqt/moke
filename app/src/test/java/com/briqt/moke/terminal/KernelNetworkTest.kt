package com.briqt.moke.terminal

import android.content.pm.ProviderInfo
import android.net.Uri
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import com.briqt.moke.MokeApplication
import com.briqt.moke.R
import com.briqt.moke.core.uniffi.Admission
import com.briqt.moke.core.uniffi.Block
import com.briqt.moke.core.uniffi.NetworkCleanupResult
import com.briqt.moke.core.uniffi.NetworkFailure
import com.briqt.moke.core.uniffi.OperationId
import com.briqt.moke.core.uniffi.Phase
import com.briqt.moke.core.uniffi.PreviewFormat
import com.briqt.moke.core.uniffi.StoreCall
import com.briqt.moke.core.uniffi.StoreEdit
import com.briqt.moke.core.uniffi.StoreReply
import com.briqt.moke.core.uniffi.StoreStatus
import com.briqt.moke.data.Host
import com.briqt.moke.data.HostProtocol
import com.briqt.moke.data.NetworkEntry
import com.briqt.moke.data.NetworkKind
import com.briqt.moke.data.StoreResult.Saved
import com.briqt.moke.data.routeSpec
import com.briqt.moke.data.summary
import com.briqt.moke.localized
import com.briqt.moke.net.NetHost
import com.briqt.moke.net.NetHostTest
import com.briqt.moke.net.RecoveryKind
import com.briqt.moke.terminal.sftp.DecodedText
import com.briqt.moke.terminal.sftp.EnqueueResult
import com.briqt.moke.terminal.sftp.FileEvidence
import com.briqt.moke.terminal.sftp.KernelFiles
import com.briqt.moke.terminal.sftp.LineEnding
import com.briqt.moke.terminal.sftp.RemoteFileContent
import com.briqt.moke.terminal.sftp.RemoteFileSnapshot
import com.briqt.moke.terminal.sftp.TextCharset
import com.briqt.moke.terminal.sftp.TransferOwner
import com.briqt.moke.terminal.sftp.TransferState
import com.briqt.moke.terminal.sftp.TransferStorage
import com.briqt.moke.terminal.sftp.UploadDestination
import com.briqt.moke.terminal.sftp.anyServer
import com.briqt.moke.terminal.sftp.listed
import com.briqt.moke.ui.DocViewMode
import com.briqt.moke.ui.FileViewerUiState
import com.briqt.moke.ui.FilesConfig
import com.briqt.moke.ui.FilesController
import com.briqt.moke.ui.FilesPlace
import com.briqt.moke.ui.FilesWork
import com.briqt.moke.ui.MokeViewModel
import com.briqt.moke.ui.PreviewTestStorage
import com.briqt.moke.ui.UnsettledSave
import com.briqt.moke.ui.finishTerminalApplication
import java.io.File
import java.io.DataInputStream
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.sync.Mutex
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowToast

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = MokeApplication::class, shadows = [PreviewTestStorage::class])
class KernelNetworkTest {
    private val app get() = ApplicationProvider.getApplicationContext<MokeApplication>()
    private val network = NetworkEntry(name = "Private-" + java.util.UUID.randomUUID().toString().take(8), kind = NetworkKind.TAILSCALE)
    private val target = Host(host = "target", username = "user", networkId = network.id)
    // Stored records outlive a test, so every one needs names of its own.
    private val sibling = NetworkEntry(name = "Sibling-" + java.util.UUID.randomUUID().toString().take(8), kind = NetworkKind.TAILSCALE)

    @After fun finish() = finishTerminalApplication(timeoutMs = 20_000L)

    private suspend fun until(done: () -> Boolean) = withTimeout(12_000) {
        while (!done()) {
            shadowOf(Looper.getMainLooper()).idle()
            yield()
        }
    }

    private suspend fun prepare() {
        app.maintenance?.join()
        val saved = app.kernelStores.putNetwork(network, false)
        assertTrue(saved.toString(), saved is Saved)
        assertTrue(app.kernelStores.putHost(target, false) is Saved)
    }

    /**
     * These networks were logged in to before: nothing dials through one that was not. They are stored by now, as the
     * kernel clears what belongs to no stored network, and nobody has asked about them yet.
     */
    private fun loggedIn(vararg networks: NetworkEntry) {
        val markers = File(app.noBackupFilesDir, "tailnet-login").apply { mkdirs() }
        for (each in networks) File(markers, each.id).writeText("1")
    }

    private fun MokeViewModel.usedNetworks() = transfers.networks.value + filePageNetworks.value

    @Test(timeout = 40_000)
    fun failedDialKeepsTheLocalizedRecoveryAndLogoutStopsTheNode(): Unit = runBlocking {
        val host = app.kernelHost
        val stopped = CompletableDeferred<String>()
        val bridge = object : NetHostTest.Bridge() {
            override fun openDial(instance: String, fileRoot: String?): String =
                throw Exception("""{"code":"NAME_NOT_FOUND","detail":"unavailable"}""")
            override fun leases(instance: String) = 0L
            override fun stop(instance: String) { stopped.complete(instance) }
        }
        host.netRequests = NetHost(app, host.scope, host::networkPathChanged, bridge = bridge,
            snapshot = { "{}" }, observe = {}, evicted = host::evicted)
        prepare()
        loggedIn(network)
        val tab = app.sessions.open(target.summary(), network = network.summary(), networkEpoch = 0, ephemeral = true)
        tab.session.updateSize(160, 12, 8, 16)
        until { !tab.alive.value }
        assertEquals(RecoveryKind.EDIT_HOST, tab.recovery.value?.kind)
        val screen = tab.session.emulator as KernelScreen
        screen.viewport(1, 0, 0f)
        until {
            screen.frame(1, 0, 0f)?.let { screen.displayed(it) }
            screen.visibleText(0).contains(app.localized(R.string.net_err_name_not_found, network.name))
        }
        val result = async { app.kernelStores.submit(StoreEdit.NetworkLogout(network.summary().routeSpec(), null)) }
        until { result.isCompleted && app.sessions.get(tab.id) == null }
        assertEquals(NetworkCleanupResult.Cleared(true), result.await().cleanup)
        assertEquals(network.id, withTimeout(3000) { stopped.await() })
        assertEquals(network.id, bridge.calls["logout"])
    }

    /**
     * The local end of a dial: a SOCKS server that is also every host behind it. Port 23 greets as a Telnet host; any
     * other port keeps the connection and says nothing, so a secure shell login there never gets past its start.
     */
    private class Gateway : AutoCloseable {
        private val server = ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))
        val ticket = """{"addr":"127.0.0.1:${server.localPort}","username":"user","password":"pass"}"""
        /** The port of each dial that got through to a host. */
        val reached = CopyOnWriteArrayList<Int>()
        private val peers = CopyOnWriteArrayList<Socket>()

        init {
            thread(isDaemon = true) {
                while (true) {
                    val peer = try { server.accept() } catch (_: IOException) { return@thread }
                    peers.add(peer)
                    thread(isDaemon = true) { try { serve(peer) } catch (_: IOException) { /* The dial was dropped. */ } }
                }
            }
        }

        private fun serve(peer: Socket) {
            val input = DataInputStream(peer.getInputStream())
            val output = peer.getOutputStream()
            fun skip(bytes: Int) = input.readFully(ByteArray(bytes))
            skip(3)
            output.write(byteArrayOf(5, 2))
            skip(1)
            repeat(2) { skip(input.readUnsignedByte()) }
            output.write(byteArrayOf(1, 0))
            skip(4)
            skip(input.readUnsignedByte())
            val port = input.readUnsignedShort()
            output.write(byteArrayOf(5, 0, 0, 1, 0, 0, 0, 0, 0, 0))
            if (port == 23) output.write("ready\r\n".toByteArray())
            reached.add(port)
        }

        override fun close() {
            server.close()
            peers.forEach { it.close() }
        }
    }

    /**
     * A retirement puts a terminal away from two sides. The kernel stops every one on the network. The host closes them
     * too: one that is not ready yet as soon as the network's epoch moves, a ready one when the kernel names the network.
     * For the former either side may come first, so each order is held in place once.
     */
    @Test(timeout = 60_000)
    fun aRetiredNetworkEndsItsTerminalsWithoutAFault(): Unit = runBlocking {
        val host = app.kernelHost
        val networks = List(2) { NetworkEntry(name = "Retired-" + java.util.UUID.randomUUID().toString().take(8), kind = NetworkKind.TAILSCALE) }
        val told = networks.associate { it.id to CompletableDeferred<Unit>() }
        Gateway().use { gateway ->
            host.netRequests = NetHost(app, host.scope, host::networkPathChanged, bridge = object : NetHostTest.Bridge() {
                override fun openDial(instance: String, fileRoot: String?) = gateway.ticket
                override fun resolve(instance: String, target: String) = target
                override fun leases(instance: String) = 0L
                override fun stop(instance: String) {}
            }, snapshot = { "{}" }, observe = {}, evicted = { id, epoch -> told.getValue(id).await(); host.evicted(id, epoch) })
            app.maintenance?.join()
            retire(networks[0], gateway, told.getValue(networks[0].id), stoppedFirst = true)
            retire(networks[1], gateway, told.getValue(networks[1].id), stoppedFirst = false)
        }
    }

    private suspend fun retire(network: NetworkEntry, gateway: Gateway, told: CompletableDeferred<Unit>, stoppedFirst: Boolean) = coroutineScope {
        val telnet = Host(label = "telnet", hostProtocol = HostProtocol.TELNET, host = "switch", port = 23, networkId = network.id)
        val ssh = Host(label = "ssh", host = "target", username = "user", networkId = network.id)
        val mosh = Host(label = "mosh", host = "target", port = 24, username = "user", useMosh = true, networkId = network.id)
        assertTrue(app.kernelStores.putNetwork(network, false) is Saved)
        loggedIn(network)
        val tabs = mutableListOf<TermSession>()
        fun listed(tab: TermSession) = app.sessions.get(tab.id) != null
        // The multiplexer hears of the new epoch through this queue. The kernel stops the terminals after this write.
        val multiplexer: Mutex = app.sessions.tmux.hidden("ingress")
        val stored = CompletableDeferred<Unit>()
        var held = false
        try {
            for (entry in listOf(telnet, ssh, mosh)) {
                assertTrue(app.kernelStores.putHost(entry, false) is Saved)
                val dials = gateway.reached.size
                tabs += app.sessions.open(entry.summary(), network = network.summary(), networkEpoch = 0, ephemeral = true)
                tabs.last().session.updateSize(80, 12, 8, 16)
                until { entry.port in gateway.reached.drop(dials) }
            }
            val ready = tabs.first()
            val pending = tabs - ready
            until { ready.dataReady.value }
            ShadowToast.reset()
            if (stoppedFirst) {
                until { multiplexer.tryLock() }
                held = true
            } else app.kernelHost.storeRequests = object : KernelHost.StoreRequests {
                override suspend fun answer(request: StoreCall, authorize: () -> Boolean): StoreReply {
                    if (request is StoreCall.Write && request.name == Block.NETWORKS) stored.await()
                    return app.legacyBlobs.answer(request, authorize)
                }
            }
            // Gone from the store afterwards, which holds only so many.
            val deletion = async { app.kernelStores.submit(StoreEdit.NetworkDelete(network.summary().routeSpec())) }
            if (stoppedFirst) {
                until { tabs.none { it.alive.value } }
                assertEquals(tabs, app.sessions.sessions.value)
                // Like a connection that never came up.
                assertEquals(listOf(-1, -1), pending.map { it.session.exitStatus })
                held = false
                multiplexer.unlock()
            } else {
                until { pending.none(::listed) }
                assertTrue(ready.alive.value)
                stored.complete(Unit)
            }
            until { !ready.alive.value && pending.all { !it.alive.value || !listed(it) } }
            // Like any lost connection, and still there until the host is told.
            assertEquals(1, ready.session.exitStatus)
            assertTrue(listed(ready))
            told.complete(Unit)
            until { deletion.isCompleted && app.sessions.sessions.value.isEmpty() }
            assertEquals(StoreStatus.SAVED to NetworkCleanupResult.Cleared(true), deletion.await().run { status to cleanup })
            assertEquals(List(3) { false }, tabs.map { it.controller.engineFailed.value })
            assertEquals(0, ShadowToast.shownToastCount())
        } catch (failure: Throwable) {
            val states = tabs.joinToString { "${it.host.label}(listed=${listed(it)} alive=${it.alive.value} ready=${it.dataReady.value} " +
                "exit=${it.session.exitStatus} fault=${it.controller.engineFailed.value})" }
            throw AssertionError("$failure; stoppedFirst=$stoppedFirst toasts=${ShadowToast.shownToastCount()} $states", failure)
        } finally {
            if (held) multiplexer.unlock()
            stored.complete(Unit)
            told.complete(Unit)
            app.kernelHost.storeRequests = null
        }
    }

    @Test(timeout = 40_000)
    fun absentNetworkClosesOnlyOlderTabs(): Unit = runBlocking {
        prepare()
        val stores = app.kernelStores
        suspend fun advance() = checkNotNull(stores.submit(StoreEdit.NetworkPrepare(network.summary().routeSpec())).prepared)
        val prepared = advance()
        fun tab(n: NetworkEntry, epoch: Long) = app.sessions.open(
            target.copy(networkId = n.id).summary(), network = n.summary(), networkEpoch = epoch,
            refusal = "closed", ephemeral = true,
        ).also { it.session.updateSize(80, 12, 8, 16) }
        val old = tab(network, 0)
        val other = tab(network.copy(id = "other"), 0)
        val newer = tab(network, prepared.epoch.toLong() + 1)
        until { !old.alive.value }
        val logout = async { stores.submit(StoreEdit.NetworkLogout(network.summary().routeSpec(), null)) }
        until { logout.isCompleted && app.sessions.get(old.id) == null }
        assertEquals(NetworkCleanupResult.Absent, logout.await().cleanup)
        assertSame(other, app.sessions.get(other.id))
        assertSame(newer, app.sessions.get(newer.id))
        val deletion = async { stores.submit(StoreEdit.NetworkDelete(network.summary().routeSpec())) }
        until { deletion.isCompleted }
        assertEquals(StoreStatus.SAVED, deletion.await().status)
        assertTrue(stores.putNetwork(network, false) is Saved)
        // Stored again, the same record is another identity.
        val fresh = advance()
        assertEquals(prepared.revision, fresh.revision)
        assertNotEquals(prepared.epoch, fresh.epoch)
    }

    /** Reaches what a page or the host keeps to itself; everything else in the test is the real thing. */
    @Suppress("UNCHECKED_CAST")
    private fun <T> Any.hidden(name: String): T = javaClass.getDeclaredField(name).apply { isAccessible = true }.get(this) as T

    @Test(timeout = 60_000)
    fun logoutEndsFileWorkOnItsNetworkAndLeavesTheRest(): Unit = runBlocking {
        val host = app.kernelHost
        val dials = CopyOnWriteArrayList<Pair<String, String?>>()
        host.netRequests = NetHost(app, host.scope, host::networkPathChanged, bridge = object : NetHostTest.Bridge() {
            override fun openDial(instance: String, fileRoot: String?): String {
                dials.add(instance to fileRoot)
                throw Exception("""{"code":"NAME_NOT_FOUND","detail":"unavailable"}""")
            }
            override fun leases(instance: String) = 0L
            override fun stop(instance: String) {}
        }, snapshot = { "{}" }, observe = {}, evicted = host::evicted)
        prepare()
        val neighbor = Host(host = target.host, username = target.username, networkId = sibling.id)
        assertTrue(app.kernelStores.putNetwork(sibling, false) is Saved)
        loggedIn(network, sibling)
        assertTrue(app.kernelStores.putHost(neighbor, false) is Saved)

        val (kernel, binding) = host.storeBinding()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
        val vm = MokeViewModel(app)
        val place = FilesPlace.OfHost(target.id)
        val files = vm.files(place)
        val old: FilesController = files.hidden("controller")
        val (other, newer, late) = List(3) { FilesController(app, scope) }
        fun FilesController.page(): KernelFiles? = hidden<FilesWork<KernelFiles>>("work").snapshot()?.page?.connection
        suspend fun FilesController.phase(): Phase? = checkNotNull(page()?.authentication?.fileRoot).split(':')
            .let { (instance, serial) -> kernel.filesLookup(OperationId(instance.toULong(), serial.toULong())) }
        val releases = CompletableDeferred<Unit>()
        try {
            files.open(target.summary())
            other.open(FilesConfig(neighbor.summary(), null, sibling.summary(), binding = binding))
            // Named by the page itself until its first operation reaches the kernel.
            assertEquals(sibling.id, other.activeNetwork.value)
            newer.open(FilesConfig(target.summary(), null, network.summary(), networkEpoch = 1, binding = binding))
            until { listOf(old, other, newer).all { it.state.value.error.isNotEmpty() } }
            for (page in listOf(old, other, newer)) assertEquals(Phase.OPEN, page.phase())
            val opened = checkNotNull(old.page()?.authentication?.fileRoot)
            // The kernel names the networks of all three pages.
            until { vm.usedNetworks() == setOf(network.id, sibling.id) }
            // An edit whose last save was never confirmed.
            val draft = FileViewerUiState(
                active = true, path = "/a", name = "a", docMode = DocViewMode.EDIT, dirty = true, canUndo = true,
                content = RemoteFileContent.Text(RemoteFileSnapshot("/a", "a", 1, 1, false, false, null, ""), PreviewFormat.CODE_OR_TEXT,
                    DecodedText("a", TextCharset.UTF_8, false, LineEnding.LF)),
                editRevision = 4, documentRevision = 2, unsettled = UnsettledSave(written = false, null, FileEvidence("/a", null, null, null, null)),
            )
            old.hidden<MutableStateFlow<FileViewerUiState>>("_viewerState").value = draft
            val untouched = listOf(other, newer).map { it.state.value }

            val transfers = app.transfers
            until { transfers.storage.value is TransferStorage.Ready }
            suspend fun download(on: Host, via: NetworkEntry) = assertEquals(EnqueueResult.Added, transfers.enqueueDownload(
                on.summary(), listed(on, "/${on.id}", via), null,
                UploadDestination.from(on.summary(), null, via.summary())))
            fun task(on: Host) = transfers.tasks.value.single { it.hostId == on.id }
            // Admissions wait here, so the first transfer stays between its claim and its root.
            val edit = StoreEdit.NetworkLogout(network.summary().routeSpec(), null)
            val logout = async {
                checkNotNull(host.storeAdmission(binding) { _, id ->
                    download(target, network)
                    val work: KernelHost.WorkTable = host.hidden("work")
                    until { work.values.any { it.owner is TransferOwner } }
                    download(neighbor, sibling)
                    host.networkActions.begin(id.serial, edit)
                    assertEquals(Admission.ACCEPTED, kernel.storeSubmit(binding, id, edit))
                    releases.await()
                    id
                })
            }
            until { old.page() == null || logout.isCompleted }
            until { !task(target).active }
            assertEquals(TransferState.FAILED to app.localized(R.string.transfer_interrupted), task(target).run { state to error })
            assertFalse(old.state.value.browsingActive)
            assertEquals(draft, files.viewer.value)
            // Every page may hear the same cut again. Only one that is older ends.
            val cuts = checkNotNull(host.networkCuts.value)
            for (page in listOf(other, newer)) {
                page.cut(cuts)
                assertEquals(Phase.OPEN, page.phase())
            }
            assertEquals(untouched, listOf(other, newer).map { it.state.value })
            late.open(FilesConfig(target.summary(), null, network.summary(), binding = binding))
            assertNull(late.page())
            assertNull(late.activeNetwork.value)
            assertEquals(app.localized(R.string.session_connect_failed), late.state.value.error)
            assertFalse(late.state.value.loading)

            releases.complete(Unit)
            val result = async { kernel.storeResult(binding, logout.await()) }
            until { result.isCompleted && !task(neighbor).active }
            assertEquals(NetworkCleanupResult.Cleared(true), result.await()?.cleanup)
            // The other network's transfer got its turn and failed for its own reason.
            assertEquals(app.localized(R.string.net_err_name_not_found, sibling.name), task(neighbor).error)
            assertEquals(setOf(opened), dials.filter { it.first == network.id }.mapNotNull { it.second }.toSet() - newer.page()?.authentication?.fileRoot)
        } finally {
            releases.complete(Unit)
            vm.closeFiles(place)
            listOf(other, newer, late).forEach { it.close() }
            scope.cancel()
        }
    }

    @Test(timeout = 60_000)
    fun confirmationsNameTheNetworksTransfersAreOnNow(): Unit = runBlocking {
        val host = app.kernelHost
        val hold = AtomicBoolean()
        val release = CountDownLatch(1)
        host.netRequests = NetHost(app, host.scope, host::networkPathChanged, bridge = object : NetHostTest.Bridge() {
            override fun openDial(instance: String, fileRoot: String?): String {
                if (hold.get()) check(release.await(20, TimeUnit.SECONDS))
                throw Exception("""{"code":"NAME_NOT_FOUND","detail":"unavailable"}""")
            }
            override fun leases(instance: String) = 0L
            override fun stop(instance: String) {}
        }, snapshot = { "{}" }, observe = {}, evicted = host::evicted)
        prepare()
        shadowOf(app.packageManager).addOrUpdateProvider(ProviderInfo().apply {
            authority = "documents"
            packageName = "documents"
            name = "documents.Provider"
        })
        assertTrue(app.kernelStores.putNetwork(sibling, false) is Saved)
        loggedIn(network, sibling)
        val vm = MokeViewModel(app)
        val transfers = app.transfers
        fun task(on: Host) = transfers.tasks.value.single { it.hostId == on.id }
        suspend fun download(on: Host, via: NetworkEntry?) = assertEquals(EnqueueResult.Added, transfers.enqueueDownload(
            on.summary(), listed(on, "/a", via), null, UploadDestination.from(on.summary(), null, via?.summary())))
        // Accepts a connection and never answers, so the transfer in front keeps running without any network.
        ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { silent ->
            val front = Host(host = "127.0.0.1", port = silent.localPort, username = "user")
            val uploader = Host(host = target.host, username = target.username, networkId = network.id)
            for (each in listOf(front, uploader)) assertTrue(app.kernelStores.putHost(each, false) is Saved)
            val place = FilesPlace.OfHost(target.id)
            val files = vm.files(place)
            try {
                until { transfers.storage.value is TransferStorage.Ready }
                files.open(target.summary())
                until { files.state.value.error.isNotEmpty() }
                assertEquals(setOf(network.id), vm.usedNetworks())
                download(target, network)
                until { !task(target).active }
                vm.closeFiles(place)
                until { vm.usedNetworks().isEmpty() }

                // The failed download goes on after its host moved to the other network. It still names the
                // old one as its destination, but only waits on the new one.
                assertTrue(app.kernelStores.putHost(target.copy(networkId = sibling.id), true, target) is Saved)
                download(front, null)
                until { task(front).state == TransferState.RUNNING }
                assertEquals(emptySet<String>(), vm.usedNetworks())
                transfers.retry(task(target).id)
                assertEquals(TransferState.QUEUED, task(target).state)
                assertEquals(setOf(sibling.id), vm.usedNetworks())

                // An upload counts without a file page, waiting as well as running, and no longer than that.
                assertEquals(EnqueueResult.Added, transfers.enqueueUpload(uploader.summary(), listOf(Uri.parse("content://documents/a")), "/",
                    destination = UploadDestination.from(uploader.summary(), null, network.summary()), server = anyServer))
                assertEquals(TransferState.QUEUED, task(uploader).state)
                assertEquals(setOf(sibling.id, network.id), vm.usedNetworks())
                hold.set(true)
                transfers.cancel(task(front).id)
                until { task(uploader).state == TransferState.RUNNING }
                assertEquals(app.localized(R.string.transfer_download_destination_changed), task(target).error)
                assertEquals(setOf(network.id), vm.usedNetworks())
                release.countDown()
                until { !task(uploader).active }
                assertEquals(emptySet<String>(), vm.usedNetworks())
            } finally {
                release.countDown()
                transfers.interruptActive()
                vm.closeFiles(place)
            }
        }
    }
}
