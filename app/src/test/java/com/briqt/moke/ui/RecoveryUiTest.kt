// Copyright (C) 2026 Moke contributors
// SPDX-License-Identifier: GPL-3.0-or-later

package com.briqt.moke.ui

import android.app.Application
import android.os.Looper
import android.view.inspector.WindowInspector
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebView
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Modifier
import androidx.compose.ui.node.RootForTest
import androidx.compose.ui.semantics.AccessibilityAction
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.SemanticsPropertyKey
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.dp
import androidx.core.graphics.Insets
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.allViews
import androidx.test.core.app.ApplicationProvider
import com.briqt.moke.R
import com.briqt.moke.core.uniffi.EffectiveTarget
import com.briqt.moke.core.uniffi.HostKeys
import com.briqt.moke.core.uniffi.SaveEvidence
import com.briqt.moke.core.uniffi.SaveResult
import com.briqt.moke.core.uniffi.SaveStage
import com.briqt.moke.core.uniffi.SftpAttrs
import com.briqt.moke.core.uniffi.TransferLeftover
import com.briqt.moke.data.GroupBy
import com.briqt.moke.data.KeyboardMode
import com.briqt.moke.data.SortBy
import com.briqt.moke.data.AuthType
import com.briqt.moke.data.FilesSort
import com.briqt.moke.data.Host
import com.briqt.moke.data.KeyEntry
import com.briqt.moke.data.ListState
import com.briqt.moke.data.NetworkEntry
import com.briqt.moke.data.NetworkKind
import com.briqt.moke.data.StoreFailure
import com.briqt.moke.data.StoreResult
import com.briqt.moke.data.routeSpec
import com.briqt.moke.data.summary
import com.briqt.moke.net.NetworkException
import com.briqt.moke.net.NetworkRecovery
import com.briqt.moke.net.RecoveryKind
import com.briqt.moke.net.TailnetDevice
import com.briqt.moke.net.describe
import com.briqt.moke.sync.SyncError
import com.briqt.moke.sync.SyncOutcome
import com.briqt.moke.sync.SyncSettings
import com.briqt.moke.sync.WebDavConfig
import com.briqt.moke.terminal.HostTerminalSession
import com.briqt.moke.terminal.PreviewTransport
import com.briqt.moke.terminal.sftp.DecodedText
import com.briqt.moke.terminal.sftp.FileEvidence
import com.briqt.moke.terminal.sftp.LineEnding
import com.briqt.moke.terminal.sftp.RemoteEntry
import com.briqt.moke.terminal.sftp.RemoteFileContent
import com.briqt.moke.terminal.sftp.SaveReply
import com.briqt.moke.terminal.sftp.SftpAttributes
import com.briqt.moke.terminal.sftp.TextCharset
import com.briqt.moke.terminal.sftp.TransferStorage
import com.briqt.moke.terminal.sftp.ViewerFormat
import com.briqt.moke.terminal.sftp.testRow
import com.briqt.moke.terminal.TerminalController
import com.briqt.moke.terminal.sftp.FileOrigin
import com.briqt.moke.ui.theme.fitting
import com.termux.view.TerminalView
import java.io.IOException
import java.time.Duration
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowChoreographer
import org.robolectric.shadows.ShadowDialog
import kotlinx.coroutines.CancellationException

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class RecoveryUiTest {
    private val app = ApplicationProvider.getApplicationContext<Application>()

    private lateinit var page: ComponentActivity

    private fun nodes(node: SemanticsNode): List<SemanticsNode> = listOf(node) + node.children.flatMap(::nodes)
    private fun SemanticsNode.text() = config.getOrNull(SemanticsProperties.Text)?.firstOrNull()?.text

    private fun screen(
        content: @Composable () -> Unit,
        submit: Boolean = false,
        check: (List<SemanticsNode>) -> Unit,
    ) = steps(content) { rendered ->
        if (submit) rendered().tap(R.string.action_save)
        check(rendered())
    }

    private fun List<SemanticsNode>.tap(label: Int) {
        val target = single { node ->
            SemanticsActions.OnClick in node.config && nodes(node).any { it.text() == app.getString(label) }
        }
        assertTrue(target.config[SemanticsActions.OnClick].action!!.invoke())
    }

    /** [script] renders again after each step it takes. */
    private fun steps(content: @Composable () -> Unit, script: (rendered: () -> List<SemanticsNode>) -> Unit) {
        ShadowChoreographer.setPaused(true)
        ShadowChoreographer.setFrameDelay(Duration.ofMillis(16))
        val activity = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        try {
            page = activity.get()
            page.setContent(content = content)
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(500))
            /** The page, or the dialog in front of it. */
            fun root() = (ShadowDialog.getLatestDialog()?.takeIf { it.isShowing }?.window ?: activity.get().window)
                .decorView.allViews.filterIsInstance<RootForTest>().single()
            fun rendered(): List<SemanticsNode> {
                // Allow asynchronous loads and the subsequent scaffold layout to complete.
                repeat(8) {
                    Snapshot.sendApplyNotifications()
                    shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(32))
                    root().measureAndLayoutForTest()
                }
                val root = root()
                root.updateSemanticsForTest()
                return nodes(root.semanticsOwner.unmergedRootSemanticsNode)
            }
            script(::rendered)
        } finally {
            activity.pause().stop().destroy()
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(50))
        }
    }

    @Test fun aNetworkFailureSaysWhatMayHelp() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        fun text(code: String) = NetworkException(code, NetworkEntry(id = "n", name = "Home").summary(), "").describe(app)
        assertEquals("“Home” is temporarily unavailable. Try again shortly.", text("BUSY"))
        assertEquals("Too many networks are in use at once. Try again shortly or close some sessions.", text("LIMIT"))
    }

    /** Going back asks the save to stop, and what the page does then depends on what became of the save. */
    @Test fun goingBackWaitsForWhatBecameOfTheSave() {
        val settings = SyncSettings(WebDavConfig("https://example.invalid", "u", "p"), "backup-password")
        val stopped = SyncOutcome.Failed(SyncError.Storage)
        val unknown = SyncOutcome.Failed(SyncError.Unconfirmed)
        for (edited in listOf(false, true)) for (first in listOf(stopped, SyncOutcome.Ok(Unit), unknown)) {
            val case = "$edited $first"
            class Save(val url: String, val stop: Job, val answer: CompletableDeferred<SyncOutcome<Unit>> = CompletableDeferred())
            val saves = mutableListOf<Save>()
            var closed = 0
            fun back() = page.onBackPressedDispatcher.onBackPressed()
            fun List<SemanticsNode>.save() = single { node ->
                SemanticsActions.OnClick in node.config && nodes(node).any { it.text() in listOf(app.getString(R.string.action_save), app.getString(R.string.sync_connecting)) }
            }
            fun List<SemanticsNode>.saving() = SemanticsProperties.Disabled in save().config
            fun List<SemanticsNode>.shows(text: Int) = any { it.text() == app.getString(text) }
            steps({
                WebDavEditScreen(settings, onSave = { config, _, stop ->
                    Save(config.url, stop).also { saves += it }.answer.await()
                }, onRemove = { false }, onClose = { closed++ })
            }) { rendered ->
                if (edited) {
                    val url = rendered().first { it.config.getOrNull(SemanticsProperties.EditableText)?.text == "https://example.invalid" }
                    url.config[SemanticsActions.SetText].action!!.invoke(AnnotatedString("https://other.invalid"))
                }
                rendered().tap(R.string.action_save)
                assertTrue(case, rendered().saving())
                assertFalse(case, saves.single().stop.isCompleted)
                back()
                back()
                // The settings may be stored already, so nothing is said to be discarded yet.
                val waiting = rendered()
                assertTrue(case, saves.single().stop.isCompleted)
                assertTrue(case, waiting.saving())
                assertFalse(case, waiting.shows(R.string.editor_discard_title))
                assertEquals(case, 0, closed)
                saves.single().answer.complete(first)
                val after = rendered()
                assertEquals(case, first == stopped && edited, after.shows(R.string.editor_discard_title))
                assertEquals(case, first == unknown, after.shows(R.string.sync_err_unconfirmed))
                assertFalse(case, after.shows(R.string.sync_err_storage))
                assertEquals(case, if (first is SyncOutcome.Ok || first == stopped && !edited) 1 else 0, closed)
                if (closed == 1) return@steps
                if (first == unknown) {
                    // Nothing can be said to be discarded, whether or not anything was entered.
                    back()
                    val leaving = rendered()
                    assertTrue(case, leaving.shows(R.string.editor_unconfirmed_title) && leaving.shows(R.string.sync_unconfirmed_leave))
                    assertFalse(case, leaving.shows(R.string.editor_discard_title))
                    if (!edited) {
                        leaving.tap(R.string.action_leave_page)
                        rendered()
                        assertEquals(case, 1, closed)
                        return@steps
                    }
                    leaving.tap(R.string.action_keep_editing)
                }
                // What was entered is still there, to be corrected and saved again.
                if (first == stopped) after.tap(R.string.action_keep_editing)
                val form = rendered()
                assertFalse(case, form.saving())
                form.tap(R.string.action_save)
                assertTrue(case, rendered().saving())
                assertEquals(case, "https://other.invalid", saves.last().url)
                assertFalse(case, saves.last().stop.isCompleted)
                saves.last().answer.complete(SyncOutcome.Ok(Unit))
                rendered()
                assertEquals(case, 2 to 1, saves.size to closed)
            }
        }
    }

    /** A deletion goes on after its page was left. What it did shows once it has ended, without a refresh by hand. */
    @Test fun theListOfBackupsWaitsForADeletionThatIsUnderWay() {
        val settings = SyncSettings(WebDavConfig("https://example.invalid", "u", "p"), "backup-password")
        var deleting by mutableStateOf(true)
        var lists = 0
        steps({
            SyncScreen(MokeViewModel.SyncSettingsState.Ready(settings), deleting, onList = { lists++; SyncOutcome.Ok(emptyList()) },
                onUpload = { error("Unexpected upload") }, onRetryConfig = {}, onSetup = {}, onOpen = {}, onBack = {})
        }) { rendered ->
            assertTrue(rendered().any { it.text() == app.getString(R.string.sync_loading) })
            assertEquals(0, lists)
            deleting = false
            assertTrue(rendered().any { it.text() == app.getString(R.string.sync_no_backups) })
            assertEquals(1, lists)
        }
    }

    /** The system enlarges small text more than large text, so a bar cannot be sized by its lines' nominal height. */
    @Test fun aBarKeepsItsUsualHeightAndHoldsItsLinesAtTheLargestSize() {
        for (scale in listOf(1f, 2f)) {
            RuntimeEnvironment.setFontScale(scale)
            var bar = 0.dp
            screen({
                val type = MaterialTheme.typography
                bar = 44.dp.fitting(type.titleSmall, type.labelSmall, around = 0.dp)
                Column {
                    Text("name", style = type.titleSmall)
                    Text("details", style = type.labelSmall)
                }
            }) { all ->
                val lines = all.filter { it.text() in setOf("name", "details") }.sumOf { it.size.height } / app.resources.displayMetrics.density
                assertTrue("$scale: $lines dp in $bar", lines <= bar.value + 1)
                if (scale == 1f) assertEquals(44.dp, bar)
            }
        }
    }

    /** The longest question there is, on a small screen with large text. */
    @Test @Config(qualifiers = "w320dp-h480dp") fun aLongSaveQuestionScrollsAndKeepsItsButtons() {
        RuntimeEnvironment.setFontScale(2f)
        val answers = mutableListOf<String>()
        for ((elsewhere, link, question) in listOf(
            Triple(false, null, R.string.sftp_save_matches_neither), Triple(true, null, R.string.sftp_save_elsewhere),
            Triple(false, "b", R.string.sftp_save_link), Triple(true, "b", R.string.sftp_save_elsewhere_link),
        )) screen({
            val evidence = FileEvidence("/a", SftpAttributes(1, 1, null, 0x8180u, null), link, link, null)
            val pending = EditorSave(
                7, "/a", 1, 1, "a", evidence, true, CheckedSave(written = false, CheckedFile.OTHER), elsewhere = elsewhere,
            )
            SaveQuestion(pending, app.getString(R.string.sftp_save_residue), { answers += "write $it" }, { answers += "leave $it" })
        }) { all ->
            answers.clear()
            val text = all.single { it.text()?.contains(app.getString(R.string.sftp_save_late)) == true }
            assertTrue(app.getString(question) in text.text()!!)
            val scroll = generateSequence(text) { it.parent }.mapNotNull { it.config.getOrNull(SemanticsProperties.VerticalScrollAxisRange) }
            assertTrue("the rest can be scrolled to", scroll.first().maxValue() > 0f)
            for (label in listOf(R.string.files_overwrite_confirm, R.string.action_cancel)) {
                val button = all.single { SemanticsActions.OnClick in it.config && nodes(it).any { n -> n.text() == app.getString(label) } }
                assertEquals("fully visible", button.size.height.toFloat(), button.boundsInRoot.height)
                assertTrue(button.config[SemanticsActions.OnClick].action!!.invoke())
            }
            assertEquals(listOf("write 7", "leave 7"), answers)
        }
    }

    /** A file is only deleted after the user saw its own name, which its provider may have changed. */
    @Test fun aTransferTakesItsFileAlongOnlyIfThatCanBeNamed() {
        for ((leftover, name) in listOf(
            TransferLeftover.OWNED to "item (1)", TransferLeftover.OWNED to null, TransferLeftover.KEPT to "item (1)",
        )) {
            val task = testRow("one").copy(leftover = leftover)
            val answer = CompletableDeferred<String?>()
            val taken = mutableListOf<Boolean>()
            steps({ RemoveTransferDialog(task, { answer.await() }, onDismiss = {}) { taken += it } }) { rendered ->
                val delete = leftover == TransferLeftover.OWNED && name != null
                val asks = app.getString(R.string.files_transfer_remove)
                assertEquals("$leftover $name", leftover != TransferLeftover.OWNED, rendered().any { it.text() == asks })
                answer.complete(name)
                val dialog = rendered()
                val text = app.getString(if (delete) R.string.transfer_remove_delete else R.string.transfer_remove_keep)
                assertTrue("$leftover $name", dialog.any { it.text() == (if (delete) name else task.name) + "\n" + text })
                dialog.tap(R.string.files_transfer_remove)
                assertEquals(listOf(delete), taken)
            }
        }
    }

    /** A dialog or menu about one place goes away when another is listed, and stays when the same is listed again. */
    @Test fun whatIsAskedAboutAListingEndsWithIt() {
        fun listing(address: String, size: Long = 1, key: String = "SHA256:first"): FilesUiState {
            val host = Host(id = "h", host = address).summary()
            val origin = FileOrigin(EffectiveTarget(host.routeSpec(), null, null), HostKeys(key, null))
            return FilesUiState(host, "/a", listOf(RemoteEntry("doc", "/a/doc", false, false, size, 1, "", origin)), origin, browsingActive = true)
        }
        var state by mutableStateOf(listing("old"))
        val asked = mutableListOf<Pair<String, FileOrigin?>>()
        steps({
            FilesScreen(
                state = state, tasks = emptyList(), sort = FilesSort.NAME, showHidden = false, onNavigate = { path, from -> asked += path to from },
                onRefresh = {}, onGoto = { _, _ -> false }, onMkdir = { _, _ -> false },
                onSort = {}, onShowHidden = {}, onUpload = {}, overwrite = null, onOverwriteConfirm = {}, onOverwriteCancel = {},
                onDownload = {}, onPickDownloadDir = {}, onSendToTerminal = null, onClearError = {}, onTaskResume = { _, _ -> },
                storage = TransferStorage.Loading, onRetryStorage = {}, onTaskCancel = {}, onTaskRemove = {}, onTaskDiscard = {},
                taskFileName = { null }, onClearFinished = {}, onBack = {},
                onBeforePickUpload = { path, from -> asked += path to from; false },
            )
        }) { rendered ->
            /** Menus are windows of their own. */
            fun all(): List<SemanticsNode> {
                rendered()
                return WindowInspector.getGlobalWindowViews().flatMap { it.allViews.filterIsInstance<RootForTest>() }.flatMap {
                    it.measureAndLayoutForTest()
                    it.updateSemanticsForTest()
                    nodes(it.semanticsOwner.unmergedRootSemanticsNode)
                }
            }
            fun shows(label: Int) = all().any { it.text() == app.getString(label) }
            fun SemanticsNode.labelled(label: String) =
                nodes(this).any { it.text() == label || label in it.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty() }
            fun act(label: String, action: SemanticsPropertyKey<AccessibilityAction<() -> Boolean>>) =
                assertTrue(all().last { action in it.config && it.labelled(label) }.config[action].action!!.invoke())
            // The row above and the upload button go with the folder they are shown with.
            act("..", SemanticsActions.OnClick)
            act(app.getString(R.string.files_upload_here), SemanticsActions.OnClick)
            assertEquals(listOf("/" to state.origin, "/a" to state.origin), asked)
            val doc = app.getString(R.string.files_file_description, "doc")
            for ((menu, prompt) in listOf(
                R.string.files_new_file to R.string.files_file_name, R.string.files_new_folder to R.string.files_folder_name,
                R.string.files_goto to R.string.webdav_directory, null to R.string.action_rename,
            )) {
                // Another place by its settings, or another machine at the same one.
                for (next in listOf(listing("new"), listing("old", key = "SHA256:second"))) {
                    state = listing("old")
                    if (menu == null) act(doc, SemanticsActions.OnLongClick) else {
                        act(app.getString(R.string.action_more), SemanticsActions.OnClick)
                        act(app.getString(menu), SemanticsActions.OnClick)
                    }
                    assertTrue(app.getString(prompt), shows(prompt))
                    state = listing("old", size = 2)
                    assertTrue(app.getString(prompt), shows(prompt))
                    state = next
                    assertTrue(app.getString(prompt), !shows(prompt))
                }
            }
        }
    }

    /** The renderer dies under a save. What the save came to stays until the user reads the file again or leaves. */
    @Test fun aCrashedEditorKeepsTheEndOfItsSave() {
        val evidence = FileEvidence("/a", SftpAttributes(1, 1, null, 0x8180u, null), null, null, null)
        val request = EditorSave(7, "/a", 1, 1, "B", evidence, false)
        val wire = SaveEvidence("/a", SftpAttrs(1uL, 1u, null, null, 0x8180u), null, null)
        for ((result, moved) in listOf(SaveResult.Unknown(SaveStage.RENAME, true) to false, SaveResult.Committed(wire) to true, SaveResult.Committed(wire) to false)) {
            var state by mutableStateOf(FileViewerUiState(
                active = true, path = "/a", name = "a", docMode = DocViewMode.EDIT, dirty = true, savingId = 7,
                editRevision = if (moved) 2 else 1, documentRevision = 1,
                content = RemoteFileContent.Text(evidence.snapshot(), ViewerFormat.CODE_OR_TEXT, DecodedText("A", TextCharset.UTF_8, false, LineEnding.LF)),
            ))
            val taken = mutableListOf<String>()
            steps({
                FileViewerScreen(
                    state = state, hostId = "h", onRetry = { taken += "read" }, onLoadTail = {}, onToggleWrap = {},
                    onSetDocMode = { taken += "mode" }, onSavedShown = { taken += "shown" }, onEditorLost = { state = state.editorLost() },
                    onEditorState = { count, dirty, undo, redo -> state = state.editorChanged(count, dirty, undo, redo) }, onSave = {},
                    onConfirmConflictOverwrite = {}, onDismissConflict = {}, onClearSaveError = {}, onDownload = {},
                    onDownloadExternal = { null }, onRecover = {}, onBack = { taken += "back" },
                )
            }) { rendered ->
                rendered()
                val web = page.window.decorView.allViews.filterIsInstance<WebView>().single()
                shadowOf(web).webViewClient.onRenderProcessGone(web, object : RenderProcessGoneDetail() {
                    override fun didCrash() = true
                    override fun rendererPriorityAtExit() = 0
                })
                rendered()
                state = state.finishSave(request, SaveReply(result), if (result is SaveResult.Committed) "" else "in doubt")
                val lost = result !is SaveResult.Committed || moved
                val texts = rendered().mapNotNull { it.text() }
                assertEquals(lost, app.getString(R.string.viewer_editor_gone_message) in texts)
                assertEquals(!lost, app.getString(R.string.viewer_render_gone_message) in texts)
                assertEquals(result !is SaveResult.Committed, "in doubt" in texts)
                assertEquals(lost, state.unsaved)
                rendered().tap(if (lost) R.string.viewer_read_again else R.string.action_retry)
                val back = rendered().single { app.getString(R.string.action_back) in it.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty() }
                assertTrue(generateSequence(back) { it.parent }.first { SemanticsActions.OnClick in it.config }.config[SemanticsActions.OnClick].action!!.invoke())
                assertEquals(listOf("read", "back"), taken)
            }
        }
    }

    @Test fun engineInitializationFailureRemainsVisibleWhenReturningToTheTerminal() {
        val controller = TerminalController(app)
        // A terminal that never started reports the failure the way a failed engine does.
        val preview = PreviewTransport(app)
        val session = HostTerminalSession(preview, controller)
        try {
            session.onEngineFailure()
            shadowOf(Looper.getMainLooper()).idle()
            val view = TerminalView(app, null)
            screen({ TerminalCanvas(view, controller, Modifier) }) { all ->
                val message = all.single { it.text() == app.getString(R.string.terminal_engine_error) }
                assertTrue(message.size.width > 0 && message.size.height > 0)
            }
        } finally {
            session.dispose()
        }
    }

    @Test fun viewerHasOneWorkingRetryAlongsideOnlyDistinctCorrections() {
        for (kind in listOf(null, RecoveryKind.RETRY, RecoveryKind.EDIT_HOST, RecoveryKind.LOGIN_NETWORK, RecoveryKind.EDIT_NETWORK)) {
            val recovery = kind?.let { NetworkRecovery(it) }
            var retries = 0
            var correction: NetworkRecovery? = null
            screen({
                ViewerErrorState("error", "current", recovery, { retries++ }, { correction = it })
            }) { all ->
                val buttons = all.filter { SemanticsActions.OnClick in it.config }
                val correcting = kind != null && kind != RecoveryKind.RETRY
                assertEquals(if (correcting) 2 else 1, buttons.size)
                val retry = buttons.single { button -> nodes(button).any { it.text() == app.getString(R.string.action_retry) } }
                assertTrue(retry.config[SemanticsActions.OnClick].action!!.invoke())
                assertEquals(1, retries)
                assertEquals(null, correction)
                if (correcting) {
                    assertTrue(buttons.single { it !== retry }.config[SemanticsActions.OnClick].action!!.invoke())
                    assertEquals(recovery, correction)
                }
            }
        }
    }

    @Test fun deletedRecordsOfferOnlyBackWhileStorageErrorsAllowRetry() {
        for (failure in listOf(StoreFailure.MISSING, StoreFailure.UNREADABLE, StoreFailure.IO)) {
            screen({
                EditorRecord<String>("record", R.string.host_edit_title, { StoreResult.Failed(failure) }, {}) {
                    error("Unavailable record")
                }
            }) { all ->
                assertTrue("$failure: " + all.mapNotNull { it.text() }, all.any { it.text() == app.getString(storeFailureMessage(failure)) })
                assertEquals(failure != StoreFailure.MISSING, all.any { it.text() == app.getString(R.string.action_retry) })
                assertTrue(all.any { it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains(app.getString(R.string.action_back)) == true })
            }
        }
    }

    @Test fun unavailableNetworkAndSharedKeyStoreEachHaveOneExplanation() {
        val jump = Host(authType = AuthType.KEY, keyId = "key", networkId = "network")
        for (jumpId in listOf("", jump.id)) {
            screen({
                HostEditScreen(
                    initial = Host(authType = AuthType.KEY, keyId = "key", networkId = "network", jumpHostId = jumpId),
                    allHosts = listOf(jump.summary()), onSave = { error("Unexpected save") }, onCancel = {},
                    keyState = ListState.Unreadable, networkState = ListState.Unreadable,
                )
            }) { all ->
                val labels = all.mapNotNull { it.text() }
                assertEquals(1, labels.count { it == app.getString(R.string.keys_unreadable) })
                assertEquals(1, labels.count { it == app.getString(R.string.networks_unreadable) })
            }
        }
    }

    private val tailnet = NetworkEntry(name = "net", kind = NetworkKind.TAILSCALE, controlUrl = "https://a.example")
    private var phase by mutableStateOf(TailnetPhase.NOT_LOGGED_IN)
    /** The network cannot be saved, logged out of or deleted, and nothing is sent. */
    private var refused = false
    /** What each login sent: the key and the control server. */
    private val sent = mutableListOf<Pair<String, String>>()

    private fun loginForm(script: (rendered: () -> List<SemanticsNode>) -> Unit) = steps({
        NetworkEditScreen(
            kind = tailnet.kind, initial = tailnet, networks = listOf(tailnet.summary()),
            live = MokeViewModel.NetworkLive(phases = mapOf(tailnet.id to phase)), loginFlows = emptyMap(),
            hostsUsing = { 0 }, moshHostsUsing = { 0 }, liveSessionsUsing = { 1 }, fileNetworks = emptySet(), onWatch = {},
            onSave = { _, _ -> error("Unexpected save") },
            onLogin = { saved, key, _ ->
                if (refused) StoreResult.Failed(StoreFailure.IO) else { sent += key to saved.controlUrl; StoreResult.Saved(saved) }
            },
            onReopenLogin = {}, onCancelLogin = {}, onLogout = {
                if (refused) StoreResult.Failed(StoreFailure.CONFLICT) else { phase = TailnetPhase.NOT_LOGGED_IN; StoreResult.Saved(Unit) }
            },
            onDelete = { if (refused) StoreResult.Failed(StoreFailure.IO) else error("Unexpected delete") }, onClose = { error("Unexpected close") },
        )
    }, script)

    private fun SemanticsNode.type(text: String) = assertTrue(config[SemanticsActions.SetText].action!!.invoke(AnnotatedString(text)))
    private fun List<SemanticsNode>.fields() = filter { SemanticsActions.SetText in it.config }
    private fun List<SemanticsNode>.typeKey(text: String) = fields().last().type(text)
    /** The field below the name. */
    private fun List<SemanticsNode>.typeServer(text: String) = fields()[1].type(text)

    /** The login may be gone by then, so neither the form nor the storage is what to look at. */
    @Test fun aNetworkThatWasNotRemovedForSureIsToBeLookedAtAgain() {
        phase = TailnetPhase.LOGGED_IN
        refused = true
        loginForm { rendered ->
            for ((button, confirm, said) in listOf(
                Triple(R.string.action_logout, R.string.action_logout, listOf(R.string.network_logout_unconfirmed)),
                Triple(R.string.network_delete, R.string.action_delete, listOf(R.string.network_delete_unconfirmed, R.string.network_delete_check_login)),
            )) {
                rendered().tap(button)
                rendered().tap(confirm)
                val labels = rendered().mapNotNull { it.text() }
                assertEquals("$labels", 1, labels.count { it == said.joinToString("\n", transform = app::getString) })
                val saving = listOf(R.string.store_save_failed, R.string.store_failure_conflict, R.string.store_failure_io).map(app::getString)
                assertTrue("$labels", labels.none { label -> saving.any { it in label } })
            }
        }
    }

    @Test fun aKeyThatDidNotLogInYetIsKeptForTheNextTry() {
        phase = TailnetPhase.EXPIRED
        loginForm { rendered ->
            rendered().tap(R.string.field_auth_key)
            rendered().typeKey("key-1")
            repeat(2) { rendered().tap(R.string.action_login) }
            rendered()
            assertEquals(listOf("key-1", "key-1"), sent.map { it.first })
            // It logged in: there is no key left to use for another login. The node may have stopped again before the
            // page saw it running.
            for (done in listOf(TailnetPhase.ACTIVE, TailnetPhase.LOGGED_IN)) {
                val logins = sent.size
                phase = done
                rendered()
                phase = TailnetPhase.EXPIRED
                rendered().tap(R.string.action_login)
                rendered()
                assertEquals(logins, sent.size)
                rendered().typeKey("key-2")
                rendered().tap(R.string.action_login)
                rendered()
                assertEquals(logins + 1, sent.size)
            }

            phase = TailnetPhase.LOGGED_IN
            rendered().tap(R.string.action_logout)
            rendered().tap(R.string.action_logout)
            rendered()
            assertEquals(TailnetPhase.NOT_LOGGED_IN, phase)
            rendered().tap(R.string.action_login)
            rendered()
            assertEquals(4, sent.size)
        }
    }

    @Test fun aKeyIsOnlyForTheServerItWasSentTo() = loginForm { rendered ->
        fun login() { rendered().tap(R.string.action_login); rendered() }
        rendered().tap(R.string.field_auth_key)
        // Not sent yet: it waits for the right address.
        rendered().typeKey("key-1")
        refused = true
        login()
        refused = false
        rendered().typeServer("https://b.example")
        rendered().tap(R.string.action_save_and_login)
        login()
        assertEquals(List(2) { "key-1" to "https://b.example" }, sent)
        rendered().typeServer("https://c.example")
        rendered().tap(R.string.action_save_and_login)
        rendered()
        assertEquals(2, sent.size)
        // Nor does it come back with the address.
        rendered().typeServer("https://b.example")
        login()
        assertEquals(2, sent.size)
        rendered().typeKey("key-2")
        login()
        // Another key took its place, which was not sent yet.
        rendered().typeKey("key-3")
        rendered().typeServer("https://c.example")
        rendered().tap(R.string.action_save_and_login)
        rendered()
        assertEquals(listOf("key-2" to "https://b.example", "key-3" to "https://c.example"), sent.drop(2))
        // The official server is another one as well.
        rendered().tap(R.string.control_official)
        rendered().tap(R.string.control_self_hosted)
        login()
        assertEquals(4, sent.size)
    }

    private val devices = List(40) { TailnetDevice("$it", "device-$it", "device-$it.example.", listOf("100.64.0.$it"), "linux", online = true, tailscaleSsh = false) }
    /** Answers the first request; [offline] ends every later one with a failure. */
    private fun devicePicker(script: (rendered: () -> List<SemanticsNode>, offline: CompletableDeferred<Unit>) -> Unit) {
        val offline = CompletableDeferred<Unit>()
        var asked = 0
        steps({
            TailnetDevicePicker(tailnet.summary(), load = {
                if (asked++ > 0) { offline.await(); throw IOException("offline") }
                devices
            }, onSelect = { error("Unexpected choice") }, onOpenNetwork = {}, onDismiss = {})
        }) { rendered -> script(rendered, offline) }
    }
    private fun List<SemanticsNode>.list() = single { SemanticsActions.ScrollToIndex in it.config }
    private fun List<SemanticsNode>.scrollTo(index: Int) = assertTrue(list().config[SemanticsActions.ScrollToIndex].action!!.invoke(index))
    private fun List<SemanticsNode>.refresh() = assertTrue(single {
        SemanticsActions.OnClick in it.config && it.config.getOrNull(SemanticsProperties.ContentDescription) == listOf(app.getString(R.string.action_refresh))
    }.config[SemanticsActions.OnClick].action!!.invoke())
    /** How much of the text's height is in view, from 0 to 1. */
    private fun List<SemanticsNode>.inView(text: String) = filter { it.text() == text }.maxOfOrNull { it.boundsInRoot.height / it.size.height } ?: 0f
    private fun List<SemanticsNode>.inView(text: Int) = inView(app.getString(text))

    @Test @Config(qualifiers = "w360dp-h780dp") fun aRefreshThatFailedShowsWhyThoughTheDevicesWereScrolled() {
        devicePicker { rendered, offline ->
            rendered().refresh()
            rendered().scrollTo(30)
            assertTrue(rendered().inView(R.string.tailnet_choose_device) == 0f)
            offline.complete(Unit)
            val all = rendered()
            for (text in listOf(R.string.tailnet_choose_device, R.string.tailnet_devices_error, R.string.tailnet_devices_stale, R.string.action_retry)) {
                assertTrue(app.getString(text), all.inView(text) > .99f)
            }
            val reason = all.single { it.text() == app.getString(R.string.tailnet_devices_error) }
            assertTrue(generateSequence(reason) { it.parent }.any { SemanticsProperties.LiveRegion in it.config })
        }
    }

    /** The window is not low by itself. Its keyboard and large text leave no room for anything fixed above the devices. */
    @Test @Config(qualifiers = "w360dp-h500dp") fun aSearchUnderTheKeyboardKeepsItsFocusTheDevicesAndTheWayOut() {
        RuntimeEnvironment.setFontScale(2f)
        val density = app.resources.displayMetrics.density
        fun keyboard(height: Int) = ShadowDialog.getLatestDialog().window!!.decorView.run {
            ViewCompat.dispatchApplyWindowInsets(this, WindowInsetsCompat.Builder()
                .setInsets(WindowInsetsCompat.Type.ime(), Insets.of(0, 0, 0, (height * density).toInt())).setVisible(WindowInsetsCompat.Type.ime(), height > 0).build())
        }
        devicePicker { rendered, offline ->
            fun search() = rendered().single { SemanticsActions.SetText in it.config }
            fun assertSearching() {
                assertEquals("device-3", search().config[SemanticsProperties.EditableText].text)
                assertTrue(search().config[SemanticsProperties.Focused])
            }
            assertTrue(search().config[SemanticsActions.RequestFocus].action!!.invoke())
            keyboard(320)
            search().type("device-3")
            assertSearching()
            val room = rendered().list().boundsInRoot.height / density
            assertTrue("$room", room in 60f..180f)
            rendered().scrollTo(3)
            assertTrue(rendered().inView("device-3") > .99f)
            assertSearching()
            rendered().scrollTo(0)
            rendered().refresh()
            offline.complete(Unit)
            assertTrue(rendered().inView(R.string.tailnet_devices_error) > .99f)
            assertSearching()
            rendered().list().config[SemanticsActions.ScrollBy].action!!.invoke(0f, 60 * density)
            assertTrue(rendered().inView(R.string.action_retry) > .99f)
            keyboard(0)
            assertSearching()
        }
    }

    /** A saved fingerprint outlives its network, whose ID means nothing to the user. */
    @Test fun aFingerprintOfADeletedNetworkIsNamedByItsAddress() {
        val host = Host(host = "server", username = "me", networkId = "gone-id")
        steps({
            HostEditScreen(initial = host, allHosts = emptyList(), onSave = { error("Unexpected save") }, onCancel = {}, savedFingerprint = { "SHA256:saved" })
        }) { rendered ->
            rendered().tap(R.string.host_more_options)
            rendered().tap(R.string.hostkey_clear)
            val question = app.getString(R.string.hostkey_clear_confirm, "server:22 · " + app.getString(R.string.network_missing_option))
            assertTrue(rendered().any { it.text() == question })
        }
    }

    /** Otherwise the send buttons end up below the edge of a small split screen. */
    @Test @Config(qualifiers = "w360dp-h300dp") fun aLongTextLeavesRoomForTheTerminalInALowWindow() {
        screen({ TextBlockComposer(List(20) { "line $it" }.joinToString("\n"), {}, {}, { _, _ -> }) }) { all ->
            val send = all.single { node -> SemanticsActions.OnClick in node.config && nodes(node).any { it.text() == app.getString(R.string.composer_send_enter) } }
            val bottom = (send.positionInRoot.y + send.size.height) / app.resources.displayMetrics.density
            assertTrue("$bottom", bottom in 100f..300f - 44 - 24 - 68)
        }
    }

    @Test fun aTapStillBeingCheckedEndsWithItsTab() {
        val host = Host(host = "target").summary()
        var settled = CompletableDeferred<MokeViewModel.Preflight>()
        var asked = 0
        val connected = mutableListOf<String>()
        var tab by mutableStateOf(HomeTab.Connections)
        steps({
            HomeScreen(
                tab = tab, onTab = { tab = it }, hosts = listOf(host), credentialsUnreadable = false, sessions = emptyList(),
                hostGroupOrder = emptyList(), hostCollapsedGroups = emptySet(), onReorderHostGroups = {}, onToggleHostGroupCollapse = {},
                sessionGroupBy = GroupBy.HOST, sessionSortBy = SortBy.MANUAL, onSessionGroupBy = {}, onSessionSortBy = {},
                sessionGroupOrder = emptyList(), sessionCollapsedGroups = emptySet(), onReorderSessionGroups = {},
                onToggleSessionGroupCollapse = {}, onAddHost = {}, onEditHost = {}, onOpenHostFiles = {}, onDuplicateHost = {},
                onDeleteHost = {}, onConnectHost = { connected += it.id }, onReorderHosts = {}, onOpenSession = {},
                onCloseSession = {}, onCloseEndedSessions = {}, onDuplicateSession = {}, onReorderSessions = {},
                keyboardMode = KeyboardMode.entries.first(), confirmClose = false, updateInfo = null, onOpenAppearance = {},
                onOpenTerminalSettings = {}, onOpenAbout = {}, preflight = { _, _ -> asked++; settled.await() },
            )
        }) { rendered ->
            val title = app.getString(R.string.preflight_refused_title)
            // The user turns to another tab, and it settles in the same moment. Or a notification does, before it settles.
            for ((round, late) in listOf(MokeViewModel.Preflight.Ok, MokeViewModel.Preflight.Refused("checking")).withIndex()) {
                settled = CompletableDeferred()
                generateSequence(rendered().last { it.text() == "target" }) { it.parent }
                    .first { SemanticsActions.OnClick in it.config }.config[SemanticsActions.OnClick].action!!.invoke()
                rendered()
                assertEquals(round + 1, asked)
                if (round == 0) rendered().tap(R.string.nav_settings) else {
                    tab = HomeTab.Sessions
                    rendered()
                }
                settled.complete(late)
                assertTrue(rendered().none { it.text() == title })
                tab = HomeTab.Connections
                assertTrue(rendered().none { it.text() == title })
                assertEquals(emptyList<String>(), connected)
            }
        }
    }

    @Test fun failedKeySaveShowsOneStorageDiagnostic() {
        screen({
            KeyEditScreen(
                initial = KeyEntry(name = "item", publicKey = "public"),
                createMode = KeyCreateMode.IMPORT,
                keys = emptyList(),
                onSave = { _, _ -> StoreResult.Failed(StoreFailure.IO) },
                onDelete = { error("Unexpected delete") },
                onClose = { error("Unexpected close") },
            )
        }, submit = true) { all ->
            val labels = all.mapNotNull { it.text() }
            assertEquals(1, labels.count { it == app.getString(R.string.store_failure_io) })
            assertTrue(labels.none { it.contains(app.getString(R.string.store_save_failed)) })
        }
    }

    @Test fun onlyAnotherHostIsLabeledAsAJumpHost() {
        val edit = NetworkRecovery(RecoveryKind.EDIT_HOST)
        assertEquals(R.string.action_edit_host, recoveryActionLabel(edit, "current"))
        assertEquals(R.string.action_edit_host, recoveryActionLabel(edit.copy(targetHostId = "current"), "current"))
        assertEquals(R.string.action_edit_jump_host, recoveryActionLabel(edit.copy(targetHostId = "jump"), "current"))
    }
}
