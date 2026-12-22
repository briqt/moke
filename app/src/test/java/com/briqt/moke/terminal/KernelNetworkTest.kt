package com.briqt.moke.terminal

import android.content.pm.ProviderInfo
import android.net.Uri
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import com.briqt.moke.MokeApplication
import com.briqt.moke.R
import com.briqt.moke.core.uniffi.Admission
import com.briqt.moke.core.uniffi.NetworkCleanupResult
import com.briqt.moke.core.uniffi.NetworkFailure
import com.briqt.moke.core.uniffi.OperationId
import com.briqt.moke.core.uniffi.Phase
import com.briqt.moke.core.uniffi.PreviewFormat
import com.briqt.moke.core.uniffi.StoreEdit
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
import com.briqt.moke.terminal.sftp.KernelFiles
import com.briqt.moke.terminal.sftp.LineEnding
import com.briqt.moke.terminal.sftp.RemoteEntry
import com.briqt.moke.terminal.sftp.RemoteFileContent
import com.briqt.moke.terminal.sftp.RemoteFileSnapshot
import com.briqt.moke.terminal.sftp.TextCharset
import com.briqt.moke.terminal.sftp.TransferOwner
import com.briqt.moke.terminal.sftp.TransferState
import com.briqt.moke.terminal.sftp.TransferStorage
import com.briqt.moke.terminal.sftp.UploadDestination
import com.briqt.moke.ui.DocViewMode
import com.briqt.moke.ui.FileViewerUiState
import com.briqt.moke.ui.FilesController
import com.briqt.moke.ui.FilesWork
import com.briqt.moke.ui.MokeViewModel
import com.briqt.moke.ui.PreviewTestStorage
import com.briqt.moke.ui.finishTerminalApplication
import com.briqt.moke.ui.networkPrepared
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

    private fun MokeViewModel.usedNetworks() = transfers.networks.value + setOfNotNull(filePageNetwork.value)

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

    @Test(timeout = 60_000)
    fun aRetiredNetworkEndsItsTerminalsWithoutAFault(): Unit = runBlocking {
        val host = app.kernelHost
        val told = CompletableDeferred<Unit>()
        Gateway().use { gateway ->
            host.netRequests = NetHost(app, host.scope, host::networkPathChanged, bridge = object : NetHostTest.Bridge() {
                override fun openDial(instance: String, fileRoot: String?) = gateway.ticket
                override fun resolve(instance: String, target: String) = target
                override fun leases(instance: String) = 0L
                override fun stop(instance: String) {}
            }, snapshot = { "{}" }, observe = {}, evicted = { id, epoch -> told.await(); host.evicted(id, epoch) })
            prepare()
            val telnet = Host(hostProtocol = HostProtocol.TELNET, host = "switch", port = 23, networkId = network.id)
            val mosh = Host(host = "mosh", port = 24, username = "user", useMosh = true, networkId = network.id)
            for (entry in listOf(telnet, mosh)) assertTrue(app.kernelStores.putHost(entry, false) is Saved)
            val tabs = listOf(telnet, target, mosh).map { entry ->
                app.sessions.open(entry.summary(), network = network.summary(), networkEpoch = 0, ephemeral = true).also {
                    it.session.updateSize(80, 12, 8, 16)
                    until { entry.port in gateway.reached }
                }
            }
            until { tabs[0].dataReady.value }
            ShadowToast.reset()
            val logout = async { app.kernelStores.submit(StoreEdit.NetworkLogout(network.summary().routeSpec(), null)) }
            try {
                // The kernel ends every terminal before the host learns that it is to close them.
                until { tabs.none { it.alive.value } }
                assertEquals(tabs, app.sessions.sessions.value)
                // Ended like any lost connection, or like one that never came up.
                assertEquals(listOf(1, -1, -1), tabs.map { it.session.exitStatus })
            } finally {
                told.complete(Unit)
            }
            until { logout.isCompleted && app.sessions.sessions.value.isEmpty() }
            assertEquals(NetworkCleanupResult.Cleared(true), logout.await().cleanup)
            assertEquals(List(3) { false }, tabs.map { it.controller.engineFailed.value })
            assertEquals(0, ShadowToast.shownToastCount())
        }
    }

    @Test(timeout = 40_000)
    fun absentNetworkClosesOnlyOlderTabsAndRejectsAPreviousLogin(): Unit = runBlocking {
        prepare()
        val stores = app.kernelStores
        val prepared = (stores.prepareNetwork(network.summary()) as Saved).value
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
        val fresh = (stores.prepareNetwork(network.summary()) as Saved).value
        assertEquals(prepared.revision, fresh.revision)
        assertNotEquals(prepared.epoch, fresh.epoch)
        val failure = runCatching {
            app.kernelHost.start().networkLoginBegin(network.id, 1uL, prepared.networkPrepared(), "")
        }.exceptionOrNull()
        assertEquals("ROUTE_CHANGED", (failure as NetworkFailure.Failed).code)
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
        assertTrue(app.kernelStores.putHost(neighbor, false) is Saved)

        val (kernel, binding) = host.storeBinding()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
        val vm = MokeViewModel(app)
        val old: FilesController = vm.hidden("filesController")
        val (other, newer, late) = List(3) { FilesController(app, scope) }
        fun FilesController.page(): KernelFiles? = hidden<FilesWork<KernelFiles>>("work").snapshot()?.page?.connection
        suspend fun FilesController.phase(): Phase? = checkNotNull(page()?.authentication?.fileRoot).split(':')
            .let { (instance, serial) -> kernel.filesLookup(OperationId(instance.toULong(), serial.toULong())) }
        val releases = CompletableDeferred<Unit>()
        try {
            vm.openFiles(target.summary())
            other.open(neighbor.summary(), null, sibling.summary(), null, binding = binding)
            // Named by the page itself until its first operation reaches the kernel.
            assertEquals(sibling.id, other.activeNetwork.value)
            newer.open(target.summary(), null, network.summary(), null, networkEpoch = 1, binding = binding)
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
                editRevision = 4, documentRevision = 2, reviewRequired = true,
            )
            old.hidden<MutableStateFlow<FileViewerUiState>>("_viewerState").value = draft
            val untouched = listOf(other, newer).map { it.state.value }

            val transfers = app.transfers
            until { transfers.storage.value is TransferStorage.Ready }
            suspend fun download(on: Host, via: NetworkEntry) = assertEquals(EnqueueResult.Added, transfers.enqueueDownload(
                on.summary(), RemoteEntry(on.id, "/${on.id}", false, false, 1, 1, ""), null,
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
            assertEquals(draft, vm.fileViewerState.value)
            // Every page may hear the same cut again. Only one that is older ends.
            val cuts = checkNotNull(host.networkCuts.value)
            for (page in listOf(other, newer)) {
                page.cut(cuts)
                assertEquals(Phase.OPEN, page.phase())
            }
            assertEquals(untouched, listOf(other, newer).map { it.state.value })
            late.open(target.summary(), null, network.summary(), null, binding = binding)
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
            vm.closeFiles()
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
        val vm = MokeViewModel(app)
        val transfers = app.transfers
        fun task(on: Host) = transfers.tasks.value.single { it.hostId == on.id }
        suspend fun download(on: Host, via: NetworkEntry?) = assertEquals(EnqueueResult.Added, transfers.enqueueDownload(
            on.summary(), RemoteEntry("a", "/a", false, false, 1, 1, ""), null, UploadDestination.from(on.summary(), null, via?.summary())))
        // Accepts a connection and never answers, so the transfer in front keeps running without any network.
        ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { silent ->
            val front = Host(host = "127.0.0.1", port = silent.localPort, username = "user")
            val uploader = Host(host = target.host, username = target.username, networkId = network.id)
            for (each in listOf(front, uploader)) assertTrue(app.kernelStores.putHost(each, false) is Saved)
            try {
                until { transfers.storage.value is TransferStorage.Ready }
                vm.openFiles(target.summary())
                until { vm.filesState.value.error.isNotEmpty() }
                assertEquals(setOf(network.id), vm.usedNetworks())
                download(target, network)
                until { !task(target).active }
                vm.closeFiles()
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
                    destination = UploadDestination.from(uploader.summary(), null, network.summary())))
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
                vm.closeFiles()
            }
        }
    }
}
