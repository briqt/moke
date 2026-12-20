package com.briqt.moke.sync

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.test.core.app.ApplicationProvider
import com.briqt.moke.MokeApplication
import com.briqt.moke.core.uniffi.*
import com.briqt.moke.data.Host
import com.briqt.moke.data.HostStore
import com.briqt.moke.data.KeyEntry
import com.briqt.moke.data.NetworkEntry
import com.briqt.moke.data.StoreResult as EditResult
import com.briqt.moke.data.kernel.LegacyBlobs
import com.briqt.moke.ui.finishTerminalApplication
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = MokeApplication::class)
class KernelSyncTest {
    @get:Rule val tmp = TemporaryFolder()
    private val app get() = ApplicationProvider.getApplicationContext<MokeApplication>()
    @Before fun isolate() = finishTerminalApplication()
    @After fun finish() = finishTerminalApplication()

    @Test fun encryptedBackupRestoresIntoAnotherBinding(): Unit = runBlocking {
        withTimeout(30_000) {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            val host = app.kernelHost
            val original = host.syncRequests
            val sync = KernelSync(app)
            val stores = app.kernelStores
            var name = ""
            var blob = byteArrayOf()
            val config = WebDavConfig("https://example.invalid", "", "")
            host.syncRequests = SyncRequests { call, waiter ->
                if (call !is SyncCall.Dav) return@SyncRequests checkNotNull(original).answer(call, waiter)
                check(!JSONObject(call.config.decodeToString()).has("syncPassword"))
                when (val op = call.op) {
                    DavOp.Ensure, is DavOp.Delete -> SyncReply.Done
                    is DavOp.Create -> { name = op.name; blob = op.bytes; SyncReply.Created }
                    DavOp.List -> SyncReply.Listed(JSONArray().put(JSONObject().put("name", name)
                        .put("size", blob.size)).toString().encodeToByteArray())
                    is DavOp.Get -> { check(name == op.name); SyncReply.Body(blob) }
                }
            }
            suspend fun bind(): HostStore {
                val dir = tmp.newFolder()
                val files = (Block.entries - Block.TRUST).associateWith { block ->
                    PreferenceDataStoreFactory.create(scope = scope) { dir.resolve("$block.preferences_pb") }
                }
                host.storeRequests = LegacyBlobs(files, app.knownHosts, { it }, { it })
                check(sync.testAndSave(config, "backup-password") is SyncOutcome.Ok)
                return HostStore(files.getValue(Block.HOSTS)) { it }
            }
            try {
                bind()
                val key = KeyEntry(id = "key", name = "K", privateKeyPem = "sample-material", passphrase = "sample-pass")
                val network = NetworkEntry(id = "n", name = "N", proxyHost = "proxy")
                val target = Host(id = "target", host = "entry", keyId = key.id, networkId = network.id,
                    authType = com.briqt.moke.data.AuthType.KEY)
                check(stores.putKey(key, false, null) is EditResult.Saved)
                check(stores.putNetwork(network, false) is EditResult.Saved)
                check(stores.putHost(target, false) is EditResult.Saved)
                assertEquals((sync.upload() as SyncOutcome.Ok).value, name)
                assertFalse(blob.toString(Charsets.ISO_8859_1).contains(key.privateKeyPem))
                host.finishApplication()
                val destination = bind()
                val local = Host(id = "local", host = "local")
                check(stores.putHost(local, false) is EditResult.Saved)
                val listed = (sync.list() as SyncOutcome.Ok).value.single()
                val downloaded = (sync.download(listed.name) as SyncOutcome.Ok).value
                val file = (sync.open(downloaded, null) as OpenOutcome.Ready).file
                val categories = RestoreCategory.entries.toSet()
                val old = (sync.plan(file, categories, RestoreMode.REPLACE) as SyncOutcome.Ok).value
                val current = (sync.plan(file, categories, RestoreMode.MERGE) as SyncOutcome.Ok).value
                assertTrue(sync.apply(old).stale)
                assertEquals(listOf(local), destination.hosts.first())
                assertEquals(RestoreOverall.ALL_SUCCEEDED, sync.apply(current).overall)
                assertEquals(setOf("target","local"), destination.hosts.first().map { it.id }.toSet())
                assertEquals("key", destination.hosts.first().single { it.id == "target" }.keyId)
                val retired = listOf("first", "second")
                for (id in retired) {
                    check(stores.putNetwork(NetworkEntry(id = id, name = id), false) is EditResult.Saved)
                }
                val cancelled = java.util.concurrent.CopyOnWriteArrayList<String>()
                host.networkActions.register(scope) { cancelled.add(it) }
                val replace = (sync.plan(file, setOf(RestoreCategory.NETWORKS), RestoreMode.REPLACE) as SyncOutcome.Ok).value
                val applying = async { sync.apply(replace) }
                while (!applying.isCompleted) {
                    shadowOf(app.mainLooper).idle()
                    yield()
                }
                assertEquals(StepOutcome.Committed, applying.await().outcomes[RestoreCategory.NETWORKS])
                assertEquals(retired, cancelled.toList())
                sync.close(file)
            } finally {
                host.finishApplication()
                host.storeRequests = null
                host.syncRequests = original
                scope.coroutineContext.job.cancelAndJoin()
            }
        }
    }
}
