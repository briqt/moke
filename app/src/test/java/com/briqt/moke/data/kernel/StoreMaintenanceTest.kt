package com.briqt.moke.data.kernel

import androidx.test.core.app.ApplicationProvider
import com.briqt.moke.MokeApplication
import com.briqt.moke.core.uniffi.Block
import com.briqt.moke.core.uniffi.NetworkCleanupResult
import com.briqt.moke.core.uniffi.ReadState
import com.briqt.moke.core.uniffi.StoreCall
import com.briqt.moke.core.uniffi.StoreEdit
import com.briqt.moke.core.uniffi.StoreReply
import com.briqt.moke.core.uniffi.StoreStatus
import com.briqt.moke.data.*
import com.briqt.moke.terminal.KernelHost
import com.briqt.moke.ui.PreviewTestStorage
import com.briqt.moke.ui.finishTerminalApplication
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.withLock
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

    @Test(timeout = 20_000) fun rejectedRemovalReleasesTheStoreLockWhileReloadKeepsFailing(): Unit = runBlocking {
        val app = ApplicationProvider.getApplicationContext<MokeApplication>()
        val stores = app.kernelStores
        val network = NetworkEntry(id = "n", name = "proxy")
        val reloading = CompletableDeferred<Unit>()
        val recover = CompletableDeferred<Unit>()
        withTimeout(12_000) {
            app.maintenance?.join()
            assertTrue(stores.updateNetworks { listOf(network) })
            loseNetworkWrites(app, reloading, recover)
            val deletion = async {
                app.storeMutex.withLock { stores.retireNetwork(network.summary(), delete = true) }
            }
            try {
                while (!reloading.isCompleted) {
                    shadowOf(app.mainLooper).idle()
                    yield()
                }
                withTimeout(3_000) {
                    assertEquals(StoreResult.Failed(StoreFailure.IO), deletion.await())
                    val cancelled = CompletableDeferred<String>()
                    app.kernelHost.networkActions.register(this) { cancelled.complete(it) }
                    val retry = app.storeMutex.withLock { stores.retireNetwork(network.summary(), delete = true) }
                    assertEquals(StoreResult.Failed(StoreFailure.BUSY), retry)
                    assertFalse(cancelled.isCompleted)
                    val key = KeyEntry(id = "other", name = "other", privateKeyPem = "sample")
                    app.storeMutex.withLock { assertTrue(stores.updateKeys { listOf(key) }) }
                }
                // A different operation can now claim this identity.
                app.networks.pauseForRemoval(network.id, 0uL)
                app.networks.resumeAfterRemoval(network.id, 0uL)
                val pending = checkNotNull(stores.view(Block.NETWORKS)).blocks.single()
                assertEquals(ReadState.PENDING, pending.state)
                assertNull(pending.bytes)
                assertFalse(stores.updateNetworks { emptyList() })
            } finally {
                recover.complete(Unit)
            }
            assertEquals(ReadState.VALUES, checkNotNull(stores.view(Block.NETWORKS, wait = true)).blocks.single().state)
            assertEquals(listOf(network), (app.networkStore.state.first() as ListState.Ready).items)
        }
    }

    @Test(timeout = 20_000) fun unknownTailnetAdvanceReleasesTheStoreLockWhileReloadKeepsFailing(): Unit = runBlocking {
        val app = ApplicationProvider.getApplicationContext<MokeApplication>()
        val stores = app.kernelStores
        val network = NetworkEntry(id = "n", name = "network", kind = NetworkKind.TAILSCALE)
        val reloading = CompletableDeferred<Unit>()
        val recover = CompletableDeferred<Unit>()
        withTimeout(12_000) {
            app.maintenance?.join()
            assertTrue(stores.updateNetworks { listOf(network) })
            loseNetworkWrites(app, reloading, recover)
            // The first network write of this removal advances the tailnet revision.
            val deletion = async {
                app.storeMutex.withLock { stores.retireNetwork(network.summary(), delete = true) }
            }
            try {
                while (!reloading.isCompleted) {
                    shadowOf(app.mainLooper).idle()
                    yield()
                }
                withTimeout(3_000) {
                    assertEquals(StoreResult.Failed(StoreFailure.UNKNOWN), deletion.await())
                    val key = KeyEntry(id = "other", name = "other", privateKeyPem = "sample")
                    app.storeMutex.withLock { assertTrue(stores.updateKeys { listOf(key) }) }
                }
                assertEquals(ReadState.PENDING, checkNotNull(stores.view(Block.NETWORKS)).blocks.single().state)
            } finally {
                recover.complete(Unit)
            }
            assertEquals(ReadState.VALUES, checkNotNull(stores.view(Block.NETWORKS, wait = true)).blocks.single().state)
            assertEquals(listOf(network), (app.networkStore.state.first() as ListState.Ready).items)
        }
    }

    /** Network writes lose their receipts and are never applied. Reloads fail until [recover]. */
    private fun loseNetworkWrites(app: MokeApplication, reloading: CompletableDeferred<Unit>, recover: CompletableDeferred<Unit>) {
        app.kernelHost.storeRequests = object : KernelHost.StoreRequests {
            override suspend fun answer(request: StoreCall, authorize: () -> Boolean): StoreReply {
                if (request is StoreCall.Write && request.name == Block.NETWORKS) error("lost receipt")
                if (request is StoreCall.Resolve && request.name == Block.NETWORKS) {
                    val reply = app.legacyBlobs.answer(request, authorize)
                    check(reply == StoreReply.NotApplied)
                    return reply
                }
                if (request is StoreCall.Read && request.name == Block.NETWORKS && !recover.isCompleted) {
                    reloading.complete(Unit)
                    return StoreReply.Unreadable
                }
                return app.legacyBlobs.answer(request, authorize)
            }
        }
    }
}
