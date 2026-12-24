package com.briqt.moke.ui

import android.os.Looper
import android.view.inspector.WindowInspector
import android.webkit.WebView
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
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
import com.briqt.moke.core.uniffi.SaveReason
import com.briqt.moke.core.uniffi.SaveResult
import com.briqt.moke.core.uniffi.SaveStage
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
import com.briqt.moke.net.NetworkException
import com.briqt.moke.net.connectCheck
import com.briqt.moke.sync.ApplyResult
import com.briqt.moke.sync.BackupFile
import com.briqt.moke.sync.BackupPreview
import com.briqt.moke.sync.Downloaded
import com.briqt.moke.sync.OpenOutcome
import com.briqt.moke.sync.RemoteBackup
import com.briqt.moke.sync.RemoteFile
import com.briqt.moke.sync.RestoreCategory
import com.briqt.moke.sync.StepOutcome
import com.briqt.moke.sync.StepReason
import com.briqt.moke.sync.SyncError
import com.briqt.moke.sync.SyncOutcome
import com.briqt.moke.sync.WebDavFailure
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
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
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

    /** What is on show: the dialog or menu in front, or the page itself. */
    private inner class Page(private val activity: ComponentActivity) {
        fun shown(): List<SemanticsNode> {
            Snapshot.sendApplyNotifications()
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(64))
            val root = WindowInspector.getGlobalWindowViews().last().allViews.filterIsInstance<RootForTest>().firstOrNull() ?: return emptyList()
            root.measureAndLayoutForTest()
            root.updateSemanticsForTest()
            return nodes(root.semanticsOwner.unmergedRootSemanticsNode)
        }
        suspend fun until(done: (List<SemanticsNode>) -> Boolean) = withTimeout(12_000) {
            while (!done(shown())) yield()
        }
        private fun SemanticsNode.isLabelled(text: String) = shows { it == text } ||
            nodes(this).any { text in it.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty() }
        /** Taps [text], in the row of [beside] where there are several. */
        suspend fun tap(text: String, beside: String? = null) {
            fun List<SemanticsNode>.target() = lastOrNull { node ->
                SemanticsActions.OnClick in node.config && node.isLabelled(text) &&
                    (beside == null || generateSequence(node) { it.parent }.take(5).any { row -> row.shows { it == beside } })
            }
            // Still there a moment later, and not on a page that is just leaving.
            var target: SemanticsNode? = null
            until { all -> all.target() != null && shown().target().also { target = it } != null }
            assertTrue(checkNotNull(target).config[SemanticsActions.OnClick].action!!.invoke())
        }
        val editor: WebView get() = activity.window.decorView.allViews.filterIsInstance<WebView>().single()
        val covered: Boolean get() = ShadowDialog.getLatestDialog()?.isShowing == true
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
                openAttachment(op, op, null, checkNotNull(route.target), route.epoch.toULong(), route.root)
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

    /**
     * The login a save asks for opens over the editor, which is there with its draft when the login is left. With an
     * earlier save in doubt nothing says that the text was not saved, neither before the login nor after it.
     */
    @Test(timeout = 90_000)
    @Config(shadows = [PreviewTestStorage::class, HeldSave::class])
    fun aLoginOpensOverTheDraftThatNeedsIt(): Unit = runBlocking {
        HeldSave.reset()
        val network = NetworkEntry(name = "Lab-" + UUID.randomUUID().toString().take(8), kind = NetworkKind.TAILSCALE)
        val host = Host(host = "edit-" + network.id.take(8), username = "user", networkId = network.id)
        app.maintenance?.join()
        assertTrue(app.kernelStores.putNetwork(network, false) is Saved)
        assertTrue(app.kernelStores.putHost(host, false) is Saved)
        val vm = MokeViewModel(app)
        val place = FilesPlace.OfHost(host.id)
        fun files() = vm.files(place)
        page({ MokeApp(vm) }) {
            suspend fun save(): HeldSave.Asked {
                files().saveText("B\n")
                var asked: HeldSave.Asked? = null
                until { asked = HeldSave.saves.tryReceive().getOrNull(); asked != null }
                return checkNotNull(asked)
            }
            fun type(dirty: Boolean = true) = files().updateEditorState(files().viewer.value.savedCount, dirty, dirty, !dirty)
            suspend fun HeldSave.Asked.ends(result: SaveResult) {
                end.complete(result)
                until { !files().viewer.value.saving }
            }
            val lost = app.localized(R.string.sftp_save_unanswered)
            val unread = app.localized(R.string.sftp_save_unread)
            val reason = app.localized(R.string.net_err_needs_login, network.name)
            tap(app.localized(R.string.action_more_of, host.summary().displayName))
            tap(app.localized(R.string.files_open))
            for (doubt in listOf(null, lost, unread)) {
                tap(app.localized(R.string.files_file_description, "doc"))
                if (doubt == null) {
                    // A document that is only read leads to the login as well, and is read again after it.
                    until { files().viewer.value.content != null }
                    HeldSave.unreadable = NetworkException("NEEDS_LOGIN", network.summary(), "")
                    tap(app.localized(R.string.action_more))
                    tap(app.localized(R.string.action_refresh))
                    until { all -> all.show(reason) }
                    val shown = files().viewer.value.content
                    tap(app.localized(R.string.action_login))
                    until { all -> covered && all.show(app.localized(R.string.network_edit_tailnet)) }
                    HeldSave.unreadable = null
                    tap(app.localized(R.string.action_back))
                    until { all -> !covered && !all.show(reason) }
                    assertSame(shown, files().viewer.value.content)
                    tap(app.localized(R.string.action_more))
                    tap(app.localized(R.string.action_refresh))
                    until { files().viewer.value.let { it.content !== shown && it.content != null && it.saveError.isEmpty() } }
                }
                tap(app.localized(R.string.viewer_mode_edit))
                type()
                when (doubt) {
                    lost -> save().ends(SaveResult.Unknown(SaveStage.RENAME, false))
                    unread -> save().let { sent ->
                        type()
                        sent.ends(SaveResult.CommittedNeedsRefresh(SaveReason.Failed))
                        // Undone to what was written: only the check is left to do.
                        type(dirty = false)
                    }
                }
                val editor = editor
                val first = save()
                assertEquals(doubt != null, first.reviewOnly)
                first.end.completeExceptionally(NetworkException("NEEDS_LOGIN", network.summary(), ""))
                val said = if (doubt == null) app.localized(R.string.sftp_save_stopped, reason)
                    else app.localized(R.string.sftp_save_unchecked, doubt, reason)
                until { all -> all.show(said) }
                val draft = files().viewer.value
                tap(app.localized(R.string.action_login))
                until { all -> covered && all.show(app.localized(R.string.network_edit_tailnet)) }
                assertFalse("a login may have to replace what the old page still used", files().state.value.browsingActive)
                if (doubt == null) {
                    // With no draft to protect, a notification still does not take the network page away.
                    type(dirty = false)
                    vm.requestOpenSessions()
                    repeat(5) { shown(); yield() }
                    assertTrue(covered && vm.openSessionsRequest.value != null)
                    vm.consumeOpenSessions()
                    type()
                }
                tap(app.localized(R.string.action_back))
                val again = if (doubt == null) app.localized(R.string.sftp_save_retry) else app.localized(R.string.sftp_save_recheck, doubt)
                until { all -> !covered && all.show(again) }
                assertSame(editor, this.editor)
                val left = files().viewer.value
                assertSame(draft.content, left.content)
                assertTrue(left.unsaved && left.docMode == DocViewMode.EDIT)
                assertSame(draft.unsettled, left.unsettled)
                assertFalse(shown().show(app.localized(R.string.action_login)))
                assertTrue("nothing is saved by itself", HeldSave.saves.tryReceive().isFailure)
                if (doubt == null) {
                    val second = save()
                    assertNotSame(first.page, second.page)
                    second.ends(SaveResult.Committed(HeldSave.opened))
                    files().savedShown(1)
                } else {
                    tap(app.localized(R.string.action_back))
                    tap(app.localized(R.string.action_discard_changes))
                }
                // Back in the listing, whose page ended with the login if nothing was saved after it.
                until { !files().viewer.value.unsaved }
                tap(app.localized(R.string.action_back))
                tap(app.localized(R.string.files_folder_description, "sub"))
                until { files().state.value.path == "/sub" }
            }
            vm.closeFiles(place)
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
                onDownload = { SyncOutcome.Ok(Downloaded(it, ByteArray(0))) }, onDecrypt = { _, _ -> OpenOutcome.Ready(file) }, onRelease = {},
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

    /** Also when nothing else would change, or the page would claim there is nothing to say. */
    @Test(timeout = 60_000)
    fun aRestoreNamesWhatItLeavesOut(): Unit = runBlocking {
        val file = BackupFile(OperationId(1uL, 1uL), 1uL, 1, 0, 1, 2, 0)
        for (selectable in listOf(true, false)) page({
            BackupScreen(
                backup = RemoteBackup(RemoteFile("backup", 1, null), null),
                onDownload = { SyncOutcome.Ok(Downloaded(it, ByteArray(0))) }, onDecrypt = { _, _ -> OpenOutcome.Ready(file) }, onRelease = {},
                onPlan = { _, categories, _ ->
                    SyncOutcome.Ok(BackupPreview(file, categories, JSONObject("""{"preview":1,"settings":false,"keysRequired":false,
                        "networksRequired":false,"danglingKeys":0,"danglingNetworks":0,"selectable":$selectable,
                        "hosts":{"added":[],"updated":0,"removed":[],"skipped":["Router"],"layoutChanged":false},
                        "fingerprints":{"added":0,"updated":0,"removed":0,"skipped":2}}""")))
                },
                liveSessionsUsing = { 0 }, fileNetworks = emptySet(),
                run = null, busy = null, onStartRestore = { false }, onClearRun = {}, onDelete = { null },
                networkLive = MokeViewModel.NetworkLive(), loginFlows = emptyMap(), onWatchNetworks = {}, onLogin = {},
                onDone = {}, onBack = {},
            )
        }) {
            until { nodes -> nodes.show(app.localized(R.string.sync_preview_hosts_skipped, "Router")) }
            assertTrue(shown().show(app.resources.getQuantityString(R.plurals.sync_preview_fingerprints_skipped, 2, 2)))
            assertEquals(selectable, shown().show(app.localized(R.string.sync_preview_select_more)))
        }
    }

    @Test(timeout = 60_000)
    fun aRestoreThatLostItsNetworkListNamesWhatWasClearedAndCanBePreviewedAgain(): Unit = runBlocking {
        val file = BackupFile(OperationId(1uL, 1uL), 1uL, 0, 0, 0, 0, 0)
        val result = ApplyResult(mapOf(RestoreCategory.NETWORKS to StepOutcome.Partial(StepReason.CLEANUP)), emptyList(), false,
            clearedNames = listOf("Home"), clearedIdentities = listOf("home"), networkListCommitConfirmed = false)
        var run by mutableStateOf<MokeViewModel.RestoreRun?>(MokeViewModel.RestoreRun("visit", result))
        page({
            BackupScreen(
                backup = RemoteBackup(RemoteFile("backup", 1, null), null),
                onDownload = { SyncOutcome.Ok(Downloaded(it, ByteArray(0))) }, onDecrypt = { _, _ -> OpenOutcome.Ready(file) }, onRelease = {},
                onPlan = { _, _, _ -> SyncOutcome.Failed(SyncError.Storage) },
                liveSessionsUsing = { 0 }, fileNetworks = emptySet(),
                run = run, busy = null, onStartRestore = { false }, onClearRun = { run = null }, onDelete = { null },
                networkLive = MokeViewModel.NetworkLive(), loginFlows = emptyMap(), onWatchNetworks = {}, onLogin = {},
                onDone = {}, onBack = {},
            )
        }) {
            until { it.show("Home") }
            tap(app.localized(R.string.sync_result_repreview))
            until { run == null && !it.show("Home") }
        }
    }

    @Test(timeout = 60_000)
    fun aReplacedBackupIsShownAgainBeforeItCanBeDeleted(): Unit = runBlocking {
        val file = BackupFile(OperationId(1uL, 1uL), 1uL, 0, 0, 0, 0, 0)
        val plan = BackupPreview(file, emptySet(), JSONObject("""{"preview":1,"settings":true,"keysRequired":false,
            "networksRequired":false,"danglingKeys":0,"danglingNetworks":0}"""))
        val byName = app.localized(R.string.sync_delete_by_name)
        val check = app.localized(R.string.sync_delete_check)
        // The tag it has after the first attempt, whether that can then be read, and what is said about it.
        for ((next, readable, note) in listOf(
            Triple("\"3\"", true, app.localized(R.string.sync_delete_replaced)),
            Triple("\"3\"", false, app.localized(R.string.sync_delete_replaced)),
            Triple(null, true, app.localized(R.string.sync_delete_unverified)),
        )) {
            val read = mutableListOf<String?>()
            val asked = mutableListOf<String?>()
            var released = 0
            var left = false
            page({
                BackupScreen(
                    backup = RemoteBackup(RemoteFile("backup", 1, null, "\"1\""), null),
                    onDownload = {
                        read += it.etag
                        // What was read decides, not what was listed.
                        if (read.size == 1) SyncOutcome.Ok(Downloaded(it.copy(etag = "\"2\""), ByteArray(0)))
                        else if (readable) SyncOutcome.Ok(Downloaded(it, ByteArray(0)))
                        else SyncOutcome.Failed(SyncError.WebDav(WebDavFailure.SERVER, 503))
                    },
                    onDecrypt = { _, _ -> OpenOutcome.Ready(file) },
                    onRelease = { released++ }, onPlan = { _, _, _ -> SyncOutcome.Ok(plan) },
                    liveSessionsUsing = { 0 }, fileNetworks = emptySet(),
                    run = null, busy = null, onStartRestore = { false }, onClearRun = {},
                    onDelete = {
                        asked += it.etag
                        SyncOutcome.Ok(if (asked.size == 1) RemoteBackup(it.copy(etag = next), null) else null)
                    },
                    networkLive = MokeViewModel.NetworkLive(), loginFlows = emptyMap(), onWatchNetworks = {}, onLogin = {},
                    onDone = {}, onBack = { left = true },
                )
            }) {
                tap(app.localized(R.string.sync_delete_backup))
                until { it.show(app.localized(R.string.sync_delete_title)) }
                assertFalse(shown().show(byName))
                tap(app.localized(R.string.action_delete))
                val shownAgain = if (readable) R.string.sync_restore_what else R.string.action_retry
                until { it.show(note) && it.show(app.localized(shownAgain)) }
                // Only what is on the page can be checked there.
                assertEquals(readable, shown().show(check))
                assertEquals(1, released)
                assertFalse(left)
                tap(app.localized(R.string.sync_delete_backup))
                until { it.show(app.localized(R.string.sync_delete_title)) }
                assertEquals(next == null, shown().show(byName))
                tap(app.localized(R.string.action_delete))
                until { left }
                assertEquals(listOf("\"1\"", next), read)
                assertEquals(listOf("\"2\"", next), asked)
            }
        }
    }
}
