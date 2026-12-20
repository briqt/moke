package com.briqt.moke.terminal

import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import com.briqt.moke.MokeApplication
import com.briqt.moke.R
import com.briqt.moke.core.uniffi.NetworkCleanupResult
import com.briqt.moke.core.uniffi.NetworkFailure
import com.briqt.moke.core.uniffi.StoreEdit
import com.briqt.moke.core.uniffi.StoreStatus
import com.briqt.moke.data.Host
import com.briqt.moke.data.NetworkEntry
import com.briqt.moke.data.NetworkKind
import com.briqt.moke.data.StoreResult.Saved
import com.briqt.moke.data.routeSpec
import com.briqt.moke.data.summary
import com.briqt.moke.localized
import com.briqt.moke.net.NetHost
import com.briqt.moke.net.NetHostTest
import com.briqt.moke.net.RecoveryKind
import com.briqt.moke.ui.PreviewTestStorage
import com.briqt.moke.ui.finishTerminalApplication
import com.briqt.moke.ui.networkPrepared
import kotlinx.coroutines.*
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = MokeApplication::class, shadows = [PreviewTestStorage::class])
class KernelNetworkTest {
    private val app get() = ApplicationProvider.getApplicationContext<MokeApplication>()
    private val network = NetworkEntry(name = "Private-" + java.util.UUID.randomUUID().toString().take(8), kind = NetworkKind.TAILSCALE)
    private val target = Host(host = "target", username = "user", networkId = network.id)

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
            screen.frame(1, 0, 0f, -1, -1, -1, -1, null, null)?.let { screen.displayed(it) }
            screen.visibleText(0).contains(app.localized(R.string.net_err_name_not_found, network.name))
        }
        val result = async { app.kernelStores.submit(StoreEdit.NetworkLogout(network.summary().routeSpec(), null)) }
        until { result.isCompleted && app.sessions.get(tab.id) == null }
        assertEquals(NetworkCleanupResult.Cleared(true), result.await().cleanup)
        assertEquals(network.id, withTimeout(3000) { stopped.await() })
        assertEquals(network.id, bridge.calls["logout"])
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
}
