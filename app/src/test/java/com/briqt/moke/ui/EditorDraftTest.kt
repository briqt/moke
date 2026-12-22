package com.briqt.moke.ui

import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import com.briqt.moke.MokeApplication
import com.briqt.moke.core.uniffi.OperationId
import com.briqt.moke.core.uniffi.SaveEvidence
import com.briqt.moke.core.uniffi.SaveReason
import com.briqt.moke.core.uniffi.SaveResult
import com.briqt.moke.core.uniffi.SaveStage
import com.briqt.moke.core.uniffi.SftpAttrs
import com.briqt.moke.data.Host
import com.briqt.moke.data.NetworkEntry
import com.briqt.moke.data.NetworkKind
import com.briqt.moke.data.summary
import com.briqt.moke.net.NetworkCuts
import com.briqt.moke.terminal.sftp.DecodedText
import com.briqt.moke.terminal.sftp.FileEvidence
import com.briqt.moke.terminal.sftp.KernelFiles
import com.briqt.moke.terminal.sftp.LineEnding
import com.briqt.moke.terminal.sftp.RemoteFileContent
import com.briqt.moke.terminal.sftp.SaveReply
import com.briqt.moke.terminal.sftp.TextCharset
import com.briqt.moke.terminal.sftp.ViewerFormat
import com.briqt.moke.terminal.sftp.freeze
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadow.api.Shadow

private val opened = SaveEvidence("/doc", SftpAttrs(2uL, 1u, 0u, 0u, 0x8180u), null, null)

/** A page that opens "/doc" and leaves the end of every save to the test. */
@Implements(KernelFiles::class, isInAndroidSdk = false)
internal class HeldSave {
    class Asked(val body: String, val reviewOnly: Boolean) {
        val end = CompletableDeferred<SaveResult>()
        /** How the page stopped waiting for [end]. */
        val left = CompletableDeferred<Throwable?>()
    }
    val saves = Channel<Asked>(Channel.UNLIMITED)
    var unreadable = false

    @Implementation
    suspend fun inspectAndRead(path: String, confirmed: Boolean, onProgress: (Long, Long) -> Unit): RemoteFileContent =
        if (unreadable) throw java.io.IOException("unreadable") else RemoteFileContent.Text(opened.freeze().snapshot(), ViewerFormat.CODE_OR_TEXT, DecodedText("A\n", TextCharset.UTF_8, false, LineEnding.LF))

    @Implementation
    suspend fun saveTextFile(
        path: String, expected: FileEvidence, content: String, decodedMeta: DecodedText, reviewOnly: Boolean,
    ): SaveReply {
        val asked = Asked(content, reviewOnly)
        saves.send(asked)
        val end = runCatching { asked.end.await() }
        asked.left.complete(end.exceptionOrNull())
        return SaveReply(end.getOrThrow())
    }
}

/** What an open document keeps when its page, its save or its draft ends out of turn. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = MokeApplication::class, shadows = [PreviewTestStorage::class, HeldSave::class])
class EditorDraftTest {
    private val app = ApplicationProvider.getApplicationContext<MokeApplication>()
    private val network = NetworkEntry(id = "n", name = "n", kind = NetworkKind.TAILSCALE).summary()
    private lateinit var controller: FilesController
    private lateinit var held: HeldSave
    private val state get() = controller.viewerState.value

    @After fun closeKernel() = finishTerminalApplication()

    private fun document(test: suspend () -> Unit): Unit = runBlocking {
        controller = FilesController(app, this)
        try {
            attach()
            controller.openViewerPath("/doc", "doc", controller.state.value.origin)
            until { state.content != null }
            controller.setViewerDocMode(DocViewMode.EDIT)
            test()
        } finally {
            controller.close()
        }
    }

    private fun attach() {
        val page = KernelFiles(Host().summary(), null, app, network, expectedEpoch = 0)
        val field = FilesController::class.java.getDeclaredField("work").apply { isAccessible = true }
        @Suppress("UNCHECKED_CAST")
        (field.get(controller) as FilesWork<KernelFiles>).attach(page)
        held = Shadow.extract(page)
    }

    private suspend fun until(ready: () -> Boolean) = withTimeout(10_000) {
        while (!ready()) { shadowOf(Looper.getMainLooper()).idle(); yield() }
    }

    private suspend fun asked() = withTimeout(10_000) { held.saves.receive() }
    private suspend fun save(body: String): HeldSave.Asked = controller.saveViewerText(body).let { asked() }

    private suspend fun HeldSave.Asked.ends(result: SaveResult) { end.complete(result); until { !state.saving } }

    private fun revokeNetwork() =
        controller.cut(NetworkCuts(app.sessions.fileBinding() ?: OperationId(0u, 0u), mapOf(network.id to 1uL)))

    @Test(timeout = 30_000)
    fun aSaveWithoutAnAnswerIsCheckedEvenForTheOpenedText() = document {
        controller.updateViewerEditorState(state.savedCount, true, true, false)
        save("B\n").ends(SaveResult.Unknown(SaveStage.RENAME, true))
        // Undone to what was opened: the editor sees no difference, the file may hold B.
        controller.updateViewerEditorState(state.savedCount, false, false, true)
        assertTrue(state.unsaved)
        val check = save("A\n")
        assertTrue(check.reviewOnly)
        check.ends(SaveResult.NotWritten(SaveStage.VERIFY, SaveReason.Failed, false))
        assertTrue("a check that failed settles nothing", state.unsaved)
        save("A\n").ends(SaveResult.Conflict(opened, false))
        controller.dismissViewerConflict(checkNotNull(state.pendingSave).id)
        assertTrue("nor does a dismissed question", state.unsaved)
        save("A\n").ends(SaveResult.Conflict(opened, false))
        controller.confirmViewerConflictOverwrite(checkNotNull(state.pendingSave).id)
        val write = asked()
        assertFalse(write.reviewOnly)
        write.ends(SaveResult.Committed(opened))
        controller.viewerSavedShown(state.savedCount)
        assertFalse(state.unsaved)
    }

    @Test(timeout = 30_000)
    fun givingUpTheEditForgetsTheSaveInDoubt() = document {
        controller.updateViewerEditorState(state.savedCount, true, true, false)
        save("B\n").ends(SaveResult.PossiblyPartial(SaveStage.WRITE))
        controller.updateViewerEditorState(state.savedCount, false, false, false)
        controller.setViewerDocMode(DocViewMode.SOURCE)
        assertFalse(state.unsaved)
    }

    @Test(timeout = 30_000)
    fun aNewerDraftCanBeSavedAfterAWriteThatCouldNotBeReadBack() = document {
        controller.updateViewerEditorState(state.savedCount, true, true, false)
        val first = save("B\n")
        controller.updateViewerEditorState(state.savedCount, true, true, false)
        first.ends(SaveResult.CommittedNeedsRefresh(SaveReason.Failed))
        assertEquals(DocViewMode.EDIT, state.docMode)
        val check = save("C\n")
        assertTrue(check.reviewOnly)
        check.ends(SaveResult.Conflict(opened, false))
        assertNotNull(state.pendingSave)
        // Given up, B is shown. What is known of the file belongs to A and must not let B be edited on.
        controller.setViewerDocMode(DocViewMode.SOURCE)
        assertFalse(state.unsaved)
        assertTrue(state.saveError.isNotEmpty())
        controller.setViewerDocMode(DocViewMode.EDIT)
        assertEquals(DocViewMode.SOURCE, state.docMode)
    }

    @Test(timeout = 30_000)
    fun theFileCanBeReadAgainAfterTheEditorCrashed() = document {
        controller.updateViewerEditorState(state.savedCount, true, true, false)
        val sent = save("B\n")
        controller.viewerEditorLost()
        sent.ends(SaveResult.Unknown(SaveStage.RENAME, true))
        val said = state.saveError
        assertTrue(state.unsaved && said.isNotEmpty())
        held.unreadable = true
        controller.retryViewer()
        assertTrue("nothing was read yet", state.loading && state.unsaved)
        until { state.error.isNotEmpty() }
        assertTrue(state.unsaved)
        assertEquals(said, state.saveError)
        held.unreadable = false
        controller.retryViewer()
        until { state.content != null }
        assertFalse(state.unsaved)
        assertEquals("", state.saveError)
    }

    @Test(timeout = 30_000)
    fun aSaveStillReportsToItsDocumentAfterThePageEnded() {
        for (result in listOf(
            SaveResult.Committed(opened),
            SaveResult.Unknown(SaveStage.RENAME, true),
            SaveResult.NotWritten(SaveStage.WRITE, SaveReason.Failed, false),
            SaveResult.Conflict(opened, false),
        )) document {
            controller.updateViewerEditorState(state.savedCount, true, true, false)
            val sent = save("B\n")
            revokeNetwork()
            assertTrue("the save is still on its way", state.saving)
            sent.ends(result)
            assertEquals(if (result is SaveResult.Committed) 1 else 0, state.savedCount)
            if (result is SaveResult.Committed) controller.viewerSavedShown(1)
            assertEquals(result !is SaveResult.Committed, state.unsaved)
            // Its page is gone, so a question could not be answered.
            assertNull(state.pendingSave)
            assertEquals(result !is SaveResult.Committed, state.saveError.isNotEmpty())
            attach()
            if (result !is SaveResult.Committed) assertEquals(result is SaveResult.Unknown, save("B\n").reviewOnly)
        }
    }

    @Test(timeout = 30_000)
    fun theSamePathOpenedAgainTakesNothingFromTheOldSave() = document {
        controller.updateViewerEditorState(state.savedCount, true, true, false)
        val old = save("B\n")
        controller.openViewerPath("/doc", "doc", controller.state.value.origin)
        until { state.content != null }
        assertTrue("nobody waits for the old save any more", withTimeout(10_000) { old.left.await() } is CancellationException)
        assertEquals(0, state.savedCount)
        assertFalse(state.saving || state.unsaved)
        assertEquals("A\n", (state.content as RemoteFileContent.Text).decoded.text)
    }
}
