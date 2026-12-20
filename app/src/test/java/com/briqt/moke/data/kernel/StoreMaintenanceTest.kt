package com.briqt.moke.data.kernel

import androidx.test.core.app.ApplicationProvider
import com.briqt.moke.MokeApplication
import com.briqt.moke.core.uniffi.NetworkCleanupResult
import com.briqt.moke.core.uniffi.StoreEdit
import com.briqt.moke.core.uniffi.StoreStatus
import com.briqt.moke.data.*
import com.briqt.moke.ui.PreviewTestStorage
import com.briqt.moke.ui.finishTerminalApplication
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = MokeApplication::class, shadows = [PreviewTestStorage::class])
class StoreMaintenanceTest {
    @After fun finish() = finishTerminalApplication()

    @Test(timeout = 20_000) fun maintenanceAndIdentityChangesUseTheCommittedRecords(): Unit = runBlocking {
        val app = ApplicationProvider.getApplicationContext<MokeApplication>()
        val stores = app.kernelStores
        val network = NetworkEntry(id = "n", name = "network", kind = NetworkKind.TAILSCALE)
        val source = Host(id = "a", privateKeyPem = "inline", passphrase = " p ", networkId = network.id,
            loginCommand = "tmux attach-session -t '$3'", persistence = SessionPersistence.TMUX, tmuxSessionName = "old")
        withTimeout(12_000) {
            app.maintenance?.join()
            assertTrue(stores.updateKeys { emptyList() })
            assertTrue(stores.updateHosts { listOf(source) })
            assertTrue(stores.updateNetworks { listOf(network) })
            assertEquals(StoreStatus.SAVED, stores.maintain().status)
            val host = app.hostStore.hosts.first().single()
            assertEquals("", host.loginCommand)
            assertEquals("", host.privateKeyPem)
            assertEquals(deterministicKeyId("inline", " p "), host.keyId)
            val cancelled = mutableListOf<String>()
            val lifetime = SupervisorJob()
            app.kernelHost.networkActions.register(CoroutineScope(lifetime)) { cancelled.add(it) }
            try {
                val prepared = (stores.prepareNetwork(network.summary()) as StoreResult.Saved).value
                assertEquals(1uL, prepared.epoch)
                assertEquals(2, prepared.revision)
                assertTrue(cancelled.isEmpty())
                assertEquals("", app.hostStore.hosts.first().single().tmuxSessionName)
                val deletion = async { stores.submit(StoreEdit.NetworkDelete(network.summary().routeSpec())) }
                while (!deletion.isCompleted) {
                    shadowOf(app.mainLooper).idle()
                    yield()
                }
                val result = deletion.await()
                assertEquals(StoreStatus.SAVED, result.status)
                assertEquals(NetworkCleanupResult.Absent, result.cleanup)
                assertEquals(listOf("n"), cancelled)
                assertTrue((app.networkStore.state.first() as ListState.Ready).items.isEmpty())
                assertTrue(checkNotNull(stores.view()).epochs.getValue("n") > prepared.epoch)
            } finally {
                lifetime.cancel()
            }
        }
    }
}
