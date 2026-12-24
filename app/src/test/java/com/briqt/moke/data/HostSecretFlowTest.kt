package com.briqt.moke.data

import android.Manifest
import android.app.NotificationManager
import androidx.test.core.app.ApplicationProvider
import com.briqt.moke.MainActivity
import com.briqt.moke.MokeApplication
import com.briqt.moke.diag.CrashReport
import com.briqt.moke.sync.*
import com.briqt.moke.core.uniffi.Block
import com.briqt.moke.core.uniffi.SyncCall
import com.briqt.moke.core.uniffi.SyncReply
import com.briqt.moke.core.uniffi.DavOp
import com.briqt.moke.data.kernel.LegacyBlobs
import com.briqt.moke.ui.finishKernelHost
import com.briqt.moke.ui.finishTerminalApplication
import kotlinx.coroutines.withTimeout
import com.briqt.moke.terminal.TerminalAlerts
import com.briqt.moke.terminal.sftp.TransferDirection
import com.briqt.moke.terminal.sftp.KernelTransfers
import com.briqt.moke.terminal.sftp.TransferStorage
import com.briqt.moke.terminal.sftp.legacyDownload
import com.briqt.moke.terminal.sftp.transferFixture
import com.briqt.moke.terminal.sftp.TransferTask
import com.briqt.moke.terminal.sftp.UploadDestination
import com.briqt.moke.ui.FilesConfig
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
        assertEquals(setOf("hostId", "destination", "operation", "origin"),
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
            files.open(FilesConfig(route.host, route.jump, route.network, refusal = "unavailable"), session)
            safe(files.state.value)
            safe(session.host)
            val destination = UploadDestination.from(route.host, route.jump, route.network)
            val task = TransferTask(hostId = host.id, hostLabel = route.host.displayName, name = "sample",
                direction = TransferDirection.DOWNLOAD, remotePath = "/sample", destination = destination)
            val backing = preferences("tasks_json", "[${task.legacyDownload()}]")
            val previous = app.kernelHost.storeRequests
            app.kernelHost.storeRequests = app.transferFixture(backing)
            try {
                val queue = KernelTransfers(app, {})
                try {
                    withTimeout(10_000) { queue.storage.first { it is TransferStorage.Ready && it.savedSeq > 0 } }
                    safe(raw(backing, "tasks_json"))
                    assertEquals(destination, queue.tasks.value.single().destination)
                } finally { withTimeout(5000) { queue.stop() } }
            } finally { app.kernelHost.storeRequests = previous }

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
        } finally {
            TerminalAlerts.cancel(app, session.id)
            TerminalAlerts.enabled = false
            files.close()
            scope.cancel()
            app.sessions.close(session.id)
        }
        withTimeout(20_000) {
            finishTerminalApplication()
            val bridge = app.kernelHost
            val previous = checkNotNull(bridge.syncRequests)
            val cfg = SyncSettings(WebDavConfig("https://example.invalid", "", ""), "backup-password")
            val stores = mapOf(
                Block.SYNC to preferences("config", encrypt(cfg.configJson())),
                Block.HOSTS to preferences("hosts_json", JSONArray().put(host.toJson()).put(jump.toJson()).toString()),
                Block.KEYS to preferences("keys_json", JSONArray().put(key.toJson()).toString()),
                Block.NETWORKS to preferences("networks_json", JSONArray().put(network.toJson()).toString()),
                Block.LAYOUT to preferences("host_group_order", "[]"),
            )
            bridge.storeRequests = LegacyBlobs(stores, app.knownHosts, encrypt, decrypt)
            var encrypted: ByteArray? = null
            bridge.syncRequests = SyncRequests { request, waiter ->
                if (request is SyncCall.Dav) {
                    encrypted = (request.op as DavOp.Create).bytes
                    SyncReply.Created
                } else previous.answer(request, waiter)
            }
            try {
                val sync = KernelSync(app)
                assertTrue(sync.upload() is SyncOutcome.Ok)
                val blob = checkNotNull(encrypted)
                safe(blob.toString(Charsets.ISO_8859_1))
                val file = (sync.open(blob, null) as OpenOutcome.Ready).file
                assertEquals(2, file.hosts)
                assertEquals(1, file.keys)
                safe(file)
                sync.close(file)
            } finally {
                try {
                    finishKernelHost(bridge)
                } finally {
                    bridge.syncRequests = previous
                    bridge.storeRequests = null
                }
            }
        }
    }
}
