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
import com.briqt.moke.terminal.KnownHosts
import com.briqt.moke.terminal.sftp.DecodedText
import com.briqt.moke.terminal.sftp.FileEvidence
import com.briqt.moke.terminal.sftp.EnqueueResult
import com.briqt.moke.terminal.sftp.FileOrigin
import com.briqt.moke.terminal.sftp.OtherServerException
import com.briqt.moke.terminal.sftp.KernelFiles
import com.briqt.moke.terminal.sftp.LineEnding
import com.briqt.moke.terminal.sftp.RemoteEntry
import com.briqt.moke.terminal.sftp.RemoteFileContent
import com.briqt.moke.terminal.sftp.RemoteListing
import com.briqt.moke.terminal.sftp.SaveReply
import com.briqt.moke.terminal.sftp.TextCharset
import com.briqt.moke.terminal.sftp.ViewerFormat
import com.briqt.moke.terminal.sftp.fileRoute
import com.briqt.moke.terminal.sftp.freeze
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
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

/** Runs [block] while the store answers nobody, so that whoever reads a route is sure to wait for it. */
internal suspend fun MokeApplication.withRoutesHeld(block: suspend () -> Unit) = coroutineScope {
    val held = CompletableDeferred<Unit>()
    val release = CompletableDeferred<Unit>()
    val holder = launch(Dispatchers.Default) {
        kernelHost.withStoreRoot(kernelHost.storeRoot) {
            held.complete(Unit)
            release.await()
        }
    }
    try {
        withTimeout(10_000) { held.await() }
        block()
    } finally {
        release.complete(Unit)
        holder.join()
    }
}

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
        var unreadable: Exception? = null
        var key = "SHA256:first"
        /** The only server the last read was to go to, if any. */
        var server: HostKeys? = null
        /** The page the document was read on. */
        var reader: KernelFiles? = null
        /** Whether the document is so large that the user is asked before it is read. */
        var large = false
        /** Reads wait for this once they are on their way. */
        @Volatile var gate: CompletableDeferred<Unit>? = null
        private var connections = 0uL
        fun reset() {
            saves = Channel(Channel.UNLIMITED)
            unreadable = null
            key = "SHA256:first"
            server = null
            reader = null
            large = false
            gate = null
        }
    }
    @RealObject private lateinit var page: KernelFiles
    private val connection = ++connections
    private val origin get() = FileOrigin(ReflectionHelpers.getField(page, "target"), HostKeys(key, null))
    private fun snapshot() = opened.freeze().snapshot().copy(origin = origin)
    /** As the kernel does before it logs in. */
    private fun reach(server: HostKeys?) {
        HeldSave.server = server
        if (server != null && server != HostKeys(key, null)) throw OtherServerException("another server")
    }

    @Implementation suspend fun ensureConnected() = Unit
    @Implementation suspend fun homePath() = "/"
    @Implementation suspend fun list(path: String): RemoteListing {
        return RemoteListing(listOf(
            RemoteEntry("sub", "/sub", true, false, 0, 1, "", origin), RemoteEntry("doc", "/doc", false, false, 2, 1, "", origin),
        ), origin)
    }

    @Implementation
    suspend fun inspectAndRead(path: String, confirmed: Boolean, onProgress: (Long, Long) -> Unit, server: HostKeys?): RemoteFileContent {
        reader = page
        HeldSave.server = server
        gate?.await()
        unreadable?.let { throw it }
        reach(server)
        if (large && !confirmed) return RemoteFileContent.ConfirmLargePreview(snapshot(), ViewerFormat.CODE_OR_TEXT, 1, isText = true)
        return RemoteFileContent.Text(snapshot(), ViewerFormat.CODE_OR_TEXT, DecodedText("A\n", TextCharset.UTF_8, false, LineEnding.LF), origin)
    }

    @Implementation suspend fun readTail(path: String, server: HostKeys?): RemoteFileContent.TailText {
        reader = page
        gate?.await()
        reach(server)
        return RemoteFileContent.TailText(snapshot(), "A\n", 0)
    }

    @Implementation suspend fun exportShared(path: String, name: String, server: HostKeys): java.io.File {
        reader = page
        reach(server)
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
            controller.open(FilesConfig(route.host, route.jump, route.network, networkEpoch = saved.epoch - behind, binding = saved.root))
            until { controller.state.value.path.isNotEmpty() }
            controller.openDocument("/doc", "doc", controller.state.value.origin?.let { FileOrigin(it.target) })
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
        HeldSave.unreadable = java.io.IOException("unreadable")
        val gate = CompletableDeferred<Unit>().also { HeldSave.gate = it }
        controller.retryViewer()
        assertTrue("nothing was read yet", state.loading && state.unsaved)
        gate.complete(Unit)
        until { state.error.isNotEmpty() }
        assertTrue(state.unsaved)
        assertEquals(said, state.saveError)
        HeldSave.unreadable = null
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

    /** What reads the open document again, or hands it on. */
    private val readings: Map<String, suspend () -> Unit> = mapOf(
        "refresh" to { controller.refreshViewer() },
        "tail" to { controller.loadViewerTail() },
        "share" to { share(state.content?.origin) },
    )

    /** Back from the settings: a page reaches what they say now, and an open document stays. */
    private suspend fun attachAgain(): Route.Ok {
        val saved = app.fileRoute(host.id)
        return (saved.route as Route.Ok).also {
            controller.resume(FilesConfig(it.host, it.jump, it.network, networkEpoch = saved.epoch, binding = saved.root))
        }
    }

    private suspend fun share(origin: FileOrigin?) = ended { controller.downloadForExternalApp("/doc", "doc", origin) }
    private val listedDoc get() = controller.state.value.entries.single { it.name == "doc" }
    private fun download() = controller.captureDownloadTarget(state.origin?.target)

    private suspend fun <T> ended(run: suspend () -> T): T = coroutineScope {
        val running = async(start = CoroutineStart.UNDISPATCHED) { run() }
        until { running.isCompleted }
        running.await()
    }

    /** The listing goes with its host key. The document and what it waits for stay. */
    @Test(timeout = 30_000)
    fun aSaveStillEndsAfterTheHostKeyWasCleared() {
        val id = KnownHosts.idOf(host.host, host.port, network.id)
        for (result in listOf(SaveResult.Committed(opened), SaveResult.Conflict(opened, false))) document {
            controller.updateViewerEditorState(state.savedCount, true, true, false)
            val sent = save("B\n")
            assertTrue(controller.keyCleared(id))
            assertEquals("", controller.state.value.path)
            assertTrue(state.saving && state.unsaved)
            sent.ends(result)
            assertEquals(result is SaveResult.Committed, state.savedCount == 1)
            // Its page is still there to take the answer.
            assertEquals(result is SaveResult.Conflict, state.pendingSave != null)
            assertEquals("" to emptyList<RemoteEntry>(), controller.state.value.path to controller.state.value.entries)
            assertFalse(controller.keyCleared(id))
        }
        for (read in listOf<() -> Unit>(
            { controller.closeViewer(); controller.openDocument("/doc", "doc", controller.state.value.origin?.let { FileOrigin(it.target) }) },
            { controller.loadViewerTail() }, { controller.refreshViewer() },
        )) document {
            controller.setViewerDocMode(DocViewMode.SOURCE)
            val before = state.content
            val gate = CompletableDeferred<Unit>().also { HeldSave.gate = it }
            read()
            assertTrue(controller.keyCleared(id))
            assertTrue(state.loading || state.refreshing)
            gate.complete(Unit)
            until { !state.loading && !state.refreshing }
            assertNotNull(state.content)
            assertNotSame(before, state.content)
        }
    }

    @Test(timeout = 30_000)
    fun aDocumentIsNotReplacedByWhatAnotherServerHolds() = document {
        controller.setViewerDocMode(DocViewMode.SOURCE)
        for (tail in listOf(false, true)) {
            HeldSave.key = "SHA256:first"
            if (tail) controller.loadViewerTail() else controller.refreshViewer()
            until { !state.refreshing && !state.loading }
            assertEquals(tail, state.content is RemoteFileContent.TailText)
            val shown = state.content
            revokeNetwork()
            HeldSave.key = "SHA256:second"
            for ((name, read) in readings) {
                // The end is shown in place of the text, which goes for that.
                if (name == "tail" && !tail) continue
                read()
                until { !state.refreshing && !state.loading && (state.saveError + state.error).isNotEmpty() }
                assertEquals(name, "another server", state.saveError + state.error)
                assertSame(name, shown, state.content)
                assertFalse(state.sharingExternal)
                controller.clearViewerSaveError()
            }
        }
    }

    /** The user is asked about a large file on one server, and answers while another is at the address. */
    @Test(timeout = 30_000)
    fun aLargeFileIsReadFromTheServerItWasAskedAbout() = document {
        controller.setViewerDocMode(DocViewMode.SOURCE)
        HeldSave.large = true
        controller.refreshViewer()
        until { state.content is RemoteFileContent.ConfirmLargePreview }
        HeldSave.key = "SHA256:second"
        controller.continueLargePreview()
        until { !state.loading }
        assertNull(state.content)
        assertTrue("another server" in state.error)
        controller.retryViewer()
        until { !state.loading }
        assertNull(state.content)
        HeldSave.key = "SHA256:first"
        controller.retryViewer()
        until { !state.loading }
        assertTrue(state.content is RemoteFileContent.Text)
        // Opened again, it is whose it is by now.
        HeldSave.key = "SHA256:second"
        controller.openDocument("/doc", "doc", controller.state.value.origin?.let { FileOrigin(it.target) })
        until { !state.loading }
        assertEquals("SHA256:second", state.content?.origin?.server?.target)
    }

    @Test(timeout = 30_000)
    fun anEntryIsTakenFromWhereItWasListed() = document {
        controller.closeViewer()
        val held = listedDoc
        val destination = checkNotNull(controller.captureDownloadTarget(held.origin?.target))
        revokeNetwork()
        assertNotNull(share(held.origin))
        assertTrue(app.kernelStores.putHost(host.copy(port = 2222), true) is Saved)
        // The settings change under the listing, and then the listing with them.
        assertEquals(destination, controller.captureDownloadTarget(held.origin?.target))
        val route = attachAgain()
        assertEquals(EnqueueResult.TargetChanged, ended { app.transfers.enqueueDownload(route.host, held, null, destination) })
        until { !controller.state.value.loading }
        assertNull(controller.captureDownloadTarget(held.origin?.target))
        HeldSave.reader = null
        assertNull(share(held.origin))
        assertNull(HeldSave.reader)
        assertTrue(checkNotNull(controller.captureDownloadTarget(listedDoc.origin?.target)).matches(route))
        assertNotNull(share(listedDoc.origin))
    }

    @Test(timeout = 30_000)
    fun aPageThatWasClosedIsNotAttachedAgain() = document {
        revokeNetwork()
        coroutineScope {
            lateinit var copy: Deferred<java.io.File?>
            app.withRoutesHeld {
                copy = async(start = CoroutineStart.UNDISPATCHED) { share(state.content?.origin) }
                assertFalse(copy.isCompleted)
                controller.close()
            }
            until { copy.isCompleted }
        }
        assertNull(controller.state.value.host)
    }

    @Test(timeout = 60_000)
    fun aDocumentThatIsOnlyReadGetsANewPageWhenItsOwnEnded() {
        for ((name, read) in readings) document {
            controller.setViewerDocMode(DocViewMode.SOURCE)
            val destination = download()
            revokeNetwork()
            // A download dials for itself.
            assertEquals(destination, checkNotNull(download()))
            val before = HeldSave.reader
            HeldSave.reader = null
            read()
            until { HeldSave.reader != null && !state.refreshing && !state.loading && !state.sharingExternal }
            assertNotSame(name, before, HeldSave.reader)
            assertEquals(name, "", state.saveError + state.error)
            assertTrue(state.content != null)
        }
    }

    @Test(timeout = 60_000)
    fun aDocumentIsNotReadAgainFromAnotherPlace() {
        for ((name, read) in readings) document {
            controller.setViewerDocMode(DocViewMode.SOURCE)
            val shown = state.content
            assertTrue(app.kernelStores.putHost(host.copy(port = 2222), true) is Saved)
            revokeNetwork()
            HeldSave.reader = null
            read()
            until { (state.saveError + state.error).isNotEmpty() }
            assertEquals(name, app.localized(R.string.viewer_other_target), state.saveError + state.error)
            assertSame(shown, state.content)
            assertFalse(state.refreshing || state.loading)
            // Nor once a page is attached there.
            attachAgain()
            until { !controller.state.value.loading }
            controller.clearViewerSaveError()
            read()
            until { (state.saveError + state.error).isNotEmpty() }
            assertSame(shown, state.content)
            assertNull(HeldSave.reader)
            assertNull(download())
            assertTrue(app.kernelStores.putHost(host, true) is Saved)
        }
    }

    @Test(timeout = 30_000)
    fun theSamePathOpenedAgainTakesNothingFromTheOldSave() = document {
        controller.updateViewerEditorState(state.savedCount, true, true, false)
        val old = save("B\n")
        controller.openDocument("/doc", "doc", controller.state.value.origin?.let { FileOrigin(it.target) })
        until { state.content != null }
        assertTrue("nobody waits for the old save any more", withTimeout(10_000) { old.left.await() } is CancellationException)
        assertEquals(0, state.savedCount)
        assertFalse(state.saving || state.unsaved)
        assertEquals("A\n", (state.content as RemoteFileContent.Text).decoded.text)
    }
}
