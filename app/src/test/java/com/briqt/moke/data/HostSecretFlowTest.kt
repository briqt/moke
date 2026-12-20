package com.briqt.moke.data

import android.Manifest
import android.app.NotificationManager
import androidx.test.core.app.ApplicationProvider
import com.briqt.moke.MainActivity
import com.briqt.moke.MokeApplication
import com.briqt.moke.diag.CrashReport
import com.briqt.moke.sync.BundleMeta
import com.briqt.moke.sync.SyncBundle
import com.briqt.moke.sync.SyncCrypto
import com.briqt.moke.terminal.TerminalAlerts
import com.briqt.moke.terminal.sftp.TransferDirection
import com.briqt.moke.terminal.sftp.TransferStore
import com.briqt.moke.terminal.sftp.TransferTask
import com.briqt.moke.terminal.sftp.UploadDestination
import com.briqt.moke.ui.FilesController
import com.briqt.moke.ui.Screen
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLog

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = MokeApplication::class)
class HostSecretFlowTest : PreferencesStoreFixture() {
    @org.junit.After fun releaseApplication() = com.briqt.moke.ui.finishTerminalApplication()

    @Test fun retainedConnectionObjectsDoNotHaveStorageRecordFields() {
        val types = listOf(HostSummary::class.java, KeySummary::class.java, NetworkSummary::class.java,
            Route.Ok::class.java, ConnectionBinding::class.java, com.briqt.moke.terminal.TermSession::class.java,
            com.briqt.moke.terminal.KernelTerminal::class.java, com.briqt.moke.terminal.KernelTransport::class.java,
            com.briqt.moke.terminal.PreviewTransport::class.java, com.briqt.moke.terminal.RefusedTransport::class.java,
            com.briqt.moke.terminal.KernelSshTransport::class.java, com.briqt.moke.terminal.KernelTelnetTransport::class.java,
            com.briqt.moke.terminal.KernelMoshTransport::class.java,
            com.briqt.moke.terminal.sftp.KernelFiles::class.java,
            com.briqt.moke.terminal.sftp.KernelTransfers::class.java,
            com.briqt.moke.terminal.sftp.TransferHost::class.java,
            com.briqt.moke.terminal.sftp.TransferFiles::class.java,
            com.briqt.moke.ui.FilesUiState::class.java, com.briqt.moke.ui.UploadTarget::class.java,
            Screen.Edit::class.java, Screen.KeyEdit::class.java, Screen.NetworkEdit::class.java,
            TransferTask::class.java)
        val forbidden = setOf(Host::class.java, KeyEntry::class.java, NetworkEntry::class.java)
        for (type in types) assertFalse(type.simpleName, type.declaredFields.any { it.type in forbidden })
        assertEquals(setOf("hostId", "directory", "destination", "operation"),
            com.briqt.moke.ui.UploadTarget::class.java.declaredFields.filterNot { it.isSynthetic || java.lang.reflect.Modifier.isStatic(it.modifiers) }.map { it.name }.toSet())
    }

    @Test fun storedMaterialIsConfinedToAuthorizedConsumers(): Unit = runBlocking {
        val app = ApplicationProvider.getApplicationContext<MokeApplication>()
        val key = KeyEntry(id = "key", name = "Key", privateKeyPem = "marker-key-body", passphrase = "marker-unlock")
        val network = NetworkEntry(id = "net", proxyHost = "proxy.example", password = "marker-proxy-auth", extraCaPem = "marker-cert")
        val jump = Host(id = "jump", host = "gateway.example", networkId = network.id, password = "marker-jump-auth")
        val host = Host(id = "target", label = "Example", host = "target.example", jumpHostId = jump.id,
            authType = AuthType.KEY, keyId = key.id, password = "marker-target-auth", startupCommand = "marker-start", loginCommand = "marker-login")
        val markers = listOf(key.privateKeyPem, key.passphrase, network.password, network.extraCaPem,
            jump.password, host.password, host.startupCommand, host.loginCommand)
        fun safe(value: Any?) { for (marker in markers) assertFalse(value.toString().contains(marker)) }
        val hosts = HostStore(preferences("hosts_json", JSONArray().put(host.toJson()).put(jump.toJson()).toString()), decrypt)
        val networks = NetworkStore(preferences("networks_json", JSONArray().put(network.toJson()).toString()), decrypt)
        val keys = KeyStore(preferences("keys_json", JSONArray().put(key.toJson()).toString()), decrypt)
        val catalog = hosts.summaries.first()
        safe(catalog)
        val route = resolveRouteSummaries(host.id, catalog, networks.summaries.first(), keys.summaries.first()) as Route.Ok
        safe(route)
        safe(Screen.Edit(host.id))
        val scope = CoroutineScope(Dispatchers.Main + SupervisorJob())
        val files = FilesController(app, scope)
        val session = app.sessions.open(route.host, route.jump, route.network, refusal = "unavailable", networkEpoch = 0, ephemeral = true)
        try {
            files.open(route.host, route.jump, route.network, session, refusal = "unavailable")
            safe(files.state.value)
            safe(session.host)
            val backing = preferences("tasks_json", "[]")
            val store = TransferStore(backing)
            val destination = UploadDestination.from(route.host, route.jump, route.network)
            store.save(listOf(TransferTask(hostId = host.id, hostLabel = route.host.displayName, name = "sample",
                direction = TransferDirection.DOWNLOAD, remotePath = "/sample", destination = destination)))
            safe(raw(backing, "tasks_json"))
            assertEquals(destination, store.load().tasks.single().destination)

            shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
            TerminalAlerts.enabled = true
            TerminalAlerts.post(app, session.id, session.displayTitle.value, null, null)
            val notification = app.getSystemService(NotificationManager::class.java).activeNotifications.single {
                shadowOf(it.notification.contentIntent).savedIntent.getStringExtra(MainActivity.EXTRA_SESSION_ID) == session.id
            }.notification
            val intent = shadowOf(notification.contentIntent).savedIntent
            assertEquals(setOf(MainActivity.EXTRA_SESSION_ID), intent.extras!!.keySet())
            safe(intent.extras)
            safe(notification.extras)
            val crash = CrashReport.fromThrowable(RouteUnavailable(host.id), "main", "1", 1, "debug",
                "platform", 36, "test", "arm64", emptyList())
            safe(crash.toDiskJson())
            safe(crash.toWireJson())
            safe(ShadowLog.getLogs().joinToString { it.msg.orEmpty() })

            val bundle = SyncBundle(BundleMeta("1", "android", "test", "2026-01-01T00:00:00Z"),
                listOf(host, jump), emptyList(), emptyList(), listOf(network), emptyMap(), emptyMap(), null, listOf(key))
            val encrypted = SyncCrypto.encrypt(bundle.encode(), "backup-password")
            safe(encrypted.toString(Charsets.ISO_8859_1))
            val payload = JSONObject(SyncCrypto.decrypt(encrypted, "backup-password").decodeToString())
            val item = payload.getJSONObject("hosts").getJSONArray("items").getJSONObject(0)
            assertEquals(key.privateKeyPem, item.getString("privateKeyPem"))
            assertEquals(key.passphrase, item.getString("passphrase"))
        } finally {
            TerminalAlerts.cancel(app, session.id)
            TerminalAlerts.enabled = false
            files.close()
            scope.cancel()
            app.sessions.close(session.id)
        }
    }
}
