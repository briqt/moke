package com.briqt.moke.sync

import com.briqt.moke.data.kernel.HostRestore
import androidx.test.core.app.ApplicationProvider
import com.briqt.moke.MokeApplication
import com.briqt.moke.core.uniffi.Block
import com.briqt.moke.core.uniffi.StoreCall
import com.briqt.moke.core.uniffi.StoreReply
import com.briqt.moke.data.*
import com.briqt.moke.data.kernel.RecordUpdates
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
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = MokeApplication::class, shadows = [PreviewTestStorage::class])
class RestoreBindingTest {
    @org.junit.Before fun isolateStorage() = com.briqt.moke.ui.finishTerminalApplication()

    @After fun finish() = finishTerminalApplication()

    @Test(timeout = 20_000) fun retiredKeyWriteStillPrecedesTheHostDependencyCheck(): Unit = runBlocking {
        val app = ApplicationProvider.getApplicationContext<MokeApplication>()
        val stores = app.kernelStores
        val writing = CompletableDeferred<Unit>()
        val reading = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val key = KeyEntry(id = "k", name = "key", privateKeyPem = "first")
        val host = Host(id = "h", authType = AuthType.KEY, keyId = key.id)
        val bundle = SyncBundle(BundleMeta("1", "android", "", ""), listOf(host), emptyList(),
            emptyList(), emptyList(), emptyMap(), emptyMap(), null, listOf(key))
        val updates = object : RecordUpdates by stores {
            override suspend fun restoreHosts(transform: HostRestore) = coroutineScope {
                val view = async(start = CoroutineStart.UNDISPATCHED) { stores.restoreHosts(transform) }
                reading.complete(Unit)
                view.await()
            }
        }
        val ops = object : SyncController.Ops {
            override suspend fun <T> withStoreLock(block: suspend () -> T) = app.storeMutex.withLock { block() }
            override suspend fun resetTailnetIdentity(entry: NetworkEntry): Nothing = error("no cleanup")
            override suspend fun deleteNetwork(entry: NetworkEntry): Nothing = error("no cleanup")
            override suspend fun hasLoggedIn(entry: NetworkEntry) = false
            override fun refreshNetworks() {}
            override fun defaultDeviceName() = ""
        }
        val controller = SyncController(app, app.syncConfigStore, app.hostStore, app.keyStore, app.networkStore,
            app.settingsStore, app.knownHosts, updates, ops)
        withTimeout(12_000) {
            app.storeMutex.withLock {
                assertTrue(stores.updateHosts { emptyList() })
                assertTrue(stores.updateKeys { listOf(key) })
                assertTrue(stores.updateNetworks { emptyList() })
            }
            val plan = controller.plan(bundle, checkNotNull(controller.localState()), setOf(RestoreCategory.HOSTS), RestoreMode.MERGE)
            assertEquals(host.id, checkNotNull(plan.hosts).result.single().id)
            app.kernelHost.storeRequests = object : KernelHost.StoreRequests {
                override suspend fun answer(request: StoreCall, authorize: () -> Boolean): StoreReply {
                    if (request is StoreCall.Write && request.name == Block.KEYS) {
                        writing.complete(Unit)
                        withTimeout(8_000) { release.await() }
                    }
                    return app.legacyBlobs.answer(request, authorize)
                }
            }
            val save = launch {
                app.storeMutex.withLock { stores.putKey(key.copy(privateKeyPem = "second"), true, key) }
            }
            val restore = try {
                writing.await()
                save.cancelAndJoin()
                val pending = async(Dispatchers.Default) { controller.apply(plan, bundle) }
                reading.await()
                pending
            } finally {
                release.complete(Unit)
            }
            val result = restore.await()
            assertEquals("second", (app.keyStore.state.first() as ListState.Ready).items.single().privateKeyPem)
            assertTrue(app.hostStore.hosts.first().isEmpty())
            assertEquals(StepOutcome.Skipped(StepReason.DEPENDENCY), result.outcomes[RestoreCategory.HOSTS])
        }
    }
}
