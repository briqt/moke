package com.briqt.moke.ui

import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.Composable
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.node.RootForTest
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.core.view.allViews
import androidx.test.core.app.ApplicationProvider
import com.briqt.moke.MokeApplication
import com.briqt.moke.R
import com.briqt.moke.core.uniffi.OperationId
import com.briqt.moke.core.uniffi.openAttachment
import com.briqt.moke.data.Host
import com.briqt.moke.data.NetworkEntry
import com.briqt.moke.data.NetworkKind
import com.briqt.moke.data.StoreResult.Saved
import com.briqt.moke.data.summary
import com.briqt.moke.localized
import com.briqt.moke.net.ConnectCheck
import com.briqt.moke.net.NetHost
import com.briqt.moke.net.NetHostTest
import com.briqt.moke.net.connectCheck
import com.briqt.moke.sync.BackupFile
import com.briqt.moke.sync.BackupPreview
import com.briqt.moke.sync.OpenOutcome
import com.briqt.moke.sync.RemoteBackup
import com.briqt.moke.sync.RemoteFile
import com.briqt.moke.sync.SyncOutcome
import com.briqt.moke.terminal.sftp.fileRoute
import com.briqt.moke.ui.theme.MokeTheme
import java.io.File
import java.nio.file.Files
import java.time.Duration
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowChoreographer
import org.robolectric.shadows.ShadowDialog

/** What a confirmation says about the networks in use. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = MokeApplication::class, shadows = [PreviewTestStorage::class], qualifiers = "w411dp-h891dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class NetworkConfirmationTest {
    private val app = ApplicationProvider.getApplicationContext<MokeApplication>()

    @After fun finish() = finishTerminalApplication(timeoutMs = 20_000L)

    private fun nodes(node: SemanticsNode): List<SemanticsNode> = listOf(node) + node.children.flatMap(::nodes)
    private fun SemanticsNode.shows(match: (String) -> Boolean) =
        nodes(this).any { it.config.getOrNull(SemanticsProperties.Text)?.any { shown -> match(shown.text) } == true }
    private fun List<SemanticsNode>.show(text: String) = any { node -> node.shows { text in it } }

    /** What is on show: the dialog in front, or the page itself. */
    private inner class Page(private val activity: ComponentActivity) {
        fun shown(): List<SemanticsNode> {
            Snapshot.sendApplyNotifications()
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(64))
            val window = ShadowDialog.getLatestDialog()?.takeIf { it.isShowing }?.window ?: activity.window
            val root = window.decorView.allViews.filterIsInstance<RootForTest>().firstOrNull() ?: return emptyList()
            root.measureAndLayoutForTest()
            root.updateSemanticsForTest()
            return nodes(root.semanticsOwner.unmergedRootSemanticsNode)
        }
        suspend fun until(done: (List<SemanticsNode>) -> Boolean) = withTimeout(12_000) {
            while (!done(shown())) yield()
        }
        suspend fun tap(text: String) {
            fun List<SemanticsNode>.target() = lastOrNull { node -> SemanticsActions.OnClick in node.config && node.shows { it == text } }
            until { it.target() != null }
            assertTrue(checkNotNull(shown().target()).config[SemanticsActions.OnClick].action!!.invoke())
        }
    }

    private suspend fun page(content: @Composable () -> Unit, use: suspend Page.() -> Unit) {
        ShadowChoreographer.setPaused(true)
        ShadowChoreographer.setFrameDelay(Duration.ofMillis(16))
        val activity = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        try {
            activity.get().setContent { MokeTheme { content() } }
            Page(activity.get()).use()
        } finally {
            activity.pause().stop().destroy()
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(50))
        }
    }

    /** The whole application on a real kernel. */
    @Test(timeout = 60_000)
    fun anOpenConfirmationFollowsAnAttachmentThatHasNoTransferRow(): Unit = runBlocking {
        val network = NetworkEntry(name = "Lab-" + UUID.randomUUID().toString().take(8), kind = NetworkKind.TAILSCALE)
        val host = Host(host = "target", username = "user", networkId = network.id)
        app.maintenance?.join()
        assertTrue(app.kernelStores.putNetwork(network, false) is Saved)
        assertTrue(app.kernelStores.putHost(host, false) is Saved)
        val kernel = app.kernelHost.start()
        val vm = MokeViewModel(app)
        page({ MokeApp(vm) }) {
            tap(app.localized(R.string.nav_settings))
            tap(app.localized(R.string.menu_network))
            tap(network.name)
            tap(app.localized(R.string.network_delete))
            val title = app.localized(R.string.network_delete_title, network.name)
            val warning = app.localized(R.string.network_stops_files)
            until { all -> all.show(title) }
            assertFalse(shown().show(warning))

            // The upload a terminal starts: admitted by the kernel alone, with no row in the queue.
            val route = app.fileRoute(host.id)
            val upload = app.kernelHost.admission { _, op ->
                openAttachment(op, null, null, checkNotNull(route.target), route.epoch.toULong(), route.root)
                op
            }
            until { all -> all.show(warning) }
            assertTrue(shown().show(title))
            assertEquals(emptyList<Any>(), vm.transfers.tasks.value)
            assertTrue(kernel.filesCancel(upload) != null && kernel.filesDrain(upload))
            until { all -> !all.show(warning) }
            assertTrue(shown().show(title))
        }
    }

    /** A check settles right after a notification led to the sessions, before the page is drawn again. */
    @Test(timeout = 60_000)
    fun aTapEndsWhenANotificationLeadsElsewhere(): Unit = runBlocking {
        val home = Files.createTempDirectory("moke-tap").toFile()
        val read = CountDownLatch(1)
        val kernelHost = app.kernelHost
        kernelHost.netRequests = NetHost(app, kernelHost.scope, kernelHost::networkPathChanged, bridge = object : NetHostTest.Bridge() {
            override fun stop(instance: String) = Unit
            override fun leases(instance: String) = 0L
        }, home = { check(read.await(30, TimeUnit.SECONDS)); home }, snapshot = { "{}" }, observe = {}, evicted = kernelHost::evicted)
        val network = NetworkEntry(name = "Lab-" + UUID.randomUUID().toString().take(8), kind = NetworkKind.TAILSCALE)
        val host = Host(host = "tap-" + network.id.take(8), username = "user", networkId = network.id)
        File(home, "tailnet-login").mkdirs()
        File(home, "tailnet-login/${network.id}").writeText("1")
        try {
            app.maintenance?.join()
            assertTrue(app.kernelStores.putNetwork(network, false) is Saved)
            assertTrue(app.kernelStores.putHost(host, false) is Saved)
            val vm = MokeViewModel(app)
            page({ MokeApp(vm) }) {
                tap(host.summary().displayName)
                shown()
                vm.requestOpenSessions()
                // Up to the notification and not a frame further.
                withTimeout(12_000) {
                    while (vm.openSessionsRequest.value != null) {
                        Snapshot.sendApplyNotifications()
                        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(1))
                        yield()
                    }
                }
                read.countDown()
                repeat(5) {
                    val check = async(Dispatchers.Default) { app.connectCheck(host.id) }
                    while (!check.isCompleted) {
                        shadowOf(Looper.getMainLooper()).idle()
                        yield()
                    }
                    assertEquals(ConnectCheck.Ok, check.await())
                }
                assertEquals(emptyList<Any>(), app.sessions.sessions.value)
                until { all -> all.show(app.localized(R.string.empty_sessions_title)) }
                tap(app.localized(R.string.nav_connections))
                until { all -> all.show(host.summary().displayName) }
                assertEquals(emptyList<Any>(), app.sessions.sessions.value)
            }
        } finally {
            read.countDown()
            home.deleteRecursively()
        }
    }

    @Test(timeout = 60_000)
    fun aRestoreNamesWhatEndsWithTheNetworksItRemovesOrResets(): Unit = runBlocking {
        val file = BackupFile(OperationId(1uL, 1uL), 1uL, 0, 0, 0, 0, 0)
        fun plan(ended: String) = BackupPreview(file, emptySet(), JSONObject("""{"preview":1,"settings":true,"keysRequired":false,
            "networksRequired":false,"danglingKeys":0,"danglingNetworks":0,
            "networks":{"added":[],"updated":1,"removed":[],"ended":[$ended]}}"""))
        val sessions = mapOf("reset" to 1, "gone" to 2, "kept" to 4)
        val closes = app.resources.getQuantityString(R.plurals.network_close_sessions, 3, 3)
        val stops = app.localized(R.string.network_stops_files)
        for ((plan, files, lines) in listOf(
            Triple(plan("\"reset\",\"gone\""), "gone", listOf(closes, stops)),
            Triple(plan("\"reset\",\"gone\""), "kept", listOf(closes)),
            Triple(plan(""), "kept", emptyList()),
        )) page({
            BackupScreen(
                backup = RemoteBackup(RemoteFile("backup", 1, null), null),
                onDownload = { SyncOutcome.Ok(ByteArray(0)) }, onDecrypt = { _, _ -> OpenOutcome.Ready(file) }, onRelease = {},
                onPlan = { _, _, _ -> SyncOutcome.Ok(plan) },
                liveSessionsUsing = { sessions.getValue(it) }, fileNetworks = setOf(files),
                run = null, busy = null, onStartRestore = { false }, onClearRun = {}, onDelete = { null },
                networkLive = MokeViewModel.NetworkLive(), loginFlows = emptyMap(), onWatchNetworks = {}, onLogin = {},
                onDone = {}, onBack = {},
            )
        }) {
            tap(app.localized(R.string.sync_restore))
            until { all -> all.show(app.localized(R.string.sync_restore_confirm_title)) }
            assertTrue(shown().any { node -> node.shows { it == (listOf(app.localized(R.string.sync_restore_confirm_message)) + lines).joinToString("\n") } })
        }
    }
}
