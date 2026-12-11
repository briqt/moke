package com.briqt.moke.sync

import android.app.Application
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.test.core.app.ApplicationProvider
import com.briqt.moke.data.HostStore
import com.briqt.moke.data.KeyStore
import com.briqt.moke.data.ListState
import com.briqt.moke.data.NetworkEntry
import com.briqt.moke.data.NetworkKind
import com.briqt.moke.data.NetworkStore
import com.briqt.moke.data.SettingsStore
import com.briqt.moke.data.StoreFailure
import com.briqt.moke.data.StoreResult
import com.briqt.moke.terminal.KnownHosts
import java.io.IOException
import java.nio.file.Files
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.job
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Before
import org.junit.Assert.assertSame
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class RestoreApplyTest {
    private val dir = Files.createTempDirectory("restore").toFile()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val calls = mutableListOf<String>()
    private var cleanupFailure = StoreFailure.IO
    private var nextPreferenceFailure: Exception? = null
    private lateinit var networks: NetworkStore
    private lateinit var settings: SettingsStore
    private lateinit var trust: KnownHosts
    private lateinit var controller: SyncController
    private val emptyBundle = SyncBundle(BundleMeta("1", "android", "", ""), emptyList(), emptyList(),
        emptyList(), emptyList(), emptyMap(), emptyMap(), null)

    @Before
    fun setUp() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        fun data(name: String) = PreferenceDataStoreFactory.create(scope = scope) { dir.resolve("$name.preferences_pb") }
        networks = NetworkStore(data("networks"), { it }, { it })
        val preferences = data("settings")
        settings = SettingsStore(dir, object : DataStore<Preferences> by preferences {
            override suspend fun updateData(transform: suspend (Preferences) -> Preferences): Preferences {
                nextPreferenceFailure?.let { nextPreferenceFailure = null; throw it }
                return preferences.updateData(transform)
            }
        })
        trust = KnownHosts(app)
        val ops = object : SyncController.Ops {
            override suspend fun <T> withStoreLock(block: suspend () -> T) = block()
            override suspend fun resetTailnetIdentity(entry: NetworkEntry): StoreResult<Unit> {
                calls += entry.id
                return StoreResult.Failed(cleanupFailure)
            }
            override suspend fun deleteNetwork(entry: NetworkEntry): StoreResult<Unit> {
                calls += entry.id
                return StoreResult.Failed(cleanupFailure)
            }
            override suspend fun hasLoggedIn(entry: NetworkEntry) = true
            override fun refreshNetworks() {}
            override fun defaultDeviceName() = "device"
        }
        controller = SyncController(app, SyncConfigStore(app), HostStore(data("hosts"), { it }, { it }),
            KeyStore(app), networks, settings, trust, ops)
    }

    @After
    fun tearDown() {
        runBlocking { scope.coroutineContext.job.cancelAndJoin() }
        dir.deleteRecursively()
    }

    private suspend fun preview(bundle: SyncBundle, mode: RestoreMode, vararg categories: RestoreCategory) =
        controller.plan(bundle, requireNotNull(controller.localState()), categories.toSet(), mode)

    private suspend fun savedNetworks() = (networks.state.first() as ListState.Ready).items

    @Test
    fun `failed cleanup preserves current networks and reports partial failure`() = runBlocking {
        val reset = NetworkEntry(id = "reset", kind = NetworkKind.TAILSCALE, controlUrl = "old", revision = 3)
        val remove = NetworkEntry(id = "remove")
        val imported = NetworkEntry(id = "new", name = "New")
        assertTrue(networks.update { listOf(reset, remove) })
        trust.store("old", "before")
        val bundle = emptyBundle.copy(networks = listOf(reset.copy(controlUrl = "new"), imported))
        val plan = preview(bundle, RestoreMode.REPLACE, RestoreCategory.NETWORKS, RestoreCategory.FINGERPRINTS)
        KnownHosts(ApplicationProvider.getApplicationContext<Application>()).store("later", "after")
        assertEquals(setOf(RestoreCategory.NETWORKS), controller.apply(plan, bundle).failed)
        assertEquals(listOf(reset.id, remove.id), calls)
        assertEquals(listOf(reset, imported, remove), savedNetworks())
        assertEquals(mapOf("later" to "after"), trust.all())
    }

    @Test
    fun `merge writes only backup fingerprints and retains later local edits`() = runBlocking {
        trust.store("changed", "original")
        trust.store("forgotten", "original")
        trust.store("imported", "original")
        val bundle = emptyBundle.copy(knownHosts = mapOf("imported" to "backup"))
        val plan = preview(bundle, RestoreMode.MERGE, RestoreCategory.FINGERPRINTS)
        val fp = requireNotNull(plan.fingerprints)
        assertEquals(3, fp.result.size)
        assertEquals(bundle.knownHosts, fp.upserts)
        trust.store("changed", "current")
        trust.forget("forgotten")
        trust.store("later", "new")
        assertTrue(controller.apply(plan, bundle).failed.isEmpty())
        assertEquals(mapOf("changed" to "current", "imported" to "backup", "later" to "new"), trust.all())
    }

    @Test
    fun `merge preserves current group order and folding while replace installs both backup fields`() = runBlocking {
        settings.setHostGroupOrder(listOf("removed", "keep"))
        settings.setHostCollapsedGroups(setOf("removed"))
        val bundle = emptyBundle.copy(hostGroupOrder = listOf("backup", "keep"), hostCollapsedGroups = listOf("backup"))
        val plan = preview(bundle, RestoreMode.MERGE, RestoreCategory.HOSTS)
        settings.setHostGroupOrder(listOf("late", "keep"))
        settings.setHostCollapsedGroups(setOf("late"))
        assertTrue(controller.apply(plan, bundle).failed.isEmpty())
        assertEquals(listOf("late", "keep", "backup"), settings.hostGroupOrder.first())
        assertEquals(setOf("late"), settings.hostCollapsedGroups.first())
        assertTrue(controller.apply(preview(bundle, RestoreMode.REPLACE, RestoreCategory.HOSTS), bundle).failed.isEmpty())
        assertEquals(bundle.hostGroupOrder, settings.hostGroupOrder.first())
        assertEquals(setOf("backup"), settings.hostCollapsedGroups.first())
    }

    @Test
    fun `layout IO failure does not interrupt fingerprint and preference restore`() = runBlocking {
        val bundle = emptyBundle.copy(hostGroupOrder = listOf("group"), knownHosts = mapOf("host" to "backup"),
            settings = mapOf("include_prerelease" to PrefValue.B(true)))
        val plan = preview(bundle, RestoreMode.MERGE, RestoreCategory.HOSTS, RestoreCategory.FINGERPRINTS, RestoreCategory.SETTINGS)
        nextPreferenceFailure = IOException("write failed")
        assertEquals(setOf(RestoreCategory.HOSTS), controller.apply(plan, bundle).failed)
        assertEquals(bundle.knownHosts, trust.all())
        assertTrue(settings.includePrerelease.first())
    }

    @Test
    fun `layout cancellation propagates and stops subsequent restore steps`() = runBlocking {
        val bundle = emptyBundle.copy(knownHosts = mapOf("host" to "backup"))
        val plan = preview(bundle, RestoreMode.REPLACE, RestoreCategory.HOSTS, RestoreCategory.FINGERPRINTS)
        val cancellation = CancellationException("cancelled")
        nextPreferenceFailure = cancellation
        assertSame(cancellation, runCatching { controller.apply(plan, bundle) }.exceptionOrNull())
        assertTrue(trust.all().isEmpty())
    }

    @Test
    fun `reset and removal of already missing networks are idempotent`() = runBlocking {
        cleanupFailure = StoreFailure.MISSING
        val reset = NetworkEntry(id = "reset", name = "tail", kind = NetworkKind.TAILSCALE, controlUrl = "old")
        val remove = NetworkEntry(id = "remove", name = "proxy")
        networks.update { listOf(reset, remove) }
        val replacement = reset.copy(controlUrl = "new")
        val bundle = emptyBundle.copy(networks = listOf(replacement))
        val plan = preview(bundle, RestoreMode.REPLACE, RestoreCategory.NETWORKS)
        networks.update { emptyList() }
        assertTrue(controller.apply(plan, bundle).failed.isEmpty())
        assertEquals(listOf("reset", "remove"), calls)
        assertEquals(listOf(replacement), savedNetworks())
    }

    @Test
    fun `a concurrent eighth tailnet is preserved and a skipped import is reported`() = runBlocking {
        fun network(i: Int) = NetworkEntry(id = "id$i", name = "network$i", kind = NetworkKind.TAILSCALE)
        val original = (1..7).map(::network)
        networks.update { original }
        val bundle = emptyBundle.copy(networks = listOf(network(9)))
        val plan = preview(bundle, RestoreMode.MERGE, RestoreCategory.NETWORKS)
        networks.update { original + network(8) }
        assertEquals(setOf(RestoreCategory.NETWORKS), controller.apply(plan, bundle).failed)
        assertEquals(original + network(8), savedNetworks())
    }
}
