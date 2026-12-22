package com.briqt.moke.ui

import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import com.briqt.moke.MokeApplication
import com.briqt.moke.R
import com.briqt.moke.core.uniffi.EffectiveTarget
import com.briqt.moke.core.uniffi.HostKeys
import com.briqt.moke.core.uniffi.SaveResult
import com.briqt.moke.core.uniffi.StoreEdit
import com.briqt.moke.core.uniffi.sameConnectionTarget
import com.briqt.moke.data.AuthenticationMaterial
import com.briqt.moke.data.ConnectionAccess
import com.briqt.moke.data.ConnectionBinding
import com.briqt.moke.data.Host
import com.briqt.moke.data.ListState
import com.briqt.moke.data.NetworkEntry
import com.briqt.moke.data.NetworkKind
import com.briqt.moke.data.StoreResult.Saved
import com.briqt.moke.data.routeSpec
import com.briqt.moke.data.summary
import com.briqt.moke.localized
import com.briqt.moke.net.NetHost
import com.briqt.moke.net.NetHostTest
import com.briqt.moke.terminal.KnownHosts
import com.briqt.moke.terminal.sftp.KernelFiles
import com.briqt.moke.terminal.sftp.RemoteFileContent
import com.briqt.moke.terminal.sftp.fileRoute
import com.briqt.moke.terminal.withTrustedHostKey
import java.io.DataInputStream
import java.io.File
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.file.Files
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import kotlin.coroutines.Continuation
import kotlin.coroutines.intrinsics.suspendCoroutineUninterceptedOrReturn
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.annotation.RealObject
import org.robolectric.shadow.api.Shadow
import org.robolectric.util.ReflectionHelpers.ClassParameter

/** Counts what a connection is given to log in with. */
@Implements(ConnectionAccess::class, isInAndroidSdk = false)
internal class CountedAccess {
    companion object { val asked = AtomicInteger() }
    @RealObject private lateinit var access: ConnectionAccess

    @Implementation
    suspend fun <T> authenticate(binding: ConnectionBinding, viaJump: Boolean, perform: (AuthenticationMaterial) -> T): T {
        asked.incrementAndGet()
        return suspendCoroutineUninterceptedOrReturn { rest ->
            Shadow.directlyOn<Any?, ConnectionAccess>(
                access, ConnectionAccess::class.java, "authenticate",
                ClassParameter.from(ConnectionBinding::class.java, binding), ClassParameter.from(Boolean::class.javaPrimitiveType, viaJump),
                ClassParameter.from(Function1::class.java, perform), ClassParameter.from(Continuation::class.java, rest),
            )
        }
    }
}

/**
 * A text that is open while its tailnet is logged out of and in to. The real kernel does both and stores what comes of
 * it, here above all another revision of the network. Only the network bridge is a fake.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = MokeApplication::class, shadows = [PreviewTestStorage::class, CountedAccess::class])
class LoginSaveTest {
    private val app = ApplicationProvider.getApplicationContext<MokeApplication>()
    private val network = NetworkEntry(name = "Private-" + UUID.randomUUID().toString().take(8), kind = NetworkKind.TAILSCALE)
    private val host = Host(host = "document.example", username = "dev", password = "devpass", networkId = network.id)
    private val home: File = Files.createTempDirectory("moke-login").toFile()
    private val relay = Relay()
    private lateinit var vm: MokeViewModel
    private val state get() = vm.fileViewerState.value

    @Before fun bridge() {
        HeldSave.reset()
        CountedAccess.asked.set(0)
        val kernel = app.kernelHost
        kernel.netRequests = NetHost(app, kernel.scope, kernel::networkPathChanged, bridge = object : NetHostTest.Bridge() {
            override fun stop(instance: String) = Unit
            override fun leases(instance: String) = 0L
            override fun resolve(instance: String, target: String) = target
            override fun status(instance: String) = """{"state":"Running","keyExpiry":0,"haveNodeKey":true,"leases":0}"""
            override fun openDial(instance: String, fileRoot: String?) = relay.ticket
        }, home = { home }, snapshot = { "{}" }, observe = {}, evicted = kernel::evicted)
        // Stored records outlive a test, and only so many tailnets can be stored.
        runBlocking {
            app.maintenance?.join()
            (app.networkStore.state.first { it is ListState.Ready } as ListState.Ready).items.filter { it.kind == NetworkKind.TAILSCALE }
                .forEach { ended { app.kernelStores.submit(StoreEdit.NetworkDelete(it.summary().routeSpec())) } }
        }
        vm = MokeViewModel(app)
    }

    @After fun finish() {
        vm.closeFiles()
        relay.close()
        finishTerminalApplication(timeoutMs = 20_000L)
        home.deleteRecursively()
    }

    private suspend fun until(done: suspend () -> Boolean) = withTimeout(20_000) {
        while (!done()) { shadowOf(Looper.getMainLooper()).idle(); yield() }
    }
    private suspend fun <T> ended(run: suspend () -> T): T = coroutineScope {
        val running = async(start = CoroutineStart.UNDISPATCHED) { run() }
        until { running.isCompleted }
        running.await()
    }
    private suspend fun target(): EffectiveTarget = checkNotNull(app.fileRoute(host.id).target)
    private suspend fun stored() = network.copy(revision = checkNotNull(target().network).revision)

    private suspend fun login(first: Boolean = false) {
        assertTrue(ended { vm.loginTailnet(if (first) network else stored(), "", editing = !first) } is Saved)
        until { vm.networkLive.value.phase(network.id) in setOf(TailnetPhase.LOGGED_IN, TailnetPhase.ACTIVE) && vm.loginFlows.value.isEmpty() }
    }
    private suspend fun logout() = assertTrue(ended { vm.logoutTailnet(stored()) } is Saved)

    /** Out and in again: the same place by every setting there is, and yet not the same target. */
    private suspend fun loginAgain() {
        val before = target()
        logout()
        login()
        val after = target()
        assertNotEquals(before.network?.revision, after.network?.revision)
        assertEquals(before.copy(network = null), after.copy(network = null))
        assertFalse(sameConnectionTarget(before, after))
    }

    private suspend fun open(on: Host) {
        assertTrue(app.kernelStores.putHost(on, false) is Saved)
        vm.openFiles(on.summary())
        until { vm.filesState.value.let { it.path.isNotEmpty() && !it.loading } }
    }
    private suspend fun document(on: Host) {
        open(on)
        vm.openFileViewer(vm.filesState.value.entries.single { it.name == "doc" })
        until { state.content != null }
        vm.setFileViewerDocMode(DocViewMode.EDIT)
    }
    private fun type() = vm.updateFileViewerEditorState(state.savedCount, true, true, false)
    private fun save(body: String) {
        // A save that was shown ends the edit.
        vm.setFileViewerDocMode(DocViewMode.EDIT)
        type()
        vm.saveFileViewerText(body)
    }
    private suspend fun asked(): HeldSave.Asked {
        var asked: HeldSave.Asked? = null
        until { asked = HeldSave.saves.tryReceive().getOrNull(); asked != null }
        return checkNotNull(asked)
    }
    private val elsewhere get() = app.localized(R.string.sftp_save_stopped, app.localized(R.string.sftp_save_other_target))

    @Test(timeout = 90_000)
    @Config(shadows = [PreviewTestStorage::class, HeldSave::class])
    fun aDraftIsSavedAfterALogin(): Unit = runBlocking {
        login(first = true)
        document(host)
        val opened = HeldSave.reader
        loginAgain()
        until { vm.filesPaused }
        save("B\n")
        val asked = asked()
        assertNotSame(opened, asked.page)
        asked.end.complete(SaveResult.Committed(HeldSave.opened))
        until { !state.saving }
        assertEquals("" to "", state.saveError to state.error)
        assertEquals(1, state.savedCount)
        vm.fileViewerSavedShown(1)

        // What is not known to come from that server is not taken there: the login may be to another account.
        assertNull(ended { vm.downloadFileForExternalApp("/doc", "doc", state.origin) })
        assertEquals(app.localized(R.string.viewer_other_target), state.error)
        vm.clearFileViewerSaveError()
        // The text is read again from its server only. What is read is from where the page leads now.
        vm.setFileViewerDocMode(DocViewMode.SOURCE)
        vm.refreshFileViewer()
        until { !state.refreshing }
        assertEquals("" to "", state.saveError to state.error)
        assertEquals(HostKeys("SHA256:first", null), HeldSave.server)
        assertTrue(sameConnectionTarget(checkNotNull(state.origin), target()))

        // The listing is of the login before. Coming back to it loads it again.
        vm.closeFileViewer()
        assertTrue(vm.filesPaused)
        val before = vm.filesState.value.entries
        assertTrue(ended { vm.filesResumeForRecovery(host.id) })
        until { vm.filesState.value.let { it.path.isNotEmpty() && !it.loading } }
        assertEquals(app.localized(R.string.files_listing_elsewhere), vm.networkNotice.value)
        assertFalse(vm.filesPaused)
        assertNotEquals(before, vm.filesState.value.entries)
    }

    @Test(timeout = 90_000)
    @Config(shadows = [PreviewTestStorage::class, HeldSave::class])
    fun onlyATextIsReadAgainAfterALogin(): Unit = runBlocking {
        login(first = true)
        document(host)
        vm.setFileViewerDocMode(DocViewMode.SOURCE)
        val shown = state.content
        loginAgain()
        until { vm.filesPaused }
        for (read in listOf<suspend () -> Any?>(
            { vm.loadFileViewerTail() }, { vm.downloadFileForExternalApp("/doc", "doc", state.origin) },
        )) {
            HeldSave.reader = null
            ended { read() }
            until { !state.loading && !state.refreshing }
            assertEquals(app.localized(R.string.viewer_other_target), state.saveError)
            assertSame(shown, state.content)
            assertNull(HeldSave.reader)
            vm.clearFileViewerSaveError()
        }
        vm.refreshFileViewer()
        until { !state.refreshing }
        assertEquals("" to "", state.saveError to state.error)
        assertNotSame(shown, state.content)
        assertEquals(HostKeys("SHA256:first", null), HeldSave.server)
        // What was read just now can be handed on from there.
        assertNotNull(ended { vm.downloadFileForExternalApp("/doc", "doc", state.origin) })
    }

    @Test(timeout = 90_000)
    @Config(shadows = [PreviewTestStorage::class, HeldSave::class])
    fun nothingElseIsLetPassWithALogin(): Unit = runBlocking {
        login(first = true)
        val proxy = NetworkEntry(name = "Proxy-" + network.name, proxyHost = "proxy.example")
        assertTrue(app.kernelStores.putNetwork(proxy, false) is Saved)
        suspend fun refused(on: Host, change: suspend () -> Unit) {
            document(on)
            change()
            save("B\n")
            until { !state.saving }
            assertEquals(elsewhere, state.saveError)
            assertTrue(state.dirty && HeldSave.saves.tryReceive().isFailure)
            vm.closeFiles()
        }
        refused(host) {
            loginAgain()
            assertTrue(app.kernelStores.putHost(host.copy(port = 2222), true) is Saved)
        }
        assertTrue(app.kernelStores.putHost(host, true) is Saved)
        // Its server is not known, so a login is one change too many.
        HeldSave.key = ""
        refused(host.copy(id = host.id + "-2")) { loginAgain() }
        HeldSave.key = "SHA256:first"
        // The revision of a proxy says that the proxy was changed.
        refused(host.copy(id = host.id + "-3", networkId = proxy.id)) {
            assertTrue(ended { app.kernelStores.putNetwork(proxy.copy(password = "another"), true) } is Saved)
        }
        refused(host.copy(id = host.id + "-4")) {
            // The address of the control server can be changed only while nobody is logged in.
            logout()
            val changed = ended { app.kernelStores.putNetwork(stored().copy(controlUrl = "https://control.example"), true) }
            assertTrue(changed.toString(), changed is Saved)
        }
    }

    /** Against disposable servers, reached through the bridge under one address. */
    @Test(timeout = 120_000)
    fun aLoginLeadsBackToTheServerOfTheTextOnly(): Unit = runBlocking {
        val servers = listOf("MOKE_SSH_IT", "MOKE_SSH_IT_JUMP").map { System.getenv(it) }
        assumeTrue(servers.all { it != null })
        val name = "login-${UUID.randomUUID()}.txt"
        login(first = true)
        withTrustedHostKey(KnownHosts.idOf(host.host, host.port, network.id)) {
            relay.server = servers[0]
            open(host)
            assertEquals("", vm.filesState.value.error)
            assertTrue(ended { vm.filesCreateFile(name, vm.filesState.value.origin) })
            suspend fun saved(body: String, count: Int) {
                save(body)
                until { !state.saving }
                assertEquals("" to "", state.saveError to state.error)
                assertEquals(count, state.savedCount)
                vm.fileViewerSavedShown(count)
            }
            saved("first\n", 1)
            loginAgain()
            saved("second\n", 2)

            // Now another machine is at the address, with the same account, file and password.
            loginAgain()
            relay.server = servers[1]
            val other = Host(host = servers[1].substringBeforeLast(':'), port = servers[1].substringAfterLast(':').toInt(), username = "dev", password = "devpass")
            assertTrue(app.kernelStores.putHost(other, false) is Saved)
            withTrustedHostKey(KnownHosts.idOf(other.host, other.port)) {
                KernelFiles(other.summary(), null, app).use { there ->
                    val made = ended { there.createEmptyFile(ended { there.homePath() }, name) }.first.path
                    try {
                        val asked = CountedAccess.asked.get()
                        val dials = relay.dials.size
                        save("third\n")
                        until { !state.saving }
                        assertEquals(app.localized(R.string.sftp_save_stopped, app.localized(R.string.sftp_save_other_key)), state.saveError)
                        assertTrue(state.dirty)
                        assertEquals(listOf(servers[1]), relay.dials.drop(dials))
                        assertEquals("nothing to log in with was asked for", asked, CountedAccess.asked.get())
                        val content = ended { there.inspectAndRead(made, server = null) } as RemoteFileContent.Text
                        assertEquals("", content.decoded.text)

                        // The right one is back, and so is the way there.
                        relay.server = servers[0]
                        saved("third\n", 3)
                        assertTrue(CountedAccess.asked.get() > asked)
                    } finally {
                        ended { there.deleteEntry(made, isDir = false, isLink = false) }
                    }
                }
            }
            vm.setFileViewerDocMode(DocViewMode.SOURCE)
            loginAgain()
            relay.server = servers[1]
            vm.refreshFileViewer()
            until { !state.refreshing }
            assertEquals(app.localized(R.string.sftp_save_other_key), state.saveError)
            relay.server = servers[0]
            vm.refreshFileViewer()
            until { !state.refreshing }
            assertEquals("", state.saveError)
            assertEquals("third\n", (state.content as RemoteFileContent.Text).decoded.text)
            vm.closeFileViewer()
            ended { vm.filesResumeForRecovery(host.id) }
            until { vm.filesState.value.let { it.path.isNotEmpty() && !it.loading } }
            assertTrue(ended { vm.filesDelete(vm.filesState.value.entries.single { it.name == name }) })
        }
    }

    /** The local end of a dial: a SOCKS server that leads to [server], whatever address is asked for. */
    private class Relay : AutoCloseable {
        private val local = ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))
        private val sockets = CopyOnWriteArrayList<Socket>()
        val ticket = """{"addr":"127.0.0.1:${local.localPort}","username":"user","password":"pass"}"""
        val dials = CopyOnWriteArrayList<String>()
        @Volatile var server = ""

        init {
            thread(isDaemon = true) {
                while (true) {
                    val peer = try { local.accept() } catch (_: IOException) { return@thread }
                    sockets += peer
                    thread(isDaemon = true) { try { serve(peer) } catch (_: IOException) { peer.close() } }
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
            skip(2)
            val to = server
            dials += to
            val there = Socket(to.substringBeforeLast(':'), to.substringAfterLast(':').toInt()).also { sockets += it }
            output.write(byteArrayOf(5, 0, 0, 1, 0, 0, 0, 0, 0, 0))
            thread(isDaemon = true) {
                try { there.getInputStream().copyTo(output) } catch (_: IOException) { /* The dial was dropped. */ } finally { peer.close() }
            }
            try { input.copyTo(there.getOutputStream()) } finally { there.close() }
        }

        override fun close() {
            local.close()
            sockets.forEach { it.close() }
        }
    }
}
