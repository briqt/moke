package com.briqt.moke.data.kernel

import androidx.test.core.app.ApplicationProvider
import com.briqt.moke.MokeApplication
import com.briqt.moke.core.uniffi.*
import com.briqt.moke.data.AuthType
import com.briqt.moke.data.HostStore
import com.briqt.moke.data.KeyEntry
import com.briqt.moke.data.PreferencesStoreFixture
import com.briqt.moke.data.StoreResult.Saved
import com.briqt.moke.terminal.KernelHost
import com.briqt.moke.ui.finishTerminalApplication
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = MokeApplication::class)
class SshConfigImportTest : PreferencesStoreFixture() {
    @org.junit.Before fun isolateStorage() = finishTerminalApplication()
    @org.junit.After fun releaseApplication() = finishTerminalApplication()

    @Test(timeout = 25_000) fun importedHostsStayKnownAfterTheyAreEdited(): Unit = runBlocking {
        val app = ApplicationProvider.getApplicationContext<MokeApplication>()
        val blocks = listOf(Block.HOSTS, Block.NETWORKS, Block.KEYS).associateWith {
            preferences(it.name.lowercase() + "_json", "[]")
        }
        val adapter = LegacyBlobs(blocks, app.knownHosts, { "encoded:$it" }, { it.removePrefix("encoded:") })
        val hosts = HostStore(blocks.getValue(Block.HOSTS)) { it.removePrefix("encoded:") }
        app.kernelHost.storeRequests = object : KernelHost.StoreRequests {
            override suspend fun answer(request: StoreCall, authorize: () -> Boolean) = adapter.answer(request, authorize)
        }
        val stores = app.kernelStores
        val text = "Host web\n  HostName 10.0.0.1\n  IdentityFile ~/.ssh/k\n  ForwardAgent yes\n"
        val files = listOf(SshConfigFile("config", text.encodeToByteArray()))
        suspend fun preview(username: String) = (stores.previewSshConfig(files, username) as SshConfigReply.Ready).preview
        try {
            withTimeout(15_000) {
                assertEquals(listOf("web"), preview("").withoutUsername)
                val shown = preview("me")
                val row = shown.groups.single().rows.single()
                assertEquals(SshConfigStatus.NEW, row.status)
                assertEquals(listOf("ForwardAgent"), shown.unused)
                val choice = SshConfigChoice(row.id, row.actions.first())
                val request = SshConfigImport(files, "me", shown.revision, listOf(choice), 5)
                val waiting = (stores.importSshConfig(request) as Saved).value.keys.single()
                assertEquals(listOf("web"), waiting.names)
                val key = KeyEntry(id = "k", name = "Key", privateKeyPem = "sample")
                assertTrue(stores.putKey(key, false, null) is Saved)
                assertTrue(stores.useKey(waiting.hosts, key.id) is Saved)

                // The record as the application has it says nothing of the import.
                val host = hosts.hosts.first().single()
                assertEquals(Triple("10.0.0.1", AuthType.KEY, "k"), Triple(host.host, host.authType, host.keyId))
                assertTrue(stores.putHost(host.copy(label = "Renamed"), true, host) is Saved)
                val stored = raw(blocks.getValue(Block.HOSTS), "hosts_json").removePrefix("encoded:")
                val origin = JSONArray(stored).getJSONObject(0).getJSONObject("sshConfig")
                assertEquals("web", origin.getJSONArray("names").getString(0))
                val again = preview("me").groups.single().rows.single()
                assertEquals(SshConfigStatus.IMPORTED to "Renamed", again.status to again.savedName)
            }
        } finally {
            finishTerminalApplication()
            app.kernelHost.storeRequests = null
        }
    }
}
