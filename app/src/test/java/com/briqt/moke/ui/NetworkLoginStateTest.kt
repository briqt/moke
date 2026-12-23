package com.briqt.moke.ui

import android.os.Looper
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.test.core.app.ApplicationProvider
import com.briqt.moke.MokeApplication
import com.briqt.moke.R
import com.briqt.moke.core.uniffi.HostAnswer
import com.briqt.moke.core.uniffi.StoreEdit
import com.briqt.moke.core.uniffi.TransferCall
import com.briqt.moke.data.Host
import com.briqt.moke.data.ListState
import com.briqt.moke.data.NetworkEntry
import com.briqt.moke.data.NetworkKind
import com.briqt.moke.data.NetworkSummary
import com.briqt.moke.data.StoreResult.Saved
import com.briqt.moke.data.routeSpec
import com.briqt.moke.data.summary
import com.briqt.moke.localized
import com.briqt.moke.net.ConnectCheck
import com.briqt.moke.net.NetHost
import com.briqt.moke.net.NetHostTest
import com.briqt.moke.net.NetworkStates
import com.briqt.moke.net.RecoveryKind
import com.briqt.moke.net.connectCheck
import com.briqt.moke.net.networkRecovery
import com.briqt.moke.net.settledConnectCheck
import com.briqt.moke.terminal.sftp.KernelFiles
import com.briqt.moke.terminal.sftp.TransferDocuments
import com.briqt.moke.terminal.sftp.TransferHost
import com.briqt.moke.terminal.sftp.TransferMessages
import java.io.File
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** The real kernel runs the logins; only the network bridge is a fake. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = MokeApplication::class, shadows = [PreviewTestStorage::class])
class NetworkLoginStateTest {
    private val app get() = ApplicationProvider.getApplicationContext<MokeApplication>()
    private val network = NetworkEntry(name = "Private-" + java.util.UUID.randomUUID().toString().take(8), kind = NetworkKind.TAILSCALE)
    private val known = network.copy(id = network.id + "-2", name = network.name + "-2")
    private val target = Host(host = "target", username = "user", networkId = network.id)
    private val home: File = Files.createTempDirectory("moke-login").toFile()
    private val markers = File(home, "tailnet-login")
    private val pages = ViewModelStore()

    private inner class Node : NetHostTest.Bridge() {
        val started = AtomicInteger()
        val samples = MutableStateFlow(0)
        val asked = AtomicInteger()
        /** A session holds the node, which is logged in: it cannot be stopped. */
        @Volatile var inUse = false
        @Volatile var refusesKey = false
        override fun startNode(config: String) { started.incrementAndGet() }
        override fun stop(instance: String) { if (inUse) throw Exception("""{"code":"BUSY","detail":"leases"}""") }
        override fun status(instance: String): String {
            samples.value++
            val state = if (inUse) "Running" else "NeedsLogin"
            return """{"state":"$state","keyExpiry":0,"haveNodeKey":$inUse,"leases":${if (inUse) 1 else 0}}"""
        }
        override fun leases(instance: String) = if (inUse) 1L else 0L
        override fun loginUrl(instance: String): String {
            asked.incrementAndGet()
            if (refusesKey) throw Exception("""{"code":"REGISTRATION_REFUSED","detail":""}""")
            return PAGE
        }
    }
    private val node = Node()

    @Before fun bridge() {
        val host = app.kernelHost
        host.netRequests = NetHost(app, host.scope, host::networkPathChanged, bridge = node,
            home = { home }, snapshot = { "{}" }, observe = {}, evicted = host::evicted)
        // Stored records outlive a test, and only so many tailnets can be stored.
        runBlocking {
            app.maintenance?.join()
            (app.networkStore.state.first { it is ListState.Ready } as ListState.Ready).items
                .filter { it.kind == NetworkKind.TAILSCALE }.forEach { remove(it.summary()) }
        }
    }

    @After fun finish() {
        node.inUse = false
        pages.clear()
        runBlocking { for (each in listOf(network, known)) remove(each.summary()) }
        finishTerminalApplication(timeoutMs = 20_000L)
        home.deleteRecursively()
    }

    private suspend fun remove(entry: NetworkSummary) = coroutineScope {
        val deletion = async { app.kernelStores.submit(StoreEdit.NetworkDelete(entry.routeSpec())) }
        until { deletion.isCompleted }
    }

    private suspend fun until(done: suspend () -> Boolean) = withTimeout(12_000) {
        while (!done()) {
            shadowOf(Looper.getMainLooper()).idle()
            yield()
        }
    }

    private fun page() = ViewModelProvider(pages, ViewModelProvider.AndroidViewModelFactory(app))[MokeViewModel::class.java]

    @Test(timeout = 40_000)
    fun aLoginOutlivesThePageThatBeganIt(): Unit = runBlocking {
        val first = page()
        val saved = first.loginTailnet(network, "", editing = false)
        assertTrue(saved.toString(), saved is Saved)
        until { first.loginPages.value.isNotEmpty() }
        val waiting = first.loginPages.value.single()
        assertEquals(PAGE, first.autoLoginUrl(waiting))

        pages.clear()
        val second = page()
        assertNotSame(first, second)
        // The state is there at once, and the page does not open by itself again.
        assertEquals(listOf(waiting), second.loginPages.value)
        assertEquals(TailnetPhase.WAITING_BROWSER, second.networkLive.value.phase(network.id))
        assertNull(second.autoLoginUrl(waiting))
        assertEquals(PAGE, second.loginUrlAgain(network.id))
        assertEquals(1, node.asked.get())
        val shown = listOf(second.loginPages, second.loginFlows, second.networkLive, app.networkStates.networks)
        assertFalse(shown.any { PAGE in it.value.toString() })

        second.cancelLogin(network)
        until { second.loginPages.value.isEmpty() && second.loginFlows.value.isEmpty() }
        assertNull(second.loginUrlAgain(network.id))
    }

    /** The address was on its way when the login ended: no browser opens for it. */
    @Test(timeout = 40_000)
    fun anEndedLoginHandsOutNoPage(): Unit = runBlocking {
        val vm = page()
        val states = app.networkStates.networks
        val ends = listOf(
            { vm.cancelLogin(network) },
            {
                // Not from here, but it shows already.
                val attempt = checkNotNull(states.value?.get(network.id)?.login).attempt
                checkNotNull(app.kernelHost.networkBindings.value).kernel.networkLoginCancel(network.id, attempt)
                while (states.value?.get(network.id)?.login != null) Thread.onSpinWait()
            },
        )
        for ((round, end) in ends.withIndex()) {
            assertTrue(vm.loginTailnet(network, "", editing = round > 0) is Saved)
            until { vm.loginPages.value.isNotEmpty() }
            var late: Deferred<String?>
            do late = async(start = CoroutineStart.UNDISPATCHED) { vm.loginUrlAgain(network.id) } while (late.isCompleted)
            end()
            assertNull(late.await())
            until { vm.loginPages.value.isEmpty() }
        }
    }

    /** Before that, a key the control server refuses says so too. */
    @Test(timeout = 40_000)
    fun aNewKeyHeldUpByASessionSaysToCloseIt(): Unit = runBlocking {
        val vm = page()
        node.refusesKey = true
        assertTrue(vm.loginTailnet(network, "key-0", editing = false) is Saved)
        until { vm.loginFlows.value[network.id]?.error != null }
        assertEquals(app.localized(R.string.net_err_registration_refused, network.name), vm.loginFlows.value[network.id]?.error)

        node.refusesKey = false
        node.inUse = true
        assertTrue(vm.loginTailnet(network, "", editing = true) is Saved)
        until { vm.networkLive.value.phase(network.id) == TailnetPhase.ACTIVE }
        assertTrue(vm.loginTailnet(network, "key-1", editing = true) is Saved)
        until { vm.loginFlows.value[network.id]?.error != null }
        assertEquals(app.localized(R.string.net_err_in_use, network.name), vm.loginFlows.value[network.id]?.error)
        vm.cancelLogin(network)
        until { vm.loginFlows.value.isEmpty() }
    }

    @Test(timeout = 40_000)
    fun everyConnectionAsksBeforeItDials(): Unit = runBlocking {
        // Stored first: the kernel clears the marker of a network it does not know.
        assertTrue(app.kernelStores.putNetwork(known, false) is Saved)
        assertTrue(app.kernelStores.putHost(target.copy(id = target.id + "-2", networkId = known.id), false) is Saved)
        assertTrue(markers.mkdirs())
        File(markers, known.id).writeText("1")
        assertEquals(ConnectCheck.Ok, app.connectCheck(target.id + "-2"))
        assertTrue(markers.deleteRecursively())

        assertTrue(app.kernelStores.putNetwork(network, false) is Saved)
        assertTrue(app.kernelStores.putHost(target, false) is Saved)
        // Something else in place of the directory: whether a login marker is there cannot be told.
        assertTrue(markers.createNewFile())
        // Not knowing is not the same as not being logged in, and is nobody's reason to give up.
        assertEquals(ConnectCheck.Checking, app.connectCheck(target.id))
        val vm = page()
        until { vm.networks.value.any { it.id == network.id } && (vm.hostsState.value as? ListState.Ready)?.items.orEmpty().any { it.id == target.id } }
        assertEquals(ConnectCheck.Checking, app.settledConnectCheck(target.id, limitMs = 200))
        assertNotEquals(false, vm.networkLive.value.loggedIn[network.id])

        // Who asked too early waits and then goes on by itself.
        val early = async(start = CoroutineStart.UNDISPATCHED) { app.settledConnectCheck(target.id, limitMs = 30_000) }
        // By now it was answered as well, and still nobody can tell.
        repeat(5) {
            assertEquals(ConnectCheck.Checking, app.connectCheck(target.id))
            shadowOf(Looper.getMainLooper()).idle()
        }
        assertFalse(early.isCompleted)
        assertTrue(markers.delete())
        until { early.isCompleted }
        assertEquals(ConnectCheck.NeedsLogin(network.summary(), expired = false), early.await())
        assertTrue(vm.preflight(target.summary()) is MokeViewModel.Preflight.NeedsLogin)
        val tab = checkNotNull(app.sessions.get(vm.openSession(target.summary())))
        assertEquals(RecoveryKind.LOGIN_NETWORK, tab.recovery.value?.kind)
        val saved = app.sessions.storedRouteOf(target.id)
        val files = KernelFiles(target.summary(), null, app, network.summary(), saved.epoch)
        val refused = runCatching { files.ensureConnected() }.exceptionOrNull()
        assertEquals(RecoveryKind.LOGIN_NETWORK, refused?.networkRecovery()?.kind)
        files.close()
        val attempt = TransferCall.Attempt(1uL, "task", 1uL, target.id, false, "", "", "")
        val strings = TransferMessages(app)
        val answer = TransferHost(app, TransferDocuments(app.contentResolver, strings) {}, strings, null).answer(attempt, { true }) {}
        assertTrue(answer.toString(), answer is HostAnswer.Failure)
        assertEquals(0, node.started.get())
    }

    @Test(timeout = 40_000)
    fun nodesAreSampledForVisiblePagesOnly(): Unit = runBlocking {
        val foreground = MutableStateFlow(true)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val states = NetworkStates(app.kernelHost, scope, foreground)
            val watching = suspend { on: Boolean -> withTimeout(5_000) { states.watching.first { it == on } } }
            assertFalse(states.watching.value)
            states.watch(true)
            states.watch(true)
            watching(true)
            states.watch(false)
            foreground.value = false
            watching(false)
            foreground.value = true
            // One of the two pages is still there.
            watching(true)
            states.watch(false)
            watching(false)
        } finally {
            scope.cancel()
        }
    }

    private companion object { const val PAGE = "https://login.example/a-secret" }
}
