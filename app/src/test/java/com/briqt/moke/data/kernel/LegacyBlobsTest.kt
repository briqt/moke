package com.briqt.moke.data.kernel

import androidx.datastore.preferences.core.*
import androidx.test.core.app.ApplicationProvider
import com.briqt.moke.MokeApplication
import com.briqt.moke.core.uniffi.*
import com.briqt.moke.data.Host
import com.briqt.moke.data.HostStore
import com.briqt.moke.data.KeyEntry
import com.briqt.moke.data.KeyStore
import com.briqt.moke.data.ListState
import com.briqt.moke.data.NetworkEntry
import com.briqt.moke.data.NetworkStore
import com.briqt.moke.data.SettingsStore
import com.briqt.moke.data.StoreResult as EditResult
import com.briqt.moke.data.dataStore
import com.briqt.moke.data.keyDataStore
import com.briqt.moke.data.legacy.fixture
import com.briqt.moke.data.networkDataStore
import com.briqt.moke.data.settingsDataStore
import com.briqt.moke.sync.SyncConfigStore
import com.briqt.moke.sync.SyncSettings
import com.briqt.moke.sync.WebDavConfig
import com.briqt.moke.sync.syncDataStore
import com.briqt.moke.terminal.KnownHosts
import com.briqt.moke.terminal.store
import com.briqt.moke.ui.finishKernelHost
import com.briqt.moke.ui.finishTerminalApplication
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = MokeApplication::class)
class LegacyBlobsTest {
    @org.junit.Before fun isolateStorage() = finishTerminalApplication()

    @org.junit.After fun releaseApplication() = finishTerminalApplication()

    @get:Rule val tmp = TemporaryFolder()
    private val app get() = ApplicationProvider.getApplicationContext<MokeApplication>()
    private val encrypt: (String) -> String = { "sealed:$it" }
    private val decrypt: (String) -> String = { require(it.startsWith("sealed:")); it.removePrefix("sealed:") }

    private suspend fun files(plain: Boolean = false, run: suspend (LegacyBlobs) -> Unit) {
        val dir = tmp.newFolder()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val stores = (Block.entries - Block.TRUST - Block.TRANSFERS).associateWith { name ->
            val suffix = if (plain && name in listOf(Block.HOSTS, Block.NETWORKS, Block.KEYS)) "-plain" else ""
            val file = dir.resolve(name.name.lowercase() + suffix + ".preferences_pb")
            file.writeBytes(fixture(file.name))
            PreferenceDataStoreFactory.create(scope = scope) { file }
        }
        try {
            val known = KnownHosts(app)
            val xml = File(app.applicationInfo.dataDir, "shared_prefs/moke_known_hosts.xml")
            check(known.withRecords { _, save -> save(mapOf("record" to "sample")) } == KnownHosts.SaveResult.DURABLE)
            assertArrayEquals(fixture("trust.xml"), xml.readBytes())
            run(LegacyBlobs(stores, known, encrypt, decrypt))
        } finally {
            scope.coroutineContext.job.cancelAndJoin()
        }
    }

    @Test fun existingFilesGuardEveryConditionalEdit(): Unit = runBlocking {
        withTimeout(15_000) {
            val live = app.legacyBlobs.stores
            for ((name, original) in mapOf(Block.HOSTS to app.dataStore, Block.KEYS to app.keyDataStore,
                Block.NETWORKS to app.networkDataStore, Block.LAYOUT to app.settingsDataStore, Block.SYNC to app.syncDataStore)) {
                assertSame(original, live[name])
            }
            files { adapter ->
                for (name in Block.entries - Block.TRANSFERS) {
                    val old = adapter.answer(StoreCall.Read(name, 1u)) as StoreReply.Present
                    val write = StoreCall.Write(name, 1u, 1u, old.version, old.bytes, null)
                    if (name == Block.TRUST) {
                        app.knownHosts.store("another", "value")
                    } else {
                        val key = when (name) {
                            Block.SYNC -> "config"
                            Block.LAYOUT -> "host_group_order"
                            else -> name.name.lowercase() + "_json"
                        }
                        adapter.stores.getValue(name).edit { it[stringPreferencesKey(key)] = "changed" }
                    }
                    val current = adapter.stores[name]?.data?.first()
                    assertEquals(StoreReply.Conflict, adapter.answer(write))
                    assertEquals(current, adapter.stores[name]?.data?.first())
                    if (name == Block.TRUST) assertEquals("value", app.knownHosts.stored("another"))
                }
            }
        }
    }

    @Test fun cachedReadableCiphertextMustStillOpenAtCommit(): Unit = runBlocking {
        withTimeout(10_000) {
            files { fixture ->
                for (name in listOf(Block.HOSTS, Block.NETWORKS, Block.KEYS, Block.SYNC)) {
                    var canOpen = true
                    var canSeal = true
                    val adapter = LegacyBlobs(fixture.stores, app.knownHosts,
                        { check(canSeal); encrypt(it) }, { check(canOpen); decrypt(it) })
                    val read = StoreCall.Read(name, 1u)
                    val old = adapter.answer(read) as StoreReply.Present
                    val before = adapter.stores.getValue(name).data.first()
                    canOpen = false
                    val bad = adapter.answer(read)
                    val write = StoreCall.Write(name, 1u, 1u, old.version, "[]".encodeToByteArray(), null)
                    if (name == Block.SYNC) {
                        // Not absent, and its version still allows a replacement.
                        bad as StoreReply.Present
                        assertEquals(old.version, bad.version)
                        assertEquals(0, bad.bytes.size)
                        assertTrue(adapter.answer(write.copy(bytes = old.bytes)) is StoreReply.Durable)
                    } else {
                        assertEquals(StoreReply.Unreadable, bad)
                        assertEquals(StoreReply.Unreadable, adapter.answer(write))
                        assertEquals(before, adapter.stores.getValue(name).data.first())
                    }
                    canSeal = false
                    canOpen = true
                    assertEquals(StoreReply.SealFailed, adapter.answer(write.copy(commit = 2u)))
                    assertEquals(before, adapter.stores.getValue(name).data.first())
                }
            }
        }
    }

    @Test fun aBlankListIsNeitherAbsentNorReplaced(): Unit = runBlocking {
        withTimeout(10_000) {
            files { adapter ->
                for (name in listOf(Block.HOSTS, Block.NETWORKS, Block.KEYS)) {
                    val store = adapter.stores.getValue(name)
                    val key = stringPreferencesKey(name.name.lowercase() + "_json")
                    val read = StoreCall.Read(name, 1u)
                    store.edit { it[key] = " " }
                    assertEquals(StoreReply.Unreadable, adapter.answer(read))
                    val version = physicalVersion(" ")
                    val write = StoreCall.Write(name, 1u, 1u, version, "[]".encodeToByteArray(), null)
                    assertEquals(StoreReply.Unreadable, adapter.answer(write))
                    assertEquals(" ", store.data.first()[key])
                    store.edit { it.remove(key) }
                    val absent = adapter.answer(read) as StoreReply.Missing
                    assertTrue(adapter.answer(write.copy(commit = 2u, expected = absent.version)) is StoreReply.Durable)
                }
            }
        }
    }

    @Test fun resolutionOrdersLateWritesAndSealingDrainsTheOwner(): Unit = runBlocking {
        withTimeout(15_000) {
            files { fixture ->
                val entered = CompletableDeferred<Unit>()
                val release = CountDownLatch(1)
                val adapter = LegacyBlobs(fixture.stores, app.knownHosts,
                    { entered.complete(Unit); check(release.await(5, TimeUnit.SECONDS)); encrypt(it) }, decrypt)
                val name = Block.KEYS
                val old = adapter.answer(StoreCall.Read(name, 1u)) as StoreReply.Present
                val edit = StoreCall.Write(name, 1u, 1u, old.version, old.bytes, null)
                assertEquals(StoreReply.NotApplied, adapter.answer(StoreCall.Resolve(name, 1u, 1u)))
                assertEquals(StoreReply.Refused, adapter.answer(edit))
                val writer = launch(Dispatchers.IO) { adapter.answer(edit.copy(commit = 2u)) }
                entered.await()
                val resolve = async(start = CoroutineStart.UNDISPATCHED) { adapter.answer(StoreCall.Resolve(name, 1u, 2u)) }
                val seal = async(start = CoroutineStart.UNDISPATCHED) { adapter.answer(StoreCall.Seal(1u)) }
                writer.cancel()
                try { assertFalse(resolve.isCompleted); assertFalse(seal.isCompleted) } finally { release.countDown() }
                writer.join()
                assertEquals(StoreReply.Sealed, seal.await())
                assertEquals(StoreReply.Refused, resolve.await())
                assertEquals(StoreReply.Refused, adapter.answer(edit.copy(commit = 3u)))
                assertTrue(adapter.answer(StoreCall.Read(name, 2u)) is StoreReply.Present)
            }
        }
    }

    @Test fun oldReaderRoundTripAcrossIndependentBindings(): Unit = runBlocking {
        withTimeout(30_000) {
            for (plain in listOf(true, false)) files(plain) { adapter ->
                val bridge = app.kernelHost
                bridge.storeRequests = adapter
                val stores = app.kernelStores
                try {
                    val snapshot = checkNotNull(stores.view(*(Block.entries - Block.TRANSFERS).toTypedArray()))
                    assertTrue(snapshot.blocks.all { it.state == ReadState.VALUES })
                    val data = adapter.stores
                    val hosts = HostStore(data.getValue(Block.HOSTS), decrypt)
                    assertEquals("inline", hosts.hosts.first().single().privateKeyPem)
                    val initial = snapshot.blocks.single { it.name == Block.HOSTS }
                    assertEquals(0L, hosts.hosts.first().single().lastConnectedAt)
                    val raw = org.json.JSONArray(checkNotNull(initial.bytes).decodeToString())
                    raw.getJSONObject(0).put("future", 123)
                    // Seed an extended record as if written by a newer reader.
                    data.getValue(Block.HOSTS).edit { it[stringPreferencesKey("hosts_json")] = encrypt(raw.toString()) }
                    val fresh = checkNotNull(stores.refresh(Block.HOSTS))
                    assertNotEquals(initial.revision, fresh.revision)
                    val before = data.getValue(Block.LAYOUT).data.first().asMap()
                    val network = NetworkEntry(id = "n", name = " saved ", controlUrl = "")
                    val saved = stores.putNetwork(network, true) as EditResult.Saved
                    assertEquals("saved", saved.value.name)
                    assertTrue(stores.putNetwork(saved.value.copy(deviceName = "new"), true) is EditResult.Saved)
                    val key = KeyEntry(id = "other", name = "other", privateKeyPem = "sample")
                    assertEquals(EditResult.Saved(key), stores.putKey(key, false, null))
                    val original = Host.fromJson(raw.getJSONObject(0))
                    assertTrue(stores.touchHost("a", 42))
                    assertTrue(stores.putHost(original.copy(label = "updated"), true, original) is EditResult.Saved)
                    assertTrue(stores.setLayout(listOf("new"), emptyList(), true))
                    assertTrue(stores.mergeLayout(listOf("new", "next")))
                    assertEquals(StoreStatus.SAVED, stores.submit(StoreEdit.TrustSet("record", "sample", null)).status)
                    assertEquals(42L, hosts.hosts.first().single().lastConnectedAt)
                    assertEquals("updated", hosts.hosts.first().single().label)
                    val doc = data.getValue(Block.HOSTS).data.first()[stringPreferencesKey("hosts_json")]!!
                    assertEquals(123, org.json.JSONArray(decrypt(doc)).getJSONObject(0).getInt("future"))
                    assertEquals("saved", (NetworkStore(data.getValue(Block.NETWORKS), decrypt).state.first() as ListState.Ready).items.single().name)
                    assertEquals(2, (KeyStore(data.getValue(Block.KEYS), decrypt).state.first() as ListState.Ready).items.size)
                    val sync = SyncConfigStore(data.getValue(Block.SYNC), decrypt)
                    val destination = WebDavConfig("sample", "", "changed")
                    val settingsDraft = SyncSettings(destination, "new")
                    assertTrue(stores.saveSync(settingsDraft))
                    assertEquals(1234567890123L, sync.settings.first()?.lastBackupMillis)
                    stores.recordBackup(destination, 6789)
                    stores.recordBackup(destination.copy(directory = "different"), 9000)
                    assertEquals(settingsDraft.copy(lastBackupMillis = 6789), sync.settings.first())
                    assertTrue(stores.clearSync())
                    assertNull(sync.settings.first())
                    assertNull(app.knownHosts.stored("record"))
                    val settings = SettingsStore(tmp.root, data.getValue(Block.LAYOUT))
                    assertEquals(listOf("new", "next"), settings.hostGroupOrder.first())
                    assertTrue(settings.danglingJumpsCleared.first())
                    assertTrue(settings.hostCollapsedGroups.first().isEmpty())
                    val after = data.getValue(Block.LAYOUT).data.first().asMap()
                    for ((k, v) in before) if (k.name !in setOf("host_group_order", "host_collapsed_groups")) assertEquals(v, after[k])
                    for (name in listOf(Block.HOSTS, Block.KEYS, Block.NETWORKS)) {
                        val field = stringPreferencesKey(name.name.lowercase() + "_json")
                        assertTrue(data.getValue(name).data.first()[field]!!.startsWith("sealed:"))
                    }
                } finally {
                    try {
                        finishKernelHost(bridge)
                    } finally {
                        bridge.storeRequests = null
                    }
                }
            }
        }
    }
    @Test fun failedTrustWriteRollsBackAndBothDeadlinesAreAbsolute(): Unit = runBlocking {
        withTimeout(10_000) {
            var count = 0
            val known = KnownHosts(app) { editor -> editor.commit() && ++count != 1 }
            val adapter = LegacyBlobs(emptyMap(), known, encrypt, decrypt)
            val current = adapter.answer(StoreCall.Read(Block.TRUST, 1u)) as StoreReply.Present
            val verify = OperationId(8u, 1u)
            val write = OperationId(8u, 2u)
            var now = 99uL
            val gate = TrustGate { now }
            val cmd = StoreCall.Write(Block.TRUST, 1u, 1u, current.version,
                """{"new":"value"}""".encodeToByteArray(), verify.serial)
            for ((i, deadlines) in listOf(99uL to 150uL, 150uL to 99uL, 150uL to 150uL).withIndex()) {
                gate.register(verify, deadlines.first, true)
                gate.register(write, deadlines.second, false)
                if (i == 2) gate.close(verify)
                assertEquals(StoreReply.Refused, adapter.answer(cmd.copy(commit = i.toULong() + 1u)) {
                    gate.claim(write, verify.serial)
                })
            }
            assertEquals(0, count)
            gate.register(verify, 101u, true)
            gate.register(write, 101u, false)
            assertEquals(StoreReply.TrustRolledBack, adapter.answer(cmd.copy(commit = 4u)) {
                gate.claim(write, verify.serial).also { now = 102u }
            })
            assertEquals(2, count)
            assertNull(known.stored("new"))
        }
    }

    @Test fun authorizationFailureAndAnExceptionAfterPersistHaveDifferentOutcomes(): Unit = runBlocking {
        withTimeout(10_000) {
            var writes = 0
            val known = KnownHosts(app) { editor ->
                val saved = editor.commit()
                if (++writes == 1) error("after commit")
                saved
            }
            val adapter = LegacyBlobs(emptyMap(), known, encrypt, decrypt)
            val before = known.all()
            val old = adapter.answer(StoreCall.Read(Block.TRUST, 1u)) as StoreReply.Present
            val write = StoreCall.Write(Block.TRUST, 1u, 1u, old.version,
                """{"new":"value"}""".encodeToByteArray(), 7u)
            val denied = adapter.answer(write) { error("not claimed") }
            assertEquals(0, writes)
            assertEquals(before, known.all())
            val restored = adapter.answer(write.copy(commit = 2u)) { true }
            assertEquals(before, known.all())
            assertEquals(2, writes)
            assertEquals(StoreReply.Io, denied)
            assertEquals(StoreReply.TrustRolledBack, restored)
            var attempts = 0
            val uncertain = LegacyBlobs(emptyMap(), KnownHosts(app) { editor ->
                ++attempts
                if (attempts == 1) {
                    editor.commit()
                    error("lost receipt")
                }
                attempts > 3 && editor.commit()
            }, encrypt, decrypt)
            assertEquals(StoreReply.TrustUnconfirmed, uncertain.answer(write) { true })
            assertEquals(StoreReply.TrustUnconfirmed, uncertain.answer(StoreCall.Resolve(Block.TRUST, 1u, 1u)))
            assertEquals(StoreReply.Io, uncertain.answer(StoreCall.Read(Block.TRUST, 1u)))
            val recovered = uncertain.answer(StoreCall.Read(Block.TRUST, 1u)) as StoreReply.Present
            assertEquals(old.version, recovered.version)
            assertEquals(before, known.all())
        }
    }

    @Test fun coldReadCanRunWithEveryConnectionWorkerWaiting(): Unit = runBlocking {
        withTimeout(20_000) {
            files { adapter ->
                val bridge = app.kernelHost
                bridge.storeRequests = adapter
                try {
                    bridge.start()
                    val arrived = CountDownLatch(4)
                    val requests = List(4) {
                        async(bridge.storage) {
                            arrived.countDown()
                            check(arrived.await(5, TimeUnit.SECONDS))
                            runBlocking { withTimeout(5_000) { app.kernelStores.view(Block.KEYS) } }
                        }
                    }
                    for (view in requests.awaitAll()) assertEquals(ReadState.VALUES, view?.blocks?.single()?.state)
                } finally {
                    try {
                        finishKernelHost(bridge)
                    } finally {
                        bridge.storeRequests = null
                    }
                }
            }
        }
    }
}
