package com.briqt.moke.ui

import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import com.briqt.moke.MokeApplication
import com.briqt.moke.R
import com.briqt.moke.core.uniffi.HostKeys
import com.briqt.moke.core.uniffi.OperationId
import com.briqt.moke.core.uniffi.SaveEvidence
import com.briqt.moke.core.uniffi.SaveReason
import com.briqt.moke.core.uniffi.SaveResult
import com.briqt.moke.core.uniffi.SaveStage
import com.briqt.moke.core.uniffi.SftpAttrs
import com.briqt.moke.data.Host
import com.briqt.moke.data.NetworkEntry
import com.briqt.moke.data.Route
import com.briqt.moke.data.StoreResult.Saved
import com.briqt.moke.data.summary
import com.briqt.moke.localized
import com.briqt.moke.net.NetworkCuts
import com.briqt.moke.net.NetworkException
import com.briqt.moke.net.RecoveryKind
import com.briqt.moke.terminal.sftp.DecodedText
import com.briqt.moke.terminal.sftp.FileEvidence
import com.briqt.moke.terminal.sftp.FileOrigin
import com.briqt.moke.terminal.sftp.KernelFiles
import com.briqt.moke.terminal.sftp.LineEnding
import com.briqt.moke.terminal.sftp.RemoteEntry
import com.briqt.moke.terminal.sftp.RemoteFileContent
import com.briqt.moke.terminal.sftp.SaveReply
import com.briqt.moke.terminal.sftp.TextCharset
import com.briqt.moke.terminal.sftp.ViewerFormat
import com.briqt.moke.terminal.sftp.fileRoute
import com.briqt.moke.terminal.sftp.freeze
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import org.junit.After
import org.junit.Before
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.annotation.RealObject
import org.robolectric.util.ReflectionHelpers

/** Pages that open "/doc" and leave the end of every save to the test. */
@Implements(KernelFiles::class, isInAndroidSdk = false)
internal class HeldSave {
    class Asked(val page: KernelFiles, val body: String, val reviewOnly: Boolean, val connection: ULong, val answers: ULong?) {
        val end = CompletableDeferred<SaveResult>()
        /** How the page stopped waiting for [end]. */
        val left = CompletableDeferred<Throwable?>()
    }
    companion object {
        val opened = SaveEvidence("/doc", SftpAttrs(2uL, 1u, 0u, 0u, 0x8180u), null, null)
        var saves = Channel<Asked>(Channel.UNLIMITED)
        var unreadable = false
        var key = "SHA256:first"
        /** The only server the last read was to go to, if any. */
        var server: HostKeys? = null
        /** The page the document was read on. */
        var reader: KernelFiles? = null
        private var connections = 0uL
        fun reset() {
            saves = Channel(Channel.UNLIMITED)
            unreadable = false
            key = "SHA256:first"
            server = null
            reader = null
        }
    }
    @RealObject private lateinit var page: KernelFiles
    private val connection = ++connections

    @Implementation suspend fun ensureConnected() = Unit
    @Implementation suspend fun homePath() = "/"
    @Implementation suspend fun list(path: String) = listOf(
        RemoteEntry("sub", "/sub", true, false, 0, 1, "", ReflectionHelpers.getField(page, "target")),
        RemoteEntry("doc", "/doc", false, false, 2, 1, "", ReflectionHelpers.getField(page, "target")),
    )

    @Implementation
    suspend fun inspectAndRead(path: String, confirmed: Boolean, onProgress: (Long, Long) -> Unit, server: HostKeys?): RemoteFileContent {
        reader = page
        HeldSave.server = server
        if (unreadable) throw java.io.IOException("unreadable")
        return RemoteFileContent.Text(opened.freeze().snapshot(), ViewerFormat.CODE_OR_TEXT, DecodedText("A\n", TextCharset.UTF_8, false, LineEnding.LF),
            FileOrigin(ReflectionHelpers.getField(page, "target"), HostKeys(key, null)))
    }

    @Implementation suspend fun exportShared(path: String, name: String): java.io.File {
        reader = page
        return java.io.File.createTempFile("shared", name)
    }

    @Implementation
    suspend fun saveTextFile(
        path: String, expected: FileEvidence, content: String, decodedMeta: DecodedText, reviewOnly: Boolean,
        server: HostKeys, answers: ULong?,
    ): SaveReply {
        assertEquals(HostKeys("SHA256:first", null), server)
        val asked = Asked(page, content, reviewOnly, connection, answers)
        saves.send(asked)
        val end = runCatching { asked.end.await() }
        asked.left.complete(end.exceptionOrNull())
        return SaveReply(end.getOrThrow(), connection = connection)
    }
}

/** What an open document keeps when its page, its save or its draft ends out of turn. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = MokeApplication::class, shadows = [PreviewTestStorage::class, HeldSave::class])
class EditorDraftTest {
    private val opened = HeldSave.opened
    private val app = ApplicationProvider.getApplicationContext<MokeApplication>()
    private val network = NetworkEntry(name = "n-" + java.util.UUID.randomUUID(), proxyHost = "proxy.example")
    private val host = Host(host = "document.example", username = "u", networkId = network.id)
    private lateinit var controller: FilesController
    private val state get() = controller.viewerState.value

    @After fun closeKernel() = finishTerminalApplication()

    @Before fun store(): Unit = runBlocking {
        HeldSave.reset()
        app.maintenance?.join()
        assertTrue(app.kernelStores.putNetwork(network, false) is Saved)
        assertTrue(app.kernelStores.putHost(host, false) is Saved)
    }

    /** [behind] is how many logins the page the document is opened on has missed. */
    private fun document(behind: Long = 0, test: suspend () -> Unit): Unit = runBlocking {
        controller = FilesController(app, this)
        try {
            val saved = app.fileRoute(host.id)
            val route = saved.route as Route.Ok
            controller.open(route.host, route.jump, route.network, null, networkEpoch = saved.epoch - behind, binding = saved.root)
            until { controller.state.value.path.isNotEmpty() }
            controller.openViewerPath("/doc", "doc", controller.state.value.origin)
            until { state.content != null }
            controller.setViewerDocMode(DocViewMode.EDIT)
            test()
        } finally {
            controller.close()
        }
    }

    private suspend fun until(ready: () -> Boolean) = withTimeout(10_000) {
        while (!ready()) { shadowOf(Looper.getMainLooper()).idle(); yield() }
    }

    private suspend fun asked() = withTimeout(10_000) { HeldSave.saves.receive() }
    private suspend fun save(body: String): HeldSave.Asked = controller.saveViewerText(body).let { asked() }

    private suspend fun HeldSave.Asked.ends(result: SaveResult) { end.complete(result); until { !state.saving } }

    private fun revokeNetwork() =
        controller.cut(NetworkCuts(app.sessions.fileBinding() ?: OperationId(0u, 0u), mapOf(network.id to 1uL)))

    private fun type() = controller.updateViewerEditorState(state.savedCount, true, true, false)
    private fun assertNothingSent() = assertTrue(HeldSave.saves.tryReceive().isFailure)
    private fun stopped(reason: String) = app.localized(R.string.sftp_save_stopped, reason)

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
        HeldSave.unreadable = true
        controller.retryViewer()
        assertTrue("nothing was read yet", state.loading && state.unsaved)
        until { state.error.isNotEmpty() }
        assertTrue(state.unsaved)
        assertEquals(said, state.saveError)
        HeldSave.unreadable = false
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
            if (result !is SaveResult.Committed) assertEquals(result is SaveResult.Unknown, save("B\n").reviewOnly)
        }
    }

    @Test(timeout = 60_000)
    fun aSaveReplacesAPageThatEndedAndKeepsTheDocument() {
        for (ends in listOf("before the save", "under it", "unnoticed")) document(behind = if (ends == "unnoticed") 1 else 0) {
            val content = state.content
            type()
            if (ends == "before the save") revokeNetwork()
            // The second tap finds the first save reading the route.
            repeat(2) { controller.saveViewerText("B\n") }
            assertTrue(state.saving)
            if (ends == "under it") revokeNetwork()
            val sent = asked()
            assertNotSame(ends, HeldSave.reader, sent.page)
            assertSame(content, state.content)
            assertTrue(state.dirty && !sent.reviewOnly)
            sent.ends(SaveResult.Conflict(opened, false))
            controller.confirmViewerConflictOverwrite(checkNotNull(state.pendingSave).id)
            val write = asked()
            assertSame("a page that is as good as a new one stays", sent.page, write.page)
            assertNull(sent.answers)
            assertEquals("the answer is bound to the connection of its question", sent.connection, write.answers)
            write.ends(SaveResult.Committed(opened))
            assertEquals(1, state.savedCount)
            assertNothingSent()
        }
    }

    @Test(timeout = 30_000)
    fun aSaveDoesNotFollowItsHostElsewhere() = document {
        type()
        for (moved in listOf(host.copy(port = 2222), host.copy(networkId = ""), host.copy(networkId = "gone"))) {
            assertTrue(app.kernelStores.putHost(moved, true) is Saved)
            controller.saveViewerText("B\n")
            until { !state.saving }
            assertEquals(stopped(app.localized(R.string.sftp_save_other_target)), state.saveError)
            assertTrue(state.dirty)
            assertNothingSent()
        }
        // Set back to what it was, it leads to the same place again.
        assertTrue(app.kernelStores.putHost(host, true) is Saved)
        save("B\n").ends(SaveResult.Committed(opened))
        assertEquals("", state.saveError)
    }

    @Test(timeout = 30_000)
    fun anAnswerCountsOnlyForTheDraftAndThePageItWasAskedAbout() = document {
        for (change in listOf(::type, ::revokeNetwork)) {
            type()
            save("B\n").ends(SaveResult.Conflict(opened, false))
            controller.confirmViewerConflictOverwrite(checkNotNull(state.pendingSave).id)
            change()
            until { !state.saving }
            assertEquals(stopped(app.localized(R.string.sftp_save_answer_stale)), state.saveError)
            assertTrue(state.dirty && state.pendingSave == null)
            assertNothingSent()
        }
    }

    @Test(timeout = 30_000)
    fun aSaveThatWasStoppedSaysWhy() = document {
        type()
        for ((failure, said, help) in listOf(
            Triple(NetworkException("NEEDS_LOGIN", network.summary(), ""), stopped(app.localized(R.string.net_err_needs_login, network.name)), RecoveryKind.LOGIN_NETWORK),
            Triple(NetworkException("PROXY_AUTH", network.summary(), ""), stopped(app.localized(R.string.net_err_proxy_auth, network.name)), null),
            Triple(CancellationException(), app.localized(R.string.sftp_save_failed), null),
        )) {
            save("B\n").end.completeExceptionally(failure)
            until { !state.saving }
            assertEquals(said, state.saveError)
            assertTrue(state.dirty && state.unsettled == null)
            assertEquals(help, state.recovery?.kind)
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
