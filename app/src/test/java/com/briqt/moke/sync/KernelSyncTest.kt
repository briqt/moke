package com.briqt.moke.sync

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.test.core.app.ApplicationProvider
import com.briqt.moke.MokeApplication
import com.briqt.moke.core.uniffi.*
import com.briqt.moke.data.Host
import com.briqt.moke.data.HostStore
import com.briqt.moke.data.KeyEntry
import com.briqt.moke.data.NetworkEntry
import com.briqt.moke.data.summary
import com.briqt.moke.net.NetHost
import com.briqt.moke.net.NetHostTest
import com.briqt.moke.net.RecoveryKind
import com.briqt.moke.net.networkRecovery
import com.briqt.moke.terminal.KernelHost
import com.briqt.moke.terminal.sftp.KernelFiles
import com.briqt.moke.data.StoreResult as EditResult
import com.briqt.moke.data.kernel.LegacyBlobs
import com.briqt.moke.ui.finishKernelHost
import com.briqt.moke.ui.finishTerminalApplication
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.stateIn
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

    @Test fun lateLoginHintsCannotStartAnotherBinding(): Unit = runBlocking {
        withTimeout(10_000) {
            val host = app.kernelHost
            val root = host.storeBinding().second
            finishKernelHost(host)
            assertTrue(KernelSync(app).loginHints(root, listOf("n")).isEmpty())
            assertNull(app.sessions.fileBinding())
        }
    }

    @Test fun missingStepsAfterAnInterruptionAreNotWriteFailures() {
        val steps = JSONObject().put("networks", JSONObject().put("step", "Failed"))
        val report = JSONObject().put("steps", steps).put("abortedAt", "keys")
        val results = restoreOutcomes(RestoreCategory.entries.toSet(), StoreStatus.BUSY, report)
        assertEquals(StepOutcome.Failed, results[RestoreCategory.NETWORKS])
        assertEquals(StepOutcome.NotStarted, results[RestoreCategory.KEYS])
        assertEquals(StepOutcome.NotStarted, results[RestoreCategory.HOSTS])
    }

    @Test fun encryptedBackupRestoresIntoAnotherBinding(): Unit = runBlocking {
        withTimeout(30_000) {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            val host = app.kernelHost
            val original = host.syncRequests
            val busy = CompletableDeferred<Unit>()
            val available = CompletableDeferred<Unit>()
            val sync = KernelSync(app) {
                busy.complete(Unit)
                available.await()
            }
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
                    DavOp.List -> if (JSONObject(call.config.decodeToString()).getString("directory") != config.directory) {
                        SyncReply.DavFailed("NOT_FOUND", 404)
                    } else SyncReply.Listed(JSONArray().put(JSONObject().put("name", name)
                        .put("size", blob.size)).toString().encodeToByteArray())
                    is DavOp.Get -> { check(name == op.name); SyncReply.Body(blob, null) }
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
                finishKernelHost(host)
                val destination = bind()
                val local = Host(id = "local", host = "local")
                check(stores.putHost(local, false) is EditResult.Saved)
                val listed = (sync.list() as SyncOutcome.Ok).value.single()
                val downloaded = (sync.download(listed.file) as SyncOutcome.Ok).value.bytes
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
                checkRemovalLifetime(sync, file, retired)
                val slots = List(64) {
                    host.admission { kernel, id ->
                        assertEquals(Admission.ACCEPTED, kernel.storeSubmit(file.root, id, StoreEdit.EpochAdvance("other")))
                        id
                    }
                }
                sync.close(file)
                try {
                    withTimeout(3000) { busy.await() }
                    sync.close(file)
                } finally {
                    try {
                        host.withStoreRoot(file.root) { kernel -> slots.forEach { kernel.storeRetire(file.root, it) } }
                    } finally {
                        available.complete(Unit)
                    }
                }
                sync.awaitRelease(file)
                assertTrue(sync.plan(file, categories, RestoreMode.MERGE) is SyncOutcome.Failed)
                val next = (sync.open(downloaded, null) as OpenOutcome.Ready).file
                sync.close(file)
                sync.awaitRelease(file)
                assertTrue(sync.plan(next, categories, RestoreMode.MERGE) is SyncOutcome.Ok)
                sync.close(next)
                sync.awaitRelease(next)
            } finally {
                try {
                    finishKernelHost(host)
                } finally {
                    host.storeRequests = null
                    host.syncRequests = original
                    scope.coroutineContext.job.cancelAndJoin()
                }
            }
        }
    }

    @Test fun settingsWithTheEarlierDirectoryMoveOnAndItsBackupsStayListed(): Unit = runBlocking {
        withTimeout(20_000) {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            val host = app.kernelHost
            val original = host.syncRequests
            val sync = KernelSync(app)
            val dir = tmp.newFolder()
            val files = (Block.entries - Block.TRUST).associateWith { block ->
                PreferenceDataStoreFactory.create(scope = scope) { dir.resolve("$block.preferences_pb") }
            }
            val earlier = WebDavConfig("https://example.invalid", "", "", WebDavConfig.EARLIER_DIRECTORY)
            val saved = files.getValue(Block.SYNC)
            saved.edit { it[stringPreferencesKey("config")] = SyncSettings(earlier, "password").configJson() }
            var made = false
            val created = mutableListOf<String>()
            host.storeRequests = LegacyBlobs(files, app.knownHosts, { it }, { it })
            host.syncRequests = SyncRequests { call, waiter ->
                if (call !is SyncCall.Dav) return@SyncRequests checkNotNull(original).answer(call, waiter)
                val at = JSONObject(call.config.decodeToString()).getString("directory")
                val here = at == WebDavConfig.DEFAULT_DIRECTORY
                check(here || at == WebDavConfig.EARLIER_DIRECTORY)
                when (val op = call.op) {
                    DavOp.Ensure -> { check(here); made = true; SyncReply.Done }
                    is DavOp.Create -> {
                        check(here)
                        if (made) { created += op.name; SyncReply.Created } else SyncReply.DavFailed("NOT_FOUND", 409)
                    }
                    DavOp.List -> if (here && !made) SyncReply.DavFailed("NOT_FOUND", 404) else SyncReply.Listed(
                        (if (here) created else listOf("moke_20261115-143005_x_android_1.mokesync"))
                            .joinToString(",", "[", "]") { """{"name":"$it","size":1}""" }.encodeToByteArray())
                    else -> error("unexpected")
                }
            }
            suspend fun names() = (sync.list() as SyncOutcome.Ok).value.map { it.parsed?.device to it.file.name.substringBefore('_') }
            try {
                val settings = SyncConfigStore(saved) { it }.settings
                assertEquals(WebDavConfig.DEFAULT_DIRECTORY, settings.first()?.webDav?.directory)
                assertEquals(listOf("x" to "/moke/moke"), names())
                assertTrue(sync.upload() is SyncOutcome.Ok)
                assertEquals(setOf("moke-terminal", "/moke/moke"), names().map { it.second }.toSet())
                assertTrue((settings.first()?.lastBackupMillis ?: 0) > 0)
            } finally {
                try {
                    finishKernelHost(host)
                } finally {
                    host.storeRequests = null
                    host.syncRequests = original
                    scope.coroutineContext.job.cancelAndJoin()
                }
            }
        }
    }

    @Test fun settingsThatDidNotDecryptAreReadAgainOrReplaced(): Unit = runBlocking {
        withTimeout(20_000) {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            val host = app.kernelHost
            val original = host.syncRequests
            val sync = KernelSync(app)
            val config = WebDavConfig("https://example.invalid", "", "")
            host.syncRequests = SyncRequests { call, _ ->
                if ((call as SyncCall.Dav).op == DavOp.Ensure) SyncReply.Done
                else SyncReply.Listed("[]".encodeToByteArray())
            }
            try {
                for (recovers in listOf(true, false)) {
                    val dir = tmp.newFolder()
                    val files = (Block.entries - Block.TRUST).associateWith { block ->
                        PreferenceDataStoreFactory.create(scope = scope) { dir.resolve("$block.preferences_pb") }
                    }
                    val saved = files.getValue(Block.SYNC)
                    saved.edit { it[stringPreferencesKey("config")] = SyncSettings(config, "old").configJson() }
                    val locked = AtomicBoolean(true)
                    host.storeRequests = LegacyBlobs(files, app.knownHosts, { it }, { check(!locked.get()); it })
                    assertEquals(SyncError.LocalUnreadable, (sync.list() as SyncOutcome.Failed).error)
                    assertEquals(SyncError.LocalUnreadable, (sync.testAndSave(config, null) as SyncOutcome.Failed).error)
                    if (recovers) locked.set(false)
                    else assertTrue(sync.testAndSave(config, "new") is SyncOutcome.Ok)
                    assertTrue(sync.list() is SyncOutcome.Ok)
                    assertEquals(if (recovers) "old" else "new",
                        SyncConfigStore(saved) { it }.settings.first()?.syncPassword)
                    finishKernelHost(host)
                }
            } finally {
                try {
                    finishKernelHost(host)
                } finally {
                    host.storeRequests = null
                    host.syncRequests = original
                    scope.coroutineContext.job.cancelAndJoin()
                }
            }
        }
    }

    @Test fun aSaveThatIsStoppedTellsWhatBecameOfItAndTheNextOneIsTaken(): Unit = runBlocking {
        withTimeout(20_000) {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            val host = app.kernelHost
            val original = host.syncRequests
            val sync = KernelSync(app)
            val dir = tmp.newFolder()
            val files = (Block.entries - Block.TRUST).associateWith { block ->
                PreferenceDataStoreFactory.create(scope = scope) { dir.resolve("$block.preferences_pb") }
            }
            val saved = SyncConfigStore(files.getValue(Block.SYNC)) { it }
            val old = WebDavConfig("https://old.invalid", "old", "old", "/old/")
            val new = WebDavConfig("https://new.invalid", "new", "new", "/new/")
            val asked = CompletableDeferred<Unit>()
            val interrupted = CompletableDeferred<Unit>()
            val answer = CompletableDeferred<Unit>()
            host.syncRequests = SyncRequests { call, waiter ->
                val url = JSONObject((call as SyncCall.Dav).config.decodeToString()).getString("url")
                if (url == new.url && !answer.isCompleted) {
                    waiter.onCancel { interrupted.complete(Unit) }
                    asked.complete(Unit)
                    answer.await()
                }
                SyncReply.Done
            }
            /** Told when the settings are about to be written, which waits, and then whether its receipt arrives. */
            var write: Pair<CompletableDeferred<Unit>, CompletableDeferred<Boolean>>? = null
            val blobs = LegacyBlobs(files, app.knownHosts, { it }, { it })
            host.storeRequests = object : KernelHost.StoreRequests {
                override suspend fun answer(request: StoreCall, authorize: () -> Boolean): StoreReply {
                    val held = write.takeIf { request is StoreCall.Write && request.name == Block.SYNC }
                    held?.first?.complete(Unit)
                    val arrives = held?.second?.await() != false
                    return blobs.answer(request, authorize).also { check(arrives) { "The receipt is lost" } }
                }
            }
            suspend fun stored() = saved.settings.first()?.let { it.webDav to it.syncPassword }
            try {
                assertTrue(sync.testAndSave(old, "old-password") is SyncOutcome.Ok)
                assertEquals(old to "old-password", stored())
                val stop = Job()
                val saving = async(Dispatchers.Default) { sync.testAndSave(new, "new-password", stop) }
                asked.await()
                stop.complete()
                // The server has not answered, and nothing was stored.
                assertEquals(SyncOutcome.Failed(SyncError.Storage), saving.await())
                interrupted.await()
                // The page may save again before the host has given up the first request.
                assertTrue(sync.testAndSave(old, null) is SyncOutcome.Ok)
                // An answer that comes after all is not one to a save any more.
                answer.complete(Unit)
                assertTrue(sync.testAndSave(old, null) is SyncOutcome.Ok)
                assertEquals(old to "old-password", stored())

                // Once the host has the settings, a stop changes nothing, not even what is reported.
                for ((password, arrives) in listOf("new-password" to true, "newer-password" to false)) {
                    val (taken, release) = CompletableDeferred<Unit>() to CompletableDeferred<Boolean>()
                    write = taken to release
                    val late = Job()
                    val storing = async(Dispatchers.Default) { sync.testAndSave(old, password, late) }
                    taken.await()
                    late.complete()
                    assertNull(withTimeoutOrNull(300) { storing.await() })
                    release.complete(arrives)
                    write = null
                    val expected = if (arrives) SyncOutcome.Ok(Unit) else SyncOutcome.Failed(SyncError.Unconfirmed)
                    assertEquals(expected, storing.await())
                    assertEquals(old to password, stored())
                }
                // The kernel first finds out by itself what became of the lost one.
                assertNotNull(app.kernelStores.view(Block.SYNC, wait = true))
                assertEquals(SyncOutcome.Ok(Unit), sync.testAndSave(new, "new-password"))
                assertEquals(new to "new-password", stored())
            } finally {
                answer.complete(Unit)
                write?.second?.complete(true)
                try {
                    finishKernelHost(host)
                } finally {
                    host.storeRequests = null
                    host.syncRequests = original
                    scope.coroutineContext.job.cancelAndJoin()
                }
            }
        }
    }

    @Test fun whatIsShownIsTheVersionThatIsDeleted(): Unit = runBlocking {
        withTimeout(20_000) {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            val host = app.kernelHost
            val original = host.syncRequests
            val dir = tmp.newFolder()
            val files = (Block.entries - Block.TRUST).associateWith { block ->
                PreferenceDataStoreFactory.create(scope = scope) { dir.resolve("$block.preferences_pb") }
            }
            val sync = KernelSync(app)
            // One file whose content another device exchanges, on a server that keeps to its tags.
            var held: String? = "B"
            val changed = SyncReply.DavFailed(WebDavFailure.CHANGED.name, 412)
            host.syncRequests = SyncRequests { call, _ ->
                when (val op = (call as SyncCall.Dav).op) {
                    is DavOp.Get -> SyncReply.Body(held!!.encodeToByteArray(), held)
                    is DavOp.Delete -> if (op.etag != null && op.etag != held) changed else { held = null; SyncReply.Done }
                    DavOp.List -> SyncReply.Listed(JSONArray().put(JSONObject().put("name", "backup").put("size", 1)
                        .put("etag", held)).toString().encodeToByteArray())
                    else -> SyncReply.Done
                }
            }
            host.storeRequests = LegacyBlobs(files, app.knownHosts, { it }, { it })
            try {
                assertTrue(sync.testAndSave(WebDavConfig("https://example.invalid", "", ""), "password") is SyncOutcome.Ok)
                suspend fun read(file: RemoteFile) = (sync.download(file) as SyncOutcome.Ok).value
                val listed = RemoteFile("backup", 1, null, "A")
                // Another version than the one listed is shown all the same, but its deletion has to ask for the name.
                val other = read(listed)
                assertEquals(null to "B", other.file.etag to other.bytes.decodeToString())
                held = "A"
                val shown = read(listed)
                assertEquals("A" to "A", shown.file.etag to shown.bytes.decodeToString())
                held = "C"
                val now = (sync.delete(shown.file) as SyncOutcome.Ok).value
                assertEquals("C" to "C", now?.file?.etag to held)
                assertNull((sync.delete(checkNotNull(now).file) as SyncOutcome.Ok).value)
                assertNull(held)
            } finally {
                try {
                    finishKernelHost(host)
                } finally {
                    host.storeRequests = null
                    host.syncRequests = original
                    scope.coroutineContext.job.cancelAndJoin()
                }
            }
        }
    }

    @Test fun aSavedSetupShowsAlsoAfterReadingHadFailed(): Unit = runBlocking {
        withTimeout(20_000) {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            val host = app.kernelHost
            val original = host.syncRequests
            val dir = tmp.newFolder()
            val files = (Block.entries - Block.TRUST).associateWith { block ->
                PreferenceDataStoreFactory.create(scope = scope) { dir.resolve("$block.preferences_pb") }
            }
            val saved = files.getValue(Block.SYNC)
            var full = true
            val reader = SyncConfigStore(object : DataStore<Preferences> by saved {
                override val data get() = flow { if (full) throw IOException("no space"); emitAll(saved.data) }
            }) { it }
            val sync = KernelSync(app, reader)
            host.syncRequests = SyncRequests { _, _ -> SyncReply.Done }
            host.storeRequests = LegacyBlobs(files, app.knownHosts, { it }, { it })
            // The page follows it once, from before the failure.
            val page = sync.config.stateIn(scope, SharingStarted.Eagerly, null)
            try {
                assertEquals(SyncConfig.Unreadable(damaged = false), page.first { it != null })
                full = false
                val config = WebDavConfig("https://example.invalid", "", "")
                assertTrue(sync.testAndSave(config, "password") is SyncOutcome.Ok)
                val shown = withTimeoutOrNull(5_000) { page.first { it is SyncConfig.Saved } } as SyncConfig.Saved?
                assertEquals(config, shown?.settings?.webDav)
            } finally {
                try {
                    finishKernelHost(host)
                } finally {
                    host.storeRequests = null
                    host.syncRequests = original
                    scope.coroutineContext.job.cancelAndJoin()
                }
            }
        }
    }

    private suspend fun checkRemovalLifetime(sync: KernelSync, file: BackupFile, retired: List<String>) = coroutineScope {
        val host = app.kernelHost
        val adapter = checkNotNull(host.storeRequests)
        val syncHost = checkNotNull(host.syncRequests)
        val first = NetworkEntry(id = retired.first(), name = "renamed")
        suspend fun until(ready: () -> Boolean) = withTimeout(5000) {
            while (!ready()) {
                shadowOf(app.mainLooper).idle()
                yield()
            }
        }

        // The last one is in use, so its removal waits until it has stopped.
        val second = CompletableDeferred<Unit>()
        val proceed = CountDownLatch(1)
        host.netRequests = NetHost(app, host.scope, host::networkPathChanged, bridge = object : NetHostTest.Bridge() {
            override fun openDial(instance: String, fileRoot: String?): String =
                throw Exception("""{"code":"NAME_NOT_FOUND","detail":"unavailable"}""")
            override fun leases(instance: String) = 0L
            override fun stop(instance: String) {
                second.complete(Unit)
                check(proceed.await(10, TimeUnit.SECONDS))
            }
        }, snapshot = { "{}" }, observe = {}, evicted = host::evicted)
        val user = Host(id = "user", host = "target", username = "user", networkId = retired.last())
        check(app.kernelStores.putHost(user, false) is EditResult.Saved)
        val page = KernelFiles(user.summary(), null, app, NetworkEntry(id = retired.last(), name = retired.last()).summary())
        val dial = async { runCatching { page.ensureConnected() }.exceptionOrNull() }
        until { dial.isCompleted }
        assertEquals(RecoveryKind.EDIT_HOST, dial.await()?.networkRecovery()?.kind)
        page.close()
        until { page.retired.isCompleted }

        for (abandon in listOf(true, false)) {
            val categories = if (abandon) setOf(RestoreCategory.NETWORKS, RestoreCategory.HOSTS)
                else setOf(RestoreCategory.NETWORKS)
            val plan = (sync.plan(file, categories, RestoreMode.REPLACE) as SyncOutcome.Ok).value
            val blocked = CompletableDeferred<Unit>()
            val resume = CompletableDeferred<Unit>()
            val released = CompletableDeferred<Unit>()
            val lose = if (abandon) Block.LAYOUT else Block.NETWORKS
            host.storeRequests = object : KernelHost.StoreRequests {
                @Volatile var lost = false
                override suspend fun answer(request: StoreCall, authorize: () -> Boolean): StoreReply {
                    if (request is StoreCall.Write && request.name == lose) {
                        check(adapter.answer(request, authorize) is StoreReply.Durable)
                        lost = true
                        error("lost receipt")
                    }
                    if (lost && (abandon && request is StoreCall.Read && request.name == lose ||
                            !abandon && request is StoreCall.Resolve && request.name == lose)) {
                        blocked.complete(Unit)
                        withTimeout(10_000) { resume.await() }
                    }
                    return adapter.answer(request, authorize)
                }
            }
            host.syncRequests = SyncRequests { call, waiter ->
                syncHost.answer(call, waiter).also {
                    if (call is SyncCall.NetworkRemovalsFinished) released.complete(Unit)
                }
            }
            val applying = async { sync.apply(plan) }
            try {
                if (abandon) {
                    until { second.isCompleted }
                    assertTrue(app.kernelStores.putNetwork(first, true) is EditResult.Saved)
                    assertFalse(app.kernelStores.setLayout(null, listOf("group")))
                    until { blocked.isCompleted }
                }
                proceed.countDown()
                if (abandon) {
                    until { released.isCompleted }
                    assertFalse(applying.isCompleted)
                } else {
                    until { blocked.isCompleted }
                    assertFalse(released.isCompleted)
                }
                resume.complete(Unit)
                until { applying.isCompleted }
                val outcome = applying.await().outcomes[RestoreCategory.NETWORKS]
                assertEquals(if (abandon) StepOutcome.Partial(StepReason.STALE) else StepOutcome.Committed, outcome)
            } finally {
                proceed.countDown()
                resume.complete(Unit)
                host.syncRequests = syncHost
                host.storeRequests = adapter
            }
        }
    }
}
