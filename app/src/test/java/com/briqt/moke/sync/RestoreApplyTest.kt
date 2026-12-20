package com.briqt.moke.sync

import com.briqt.moke.core.uniffi.Prepared
import com.briqt.moke.core.uniffi.StoreCall
import com.briqt.moke.core.uniffi.StoreReply
import com.briqt.moke.terminal.KernelHost
import com.briqt.moke.MokeApplication
import com.briqt.moke.core.uniffi.Block
import com.briqt.moke.data.kernel.KernelStores
import com.briqt.moke.data.kernel.LegacyBlobs
import com.briqt.moke.data.kernel.RecordUpdates
import com.briqt.moke.ui.finishTerminalApplication
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.test.core.app.ApplicationProvider
import com.briqt.moke.core.uniffi.RestoreOverall
import com.briqt.moke.data.Host
import com.briqt.moke.data.HostStore
import com.briqt.moke.data.KeyEntry
import com.briqt.moke.data.KeyStore
import com.briqt.moke.data.ListState
import com.briqt.moke.data.NetworkEntry
import com.briqt.moke.data.NetworkKind
import com.briqt.moke.data.NetworkStore
import com.briqt.moke.data.summary
import com.briqt.moke.data.SettingsStore
import com.briqt.moke.data.StoreFailure
import com.briqt.moke.data.StoreResult
import com.briqt.moke.terminal.KnownHosts
import java.io.IOException
import java.nio.file.Files
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = MokeApplication::class)
class RestoreApplyTest {
    private val dir = Files.createTempDirectory("restore").toFile()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val calls = mutableListOf<String>()
    private var cleanup: suspend (NetworkEntry) -> StoreResult<Prepared> = { StoreResult.Failed(StoreFailure.IO) }
    private var nextPreferenceFailure: Exception? = null
    private lateinit var writes: KernelStores
    private lateinit var networks: NetworkStore
    private lateinit var hosts: HostStore
    private lateinit var keys: KeyStore
    private lateinit var settings: SettingsStore
    private lateinit var trust: KnownHosts
    private lateinit var controller: SyncController
    private val emptyBundle = SyncBundle(BundleMeta("1", "android", "", ""), emptyList(), emptyList(),
        emptyList(), emptyList(), emptyMap(), emptyMap(), null)

    private fun bounded(block: suspend CoroutineScope.() -> Unit) = runBlocking { withTimeout(15_000, block) }

    @Before
    fun setUp() {
        finishTerminalApplication()
        val app = ApplicationProvider.getApplicationContext<MokeApplication>()
        val files = listOf(Block.HOSTS, Block.NETWORKS, Block.KEYS, Block.LAYOUT).associateWith { name ->
            PreferenceDataStoreFactory.create(scope = scope) { dir.resolve("$name.preferences_pb") }
        }
        app.kernelHost.storeRequests = LegacyBlobs(files, app.knownHosts, { it }, { it })
        writes = app.kernelStores
        networks = NetworkStore(files.getValue(Block.NETWORKS)) { it }
        hosts = HostStore(files.getValue(Block.HOSTS)) { it }
        keys = KeyStore(files.getValue(Block.KEYS)) { it }
        settings = SettingsStore(dir, files.getValue(Block.LAYOUT))
        trust = app.knownHosts
        val ops = object : SyncController.Ops {
            override suspend fun <T> withStoreLock(block: suspend () -> T) = block()
            override suspend fun resetTailnetIdentity(entry: NetworkEntry): StoreResult<Prepared> {
                calls += entry.id
                return cleanup(entry)
            }
            override suspend fun deleteNetwork(entry: NetworkEntry): StoreResult<Prepared> {
                calls += entry.id
                return cleanup(entry)
            }
            override suspend fun hasLoggedIn(entry: NetworkEntry) = true
            override fun refreshNetworks() {}
            override fun defaultDeviceName() = "device"
        }
        val updates = object : RecordUpdates by writes {
            private fun checkLayout() {
                nextPreferenceFailure?.let { nextPreferenceFailure = null; throw it }
            }
            override suspend fun setLayout(order: List<String>?, collapsed: List<String>?, cleared: Boolean): Boolean {
                checkLayout()
                return writes.setLayout(order, collapsed, cleared)
            }
            override suspend fun mergeLayout(incoming: List<String>): Boolean {
                checkLayout()
                return writes.mergeLayout(incoming)
            }
        }
        bounded { check(writes.updateKeys { emptyList() }) }
        controller = SyncController(app, SyncConfigStore(app), hosts, keys, networks, settings, trust, updates, ops)
    }

    @After
    fun tearDown() {
        try {
            finishTerminalApplication()
        } finally {
            bounded { scope.coroutineContext.job.cancelAndJoin() }
            dir.deleteRecursively()
        }
    }

    private suspend fun preview(bundle: SyncBundle, mode: RestoreMode, vararg categories: RestoreCategory) =
        controller.plan(bundle, requireNotNull(controller.localState()), categories.toSet(), mode)

    private suspend fun savedNetworks() = (networks.state.first() as ListState.Ready).items

    @Test
    fun `failed cleanup preserves current networks and reports partial failure`() = bounded {
        val reset = NetworkEntry(id = "reset", kind = NetworkKind.TAILSCALE, controlUrl = "old", revision = 3)
        val remove = NetworkEntry(id = "remove")
        val imported = NetworkEntry(id = "new", name = "New")
        assertTrue(writes.updateNetworks { listOf(reset, remove) })
        check(writes.restoreFingerprints { rows, _ -> rows + ("old" to "before") })
        val bundle = emptyBundle.copy(networks = listOf(reset.copy(controlUrl = "new"), imported))
        val plan = preview(bundle, RestoreMode.REPLACE, RestoreCategory.NETWORKS, RestoreCategory.FINGERPRINTS)
        check(writes.restoreFingerprints { rows, _ -> rows + ("later" to "after") })
        assertEquals(setOf(RestoreCategory.NETWORKS), controller.apply(plan, bundle).failed)
        assertEquals(listOf(reset.id, remove.id), calls)
        assertEquals(listOf(reset, imported, remove), savedNetworks())
        assertEquals(mapOf("later" to "after"), trust.all())
    }

    @Test
    fun `merge writes only backup fingerprints and retains later local edits`() = bounded {
        check(writes.restoreFingerprints { _, _ ->
            mapOf("changed" to "original", "forgotten" to "original", "imported" to "original")
        })
        val bundle = emptyBundle.copy(knownHosts = mapOf("imported" to "backup"))
        val plan = preview(bundle, RestoreMode.MERGE, RestoreCategory.FINGERPRINTS)
        val fp = requireNotNull(plan.fingerprints)
        assertEquals(3, fp.result.size)
        assertEquals(bundle.knownHosts, fp.upserts)
        check(writes.restoreFingerprints { rows, _ -> rows + ("changed" to "current") })
        assertEquals(KnownHosts.Commit.Written, writes.fingerprint("forgotten", "original"))
        check(writes.restoreFingerprints { rows, _ -> rows + ("later" to "new") })
        assertTrue(controller.apply(plan, bundle).failed.isEmpty())
        assertEquals(mapOf("changed" to "current", "imported" to "backup", "later" to "new"), trust.all())
    }

    @Test
    fun `merge preserves current group order and folding while replace installs both backup fields`() = bounded {
        assertTrue(writes.setLayout(listOf("removed", "keep"), listOf("removed")))
        val bundle = emptyBundle.copy(hostGroupOrder = listOf("backup", "keep"), hostCollapsedGroups = listOf("backup"))
        val plan = preview(bundle, RestoreMode.MERGE, RestoreCategory.HOSTS)
        assertTrue(writes.setLayout(listOf("late", "keep"), listOf("late")))
        // The layout changed after the preview: the old plan is refused and nothing is written.
        val stale = controller.apply(plan, bundle)
        assertEquals(mapOf(RestoreCategory.HOSTS to StepOutcome.Skipped(StepReason.STALE)), stale.outcomes)
        assertEquals(RestoreOverall.FAILED, stale.overall)
        assertEquals(listOf("late", "keep"), settings.hostGroupOrder.first())
        assertTrue(controller.apply(preview(bundle, RestoreMode.MERGE, RestoreCategory.HOSTS), bundle).failed.isEmpty())
        assertEquals(listOf("late", "keep", "backup"), settings.hostGroupOrder.first())
        assertEquals(setOf("late"), settings.hostCollapsedGroups.first())
        assertTrue(controller.apply(preview(bundle, RestoreMode.REPLACE, RestoreCategory.HOSTS), bundle).failed.isEmpty())
        assertEquals(bundle.hostGroupOrder, settings.hostGroupOrder.first())
        assertEquals(setOf("backup"), settings.hostCollapsedGroups.first())
    }

    @Test
    fun `layout IO failure does not interrupt fingerprint and preference restore`() = bounded {
        val bundle = emptyBundle.copy(hostGroupOrder = listOf("group"), knownHosts = mapOf("host" to "backup"),
            settings = mapOf("include_prerelease" to PrefValue.B(true)))
        val plan = preview(bundle, RestoreMode.MERGE, RestoreCategory.HOSTS, RestoreCategory.FINGERPRINTS, RestoreCategory.SETTINGS)
        nextPreferenceFailure = IOException("write failed")
        assertEquals(setOf(RestoreCategory.HOSTS), controller.apply(plan, bundle).failed)
        assertEquals(bundle.knownHosts, trust.all())
        assertTrue(settings.includePrerelease.first())
    }

    @Test
    fun `layout cancellation propagates and stops subsequent restore steps`() = bounded {
        val bundle = emptyBundle.copy(knownHosts = mapOf("host" to "backup"))
        val plan = preview(bundle, RestoreMode.REPLACE, RestoreCategory.HOSTS, RestoreCategory.FINGERPRINTS)
        val cancellation = CancellationException("cancelled")
        nextPreferenceFailure = cancellation
        assertSame(cancellation, runCatching { controller.apply(plan, bundle) }.exceptionOrNull())
        assertTrue(trust.all().isEmpty())
    }

    @Test
    fun `a missing removal is complete but a missing reset cannot be recreated`() = bounded {
        val remove = NetworkEntry(id = "remove", name = "proxy")
        val reset = NetworkEntry(id = "reset", name = "tail", kind = NetworkKind.TAILSCALE, controlUrl = "old")
        cleanup = {
            assertTrue(writes.updateNetworks { emptyList() })
            StoreResult.Failed(StoreFailure.MISSING)
        }
        assertTrue(writes.updateNetworks { listOf(remove) })
        val imported = NetworkEntry(id = "new", name = "new")
        val add = emptyBundle.copy(networks = listOf(imported))
        assertTrue(controller.apply(preview(add, RestoreMode.REPLACE, RestoreCategory.NETWORKS), add).failed.isEmpty())
        assertEquals(listOf(imported), savedNetworks())

        assertTrue(writes.updateNetworks { listOf(reset) })
        val change = emptyBundle.copy(networks = listOf(reset.copy(controlUrl = "new")))
        assertTrue(controller.apply(preview(change, RestoreMode.REPLACE, RestoreCategory.NETWORKS), change).stale)
        assertTrue(savedNetworks().isEmpty())
    }

    @Test
    fun `a missing target that returns under the same ID cannot be changed or removed`() = bounded {
        val reset = NetworkEntry(id = "reset", name = "tail", kind = NetworkKind.TAILSCALE, controlUrl = "old")
        val remove = NetworkEntry(id = "remove", name = "proxy")
        for (target in listOf(reset, remove)) {
            val returned = target.copy(revision = target.revision + 1)
            assertTrue(writes.updateNetworks { listOf(target) })
            val bundle = if (target == reset) emptyBundle.copy(networks = listOf(reset.copy(controlUrl = "new"))) else emptyBundle
            val plan = preview(bundle, RestoreMode.REPLACE, RestoreCategory.NETWORKS)
            cleanup = {
                assertTrue(writes.updateNetworks { emptyList() })
                assertTrue(writes.updateNetworks { listOf(returned) })
                StoreResult.Failed(StoreFailure.MISSING)
            }
            assertEquals(StepOutcome.Skipped(StepReason.STALE), controller.apply(plan, bundle).outcomes[RestoreCategory.NETWORKS])
            assertEquals(listOf(returned), savedNetworks())
        }
    }

    @Test
    fun `a removal completed elsewhere after cleanup allows the other changes`() = bounded {
        val remove = NetworkEntry(id = "remove", name = "proxy")
        assertTrue(writes.updateNetworks { listOf(remove) })
        val imported = NetworkEntry(id = "new", name = "new")
        val bundle = emptyBundle.copy(networks = listOf(imported))
        val plan = preview(bundle, RestoreMode.REPLACE, RestoreCategory.NETWORKS)
        cleanup = {
            val proof = writes.prepareNetwork(it.summary())
            assertTrue(proof is StoreResult.Saved)
            assertTrue(writes.updateNetworks { emptyList() })
            proof
        }
        assertTrue(controller.apply(plan, bundle).failed.isEmpty())
        assertEquals(listOf(imported), savedNetworks())
    }

    @Test
    fun `preparation after preflight prevents cancellation and cleanup of the next network`() = bounded {
        val app = ApplicationProvider.getApplicationContext<MokeApplication>()
        val first = NetworkEntry(id = "a", name = "first")
        val second = NetworkEntry(id = "b", name = "second", kind = NetworkKind.TAILSCALE)
        assertTrue(writes.updateNetworks { listOf(first, second) })
        val plan = preview(emptyBundle, RestoreMode.REPLACE, RestoreCategory.NETWORKS)
        val entered = CompletableDeferred<Unit>()
        val resume = CompletableDeferred<Unit>()
        val cancelled = mutableListOf<String>()
        app.kernelHost.networkActions.register(scope) { cancelled.add(it) }
        cleanup = { entry ->
            if (entry == first) {
                entered.complete(Unit)
                resume.await()
                StoreResult.Failed(StoreFailure.IO)
            } else {
                when (val result = writes.retireNetwork(entry.summary(), delete = false, preview = entry)) {
                    is StoreResult.Failed -> result
                    is StoreResult.Saved -> StoreResult.Saved(result.value.first)
                }
            }
        }
        val applying = async { controller.apply(plan, emptyBundle) }
        try {
            entered.await()
            assertTrue(writes.prepareNetwork(second.summary()) is StoreResult.Saved)
        } finally {
            resume.complete(Unit)
        }
        while (!applying.isCompleted) {
            shadowOf(app.mainLooper).idle()
            yield()
        }
        val result = applying.await()
        assertEquals(emptyList<String>(), cancelled)
        assertTrue(result.stale)
        assertEquals(listOf(first, second.copy(revision = second.revision + 1)), savedNetworks())
    }

    @Test
    fun `a concurrent eighth tailnet is preserved and a skipped import is reported`() = bounded {
        fun network(i: Int) = NetworkEntry(id = "id$i", name = "network$i", kind = NetworkKind.TAILSCALE)
        val original = (1..7).map(::network)
        writes.updateNetworks { original }
        val bundle = emptyBundle.copy(networks = listOf(network(9)))
        val plan = preview(bundle, RestoreMode.MERGE, RestoreCategory.NETWORKS)
        writes.updateNetworks { original + network(8) }
        assertEquals(mapOf(RestoreCategory.NETWORKS to StepOutcome.Skipped(StepReason.STALE)), controller.apply(plan, bundle).outcomes)
        assertEquals(original + network(8), savedNetworks())
    }

    @Test
    fun `a key deleted after the preview does not come back`() = bounded {
        val kept = KeyEntry(id = "local", name = "Local", privateKeyPem = "pem-local")
        val imported = KeyEntry(id = "file", name = "File", privateKeyPem = "pem-file")
        assertTrue(writes.updateKeys { listOf(kept) })
        val bundle = emptyBundle.copy(keys = listOf(imported))
        val plan = preview(bundle, RestoreMode.MERGE, RestoreCategory.KEYS)
        assertTrue(writes.updateKeys { emptyList() })
        val result = controller.apply(plan, bundle)
        assertEquals(mapOf(RestoreCategory.KEYS to StepOutcome.Skipped(StepReason.STALE)), result.outcomes)
        assertTrue((keys.state.first() as ListState.Ready).items.isEmpty())
        assertTrue(result.stale)
    }

    @Test
    fun `a fingerprint trusted again after the preview is kept`() = bounded {
        check(writes.restoreFingerprints { rows, _ -> rows + ("b" to "original") })
        val bundle = emptyBundle.copy(knownHosts = mapOf("b" to "backup", "c" to "backup"))
        val plan = preview(bundle, RestoreMode.MERGE, RestoreCategory.FINGERPRINTS)
        check(writes.restoreFingerprints { rows, _ -> rows + ("b" to "trusted-again") })
        val result = controller.apply(plan, bundle)
        assertEquals(mapOf(RestoreCategory.FINGERPRINTS to StepOutcome.Partial(StepReason.STALE)), result.outcomes)
        assertEquals(RestoreOverall.PARTLY_RESTORED, result.overall)
        assertEquals(mapOf("b" to "trusted-again", "c" to "backup"), trust.all())
    }

    @Test
    fun `a failed control plane switch holds back the hosts and fingerprints that use it`() = bounded {
        val old = NetworkEntry(id = "n", name = "tail", kind = NetworkKind.TAILSCALE, controlUrl = "https://old")
        assertTrue(writes.updateNetworks { listOf(old) })
        val behind = Host(id = "h", host = "h.example", networkId = "n")
        val free = Host(id = "free", host = "free.example")
        val bundle = emptyBundle.copy(
            networks = listOf(old.copy(controlUrl = "https://new")),
            hosts = listOf(behind, free),
            knownHosts = mapOf("n/h.example:22" to "SHA256:h", "free.example:22" to "SHA256:free"),
        )
        val plan = preview(bundle, RestoreMode.MERGE, RestoreCategory.NETWORKS, RestoreCategory.HOSTS, RestoreCategory.FINGERPRINTS)
        val result = controller.apply(plan, bundle)
        assertEquals(StepOutcome.Skipped(StepReason.CLEANUP), result.outcomes[RestoreCategory.NETWORKS])
        assertEquals(StepOutcome.Partial(StepReason.DEPENDENCY), result.outcomes[RestoreCategory.HOSTS])
        assertEquals(StepOutcome.Partial(StepReason.DEPENDENCY), result.outcomes[RestoreCategory.FINGERPRINTS])
        assertEquals(RestoreOverall.PARTLY_RESTORED, result.overall)
        assertEquals(listOf(old), savedNetworks())
        assertEquals(listOf("free"), (hosts.state.first() as ListState.Ready).items.map { it.id })
        assertEquals(mapOf("free.example:22" to "SHA256:free"), trust.all())
    }

    @Test fun pendingNetworkCannotAuthorizeFingerprintRestore() = bounded {
        val app = ApplicationProvider.getApplicationContext<MokeApplication>()
        val original = checkNotNull(app.kernelHost.storeRequests)
        val old = NetworkEntry(id = "n", name = "network", proxyHost = "old")
        val moved = old.copy(proxyHost = "new")
        check(writes.updateNetworks { listOf(old) })
        val bundle = emptyBundle.copy(networks = listOf(old), knownHosts = mapOf("n/entry:22" to "saved"))
        val plan = preview(bundle, RestoreMode.MERGE, RestoreCategory.FINGERPRINTS)
        val pending = CompletableDeferred<StoreCall.Write>()
        val release = CompletableDeferred<Unit>()
        val completed = CompletableDeferred<Unit>()
        val count = java.util.concurrent.atomic.AtomicInteger()
        app.kernelHost.storeRequests = object : KernelHost.StoreRequests {
            override suspend fun answer(request: StoreCall, authorize: () -> Boolean): StoreReply {
                if (request is StoreCall.Write && request.name == Block.NETWORKS) {
                    pending.complete(request)
                    throw IOException("Lost receipt")
                }
                if (request is StoreCall.Resolve && request.name == Block.NETWORKS) {
                    return withTimeout(5000) {
                        release.await()
                        original.answer(pending.await()).also { completed.complete(Unit) }
                    }
                }
                if (request is StoreCall.Write && request.name == Block.TRUST) count.incrementAndGet()
                return original.answer(request, authorize)
            }
        }
        try {
            assertTrue(!writes.updateNetworks { listOf(moved) })
            assertEquals(listOf(old), savedNetworks())
            val result = withTimeout(2500) { controller.apply(plan, bundle) }
            assertEquals(0, count.get())
            assertEquals(StepOutcome.Failed, result.outcomes[RestoreCategory.FINGERPRINTS])
        } finally {
            release.complete(Unit)
            if (pending.isCompleted) withTimeout(5000) { completed.await() }
            app.kernelHost.storeRequests = original
        }
        assertEquals(listOf(moved), savedNetworks())
        assertTrue(trust.all().isEmpty())
    }
}
