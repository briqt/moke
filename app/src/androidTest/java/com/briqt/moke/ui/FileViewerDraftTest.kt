package com.briqt.moke.ui

import android.webkit.WebView
import androidx.activity.compose.setContent
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.mutableStateOf
import androidx.core.view.allViews
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.briqt.moke.core.uniffi.SaveEvidence
import com.briqt.moke.core.uniffi.SaveResult
import com.briqt.moke.core.uniffi.SftpAttrs
import com.briqt.moke.terminal.sftp.DecodedText
import com.briqt.moke.terminal.sftp.LineEnding
import com.briqt.moke.terminal.sftp.RemoteFileContent
import com.briqt.moke.terminal.sftp.SaveReply
import com.briqt.moke.terminal.sftp.TextCharset
import com.briqt.moke.terminal.sftp.ViewerFormat
import com.briqt.moke.terminal.sftp.freeze
import com.briqt.moke.ui.MokeActivityFixture.Companion.await
import com.briqt.moke.ui.theme.MokeTheme
import java.util.concurrent.CopyOnWriteArrayList
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/** The viewer page with its bundled editor in a real renderer. Only the save itself is answered by the test. */
@RunWith(AndroidJUnit4::class)
class FileViewerDraftTest {
    private val evidence = SaveEvidence("/a.txt", SftpAttrs(2uL, 1u, 0u, 0u, 0x8180u), null, null)
    private val viewer = mutableStateOf(evidence.freeze().let {
        FileViewerUiState(
            active = true, path = it.path, docMode = DocViewMode.EDIT, documentRevision = 1,
            content = RemoteFileContent.Text(
                it.snapshot(), ViewerFormat.CODE_OR_TEXT, DecodedText("A\n", TextCharset.UTF_8, false, LineEnding.LF),
            ),
        )
    })
    private val layer = mutableStateOf(false)
    @Volatile private var covered = false
    @Volatile private var submitted: String? = null
    /** Reports of the editor that have not reached the application yet, while there is a list to keep them. */
    @Volatile private var late: MutableList<() -> Unit>? = null

    private fun MokeActivityFixture.js(script: String) = onActivity { activity ->
        activity.window.decorView.allViews.filterIsInstance<WebView>().single().evaluateJavascript(script, null)
    }

    private fun MokeActivityFixture.type(text: String) =
        js("document.querySelector('.cm-content').focus();document.execCommand('insertText',false,'$text')")

    private fun MokeActivityFixture.text(): String {
        submitted = null
        js("MokeViewer.requestSave()")
        await("text submitted") { submitted != null }
        return checkNotNull(submitted)
    }

    private fun MokeActivityFixture.edit() {
        onActivity { it.setContent { MokeTheme { Page() } } }
        await("document mounted") { viewer.value.editRevision > 0 }
    }

    /** Types "B" into "A" and sends it. */
    private fun MokeActivityFixture.save(): EditorSave {
        edit()
        type("B")
        await("typed") { viewer.value.dirty }
        val sent = text()
        return onActivity {
            val now = viewer.value
            viewer.value = now.copy(savingId = 7)
            EditorSave(7, now.path, now.documentRevision, now.editRevision, sent, evidence.freeze(), false)
        }
    }

    private fun MokeActivityFixture.written(request: EditorSave) =
        onActivity { viewer.value = viewer.value.finishSave(request, SaveReply(SaveResult.Committed(evidence)), "") }

    /** Undone to the opened text during the save. The answer overtakes the news that nothing differs from it. */
    @Test
    fun whatChangesDuringASaveStaysAndIsComparedWithWhatWasSaved() {
        MokeActivityFixture.open().use { fixture ->
            val request = fixture.save()
            val reports = CopyOnWriteArrayList<() -> Unit>()
            late = reports
            fixture.js("MokeViewer.undo()")
            assertEquals("A\n", fixture.text())
            await("undone") { reports.isNotEmpty() }
            val before = reports.size
            fixture.written(request)
            fixture.onActivity { reports.take(before).forEach { it() } }
            assertTrue("the opened text is not what the file holds now", viewer.value.unsaved)
            await("saved text compared") { reports.size > before }
            fixture.onActivity { late = null; reports.drop(before).forEach { it() } }
            assertTrue(viewer.value.dirty)
            assertEquals(DocViewMode.EDIT, viewer.value.docMode)
            fixture.type("C")
            await("still editing") { fixture.text() != "A\n" }
            fixture.js("MokeViewer.discardEdits('edit')")
            assertEquals(request.body, fixture.text())
        }
    }

    /** An input method can end a composition on the page a frame before the editor takes the text into its document. */
    @Test
    fun textOnItsWayIntoTheDocumentKeepsTheEditorOpen() {
        MokeActivityFixture.open().use { fixture ->
            fixture.edit()
            fixture.js(
                "const box=document.querySelector('.cm-content');document.createTreeWalker(box,4).nextNode().data+='C';" +
                    "box.dispatchEvent(new CompositionEvent('compositionend',{bubbles:true}));MokeViewer.markSaved('code',0)",
            )
            await("compared") { viewer.value.dirty }
            assertEquals(DocViewMode.EDIT, viewer.value.docMode)
            assertEquals("AC\n", fixture.text())
        }
    }

    @Test
    fun editingEndsWithTheSavedTextAndTakesNothingAfterIt() {
        MokeActivityFixture.open().use { fixture ->
            val request = fixture.save()
            fixture.written(request)
            await("editing ended") { viewer.value.docMode == DocViewMode.SOURCE }
            fixture.type("C")
            assertEquals(request.body, fixture.text())
            assertTrue(!viewer.value.unsaved)
        }
    }

    /** As the network page does while the user logs in for a save. */
    @Test
    fun aLayerOverTheEditorLeavesItsCaretAndItsHistory() {
        MokeActivityFixture.open().use { fixture ->
            fixture.edit()
            fixture.type("B")
            await("typed") { viewer.value.dirty }
            fixture.onActivity { layer.value = true }
            await("covered") { covered }
            fixture.onActivity { layer.value = false }
            await("uncovered") { !covered }
            fixture.type("C")
            assertEquals("BCA\n", fixture.text())
            // One step or two, depending on how fast it was typed.
            fixture.js("MokeViewer.undo();MokeViewer.undo()")
            assertEquals("A\n", fixture.text())
        }
    }

    @androidx.compose.runtime.Composable
    private fun Page() {
        if (layer.value) FullScreenLayer {
            DisposableEffect(Unit) {
                covered = true
                onDispose { covered = false }
            }
        }
        fun update(change: FileViewerUiState.() -> FileViewerUiState) { viewer.value = viewer.value.change() }
        FileViewerScreen(
            state = viewer.value, hostId = "h", onRetry = {}, onLoadTail = {}, onToggleWrap = {},
            onSetDocMode = { update { leaveEditor(it, "") } },
            onEditorState = { count, dirty, undo, redo ->
                val report = { update { editorChanged(count, dirty, undo, redo) } }
                late?.add(report) ?: report()
            },
            onSavedShown = { update { savedShown(it, "") } }, onEditorLost = { update { editorLost() } },
            onSave = { submitted = it }, onConfirmConflictOverwrite = {}, onDismissConflict = {}, onClearSaveError = {},
            onDownload = {}, onDownloadExternal = { _, _ -> null }, onRecover = {}, onBack = {},
        )
    }
}
