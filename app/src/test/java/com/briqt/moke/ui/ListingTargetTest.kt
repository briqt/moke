package com.briqt.moke.ui

import android.content.pm.ProviderInfo
import android.os.Looper
import androidx.lifecycle.viewModelScope
import androidx.test.core.app.ApplicationProvider
import com.briqt.moke.MokeApplication
import com.briqt.moke.R
import com.briqt.moke.core.uniffi.CheckpointStorage
import com.briqt.moke.core.uniffi.EffectiveTarget
import com.briqt.moke.core.uniffi.HostKeys
import com.briqt.moke.core.uniffi.PageDirectory
import com.briqt.moke.core.uniffi.SaveEvidence
import com.briqt.moke.core.uniffi.SaveResult
import com.briqt.moke.core.uniffi.SftpAttrs
import com.briqt.moke.core.uniffi.TransferCompletion
import com.briqt.moke.core.uniffi.TransferUpdate
import com.briqt.moke.data.Host
import com.briqt.moke.data.NetworkEntry
import com.briqt.moke.data.StoreResult.Saved
import com.briqt.moke.data.summary
import com.briqt.moke.localized
import com.briqt.moke.terminal.KnownHosts
import com.briqt.moke.terminal.sftp.DecodedText
import com.briqt.moke.terminal.sftp.FileEvidence
import com.briqt.moke.terminal.sftp.FileOrigin
import com.briqt.moke.terminal.sftp.KernelFiles
import com.briqt.moke.terminal.sftp.LineEnding
import com.briqt.moke.terminal.sftp.OtherServerException
import com.briqt.moke.terminal.sftp.RemoteEntry
import com.briqt.moke.terminal.sftp.RemoteFileContent
import com.briqt.moke.terminal.sftp.RemoteFileSnapshot
import com.briqt.moke.terminal.sftp.RemoteListing
import com.briqt.moke.terminal.sftp.RemotePath
import com.briqt.moke.terminal.sftp.SaveReply
import com.briqt.moke.terminal.sftp.SftpAttributes
import com.briqt.moke.terminal.sftp.TextCharset
import com.briqt.moke.terminal.sftp.TransferCommands
import com.briqt.moke.terminal.sftp.ViewerFormat
import com.briqt.moke.terminal.sftp.fileRoute
import com.briqt.moke.terminal.store
import java.io.File
import java.io.IOException
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.annotation.RealObject
import org.robolectric.util.ReflectionHelpers

/** Pages of any machine, all with the same names, that note what each machine was asked. */
@Implements(KernelFiles::class, isInAndroidSdk = false)
internal class NotedFiles {
    companion object {
        val asked = CopyOnWriteArrayList<String>()
        @Volatile var failing: Exception? = null
        /** Listings wait for this after they were noted. */
        @Volatile var gate: CompletableDeferred<Unit>? = null
        /** Reading a file waits for this before anything is read. */
        @Volatile var reading: CompletableDeferred<Unit>? = null
        /** The host key of whatever is at the address now. */
        @Volatile var key = "SHA256:first"
        @Volatile var size = 2L
        /** What the server says where a path leads. */
        @Volatile var leads: (String) -> String = { it }
    }
    @RealObject private lateinit var page: KernelFiles
    private val target: EffectiveTarget get() = ReflectionHelpers.getField(page, "target")
    private val origin get() = FileOrigin(target, HostKeys(key, null))
    /** As the kernel does before it asks the user or the server for anything. */
    private fun change(server: HostKeys, what: String) {
        if (server != origin.server) throw OtherServerException("another server")
        note(what)
    }
    /** As it names the path in what it was [asked]. */
    private fun FileOrigin.path(name: String) = RemotePath.join(checkNotNull(directory).own, name)
    private fun note(what: String) {
        asked += "${target.host.endpoint.address} $what"
        failing?.let { throw it }
    }

    @Implementation suspend fun ensureConnected() = Unit
    @Implementation suspend fun homePath() = "/"
    @Implementation suspend fun list(path: String): RemoteListing {
        note("list $path")
        gate?.await()
        val origin = origin.copy(directory = leads(path).let { PageDirectory(path, it, it) })
        return RemoteListing(listOf(
            RemoteEntry("sub", "/sub", true, false, 0, 1, "", origin), RemoteEntry("doc", "/doc", false, false, size, 1, "", origin),
        ), origin)
    }
    @Implementation suspend fun createEmptyFile(origin: FileOrigin, rawName: String): Pair<RemoteFileSnapshot, FileOrigin> {
        change(origin.server, "create ${origin.path(rawName)}")
        return RemoteFileSnapshot("/$rawName", rawName, 0, 1, false, false, 0, "") to this.origin
    }
    @Implementation suspend fun canonicalize(path: String): String {
        note("resolve $path")
        return path
    }
    @Implementation suspend fun mkdir(origin: FileOrigin, name: String) = change(origin.server, "mkdir ${origin.path(name)}")
    @Implementation suspend fun exportShared(path: String, name: String, server: HostKeys): File {
        change(server, "export $path")
        return File.createTempFile("shared", name)
    }
    @Implementation suspend fun deleteEntry(entry: RemoteEntry) =
        with(checkNotNull(entry.origin)) { change(server, "delete ${path(entry.name)}") }
    @Implementation suspend fun renameEntry(entry: RemoteEntry, newName: String): String {
        with(checkNotNull(entry.origin)) { change(server, "rename ${path(entry.name)} $newName") }
        return newName
    }
    @Implementation(methodName = "inspectUpload\$app") suspend fun inspectUpload(origin: FileOrigin, name: String): SftpAttributes? {
        change(origin.server, "inspect ${origin.path(name)}")
        return SftpAttributes(2, 1, null, 0x8180u, null)
    }
    @Implementation suspend fun inspectAndRead(path: String, confirmed: Boolean, onProgress: (Long, Long) -> Unit, server: HostKeys?): RemoteFileContent {
        if (server != null && server != origin.server) throw OtherServerException("another server")
        reading?.await()
        note("read $path")
        return RemoteFileContent.Text(snapshot(path), ViewerFormat.CODE_OR_TEXT, DecodedText("A\n", TextCharset.UTF_8, false, LineEnding.LF), origin)
    }
    private fun snapshot(path: String) = RemoteFileSnapshot(path, path.substringAfterLast('/'), size, 1, false, false, 0, "",
        FileEvidence(path, SftpAttributes(size, 1, null, 0x8180u, null), null, null, null))
    @Implementation suspend fun readTail(path: String, server: HostKeys?): RemoteFileContent.TailText {
        note("end of $path")
        return RemoteFileContent.TailText(snapshot(path), "A\n", 0)
    }
    @Implementation
    suspend fun saveTextFile(
        path: String, expected: FileEvidence, content: String, decodedMeta: DecodedText, reviewOnly: Boolean,
        server: HostKeys, answers: ULong?,
    ): SaveReply {
        change(server, "save $path")
        return SaveReply(SaveResult.Committed(SaveEvidence(path, SftpAttrs(size.toULong(), 1u, 0u, 0u, 0x8180u), null, null)))
    }
}

/** What was listed on one machine never leads to another one. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = MokeApplication::class, shadows = [PreviewTestStorage::class, NotedFiles::class])
class ListingTargetTest {
    private val app = ApplicationProvider.getApplicationContext<MokeApplication>()
    /** Nobody answers there, so an upload that is queued ends at once. */
    private val proxy = NetworkEntry(name = "n-" + UUID.randomUUID(), proxyHost = "127.0.0.1", proxyPort = 1)
    private val host = Host(host = "old", username = "u", networkId = proxy.id)
    private lateinit var vm: MokeViewModel
    private val place get() = FilesPlace.OfHost(host.id)
    private val files get() = vm.files(place)
    private val state get() = files.state.value

    @Before fun reset() {
        NotedFiles.asked.clear()
        NotedFiles.failing = null
        NotedFiles.gate = null
        NotedFiles.reading = null
        NotedFiles.key = "SHA256:first"
        NotedFiles.size = 2
        NotedFiles.leads = { it }
    }
    @After fun finish() = finishTerminalApplication()

    private suspend fun until(ready: () -> Boolean) = withTimeout(10_000) {
        while (!ready()) { shadowOf(Looper.getMainLooper()).idle(); yield() }
    }
    private suspend fun store(changed: Host) {
        assertTrue(app.kernelStores.putHost(changed, true) is Saved)
    }
    private fun entry(name: String) = state.entries.single { it.name == name }

    /** The listing of "/sub" on the old machine is open. */
    private fun listing(test: suspend () -> Unit): Unit = runBlocking {
        app.maintenance?.join()
        assertTrue(app.kernelStores.putNetwork(proxy, false) is Saved)
        assertTrue(app.kernelStores.putHost(host, false) is Saved)
        vm = MokeViewModel(app)
        try {
            files.open(host.summary())
            until { state.path == "/" && !state.loading }
            files.navigate("/sub", state.origin)
            until { state.path == "/sub" && !state.loading }
            NotedFiles.asked.clear()
            test()
        } finally {
            vm.closeFiles(place)
        }
    }
    private suspend fun refreshed() {
        val before = state
        files.refresh()
        until { state !== before && !state.loading }
        assertEquals("", state.error)
    }
    private suspend fun <T> ended(run: suspend () -> T): T = coroutineScope {
        val running = async(start = CoroutineStart.UNDISPATCHED) { run() }
        until { running.isCompleted }
        running.await()
    }

    /** Every way to use a path on the files page, with what a dialog or an old tap still holds. */
    private fun uses(held: RemoteEntry): List<suspend () -> Any?> = listOf(
        { files.delete(held) }, { files.rename(held, "other") },
        { files.createFile("made.txt", held.origin) }, { files.mkdir("made", held.origin) },
        { files.navigate("/sub", held.origin) }, { files.goto("/sub", held.origin) },
        { files.downloadForExternalApp(held.path, held.name, held.origin) }, { files.download(held, null) },
        { files.prepareUpload("/sub", held.origin) },
    )

    @Test(timeout = 60_000)
    fun aListingDoesNotFollowItsHostElsewhere() = listing {
        val held = entry("doc")
        store(host.copy(host = "new"))
        val gate = CompletableDeferred<Unit>().also { NotedFiles.gate = it }
        ended { files.resumeForRecovery(host.id) }
        until { NotedFiles.asked.isNotEmpty() }
        // Refused while the new listing is on its way, which is not disturbed.
        for (use in uses(held)) ended(use)
        assertFalse(files.prepareUpload(state.path, state.origin))
        assertTrue(state.loading)
        gate.complete(Unit)
        until { !state.loading }
        assertEquals("/", state.path)
        for (use in uses(held) + uses(held.copy(origin = null))) {
            vm.consumeNetworkNotice()
            assertTrue(ended(use).let { it == false || it == null || it == Unit })
            assertEquals(app.localized(R.string.files_listing_elsewhere), vm.networkNotice.value)
        }
        until { !state.loading }
        files.openDocument(held)
        until { !files.viewer.value.loading && !state.loading }
        assertEquals(listOf("new list /"), NotedFiles.asked.toList())
        assertEquals(app.localized(R.string.viewer_other_target), files.viewer.value.error)
        assertTrue(vm.transfers.tasks.value.isEmpty())
        files.closeDocument()

        // What the new machine lists is its own.
        assertFalse("another folder than the one shown with the button", files.prepareUpload("/sub", state.origin))
        assertTrue(files.prepareUpload("/", state.origin))
        // Nor does an old entry bring back a page of its own under what is listed now.
        ended { files.pauseForRecovery() }
        store(host)
        assertNull(ended { files.downloadForExternalApp(held.path, held.name, held.origin) })
        assertTrue(files.paused)
        store(host.copy(host = "new"))
        ended { files.resumeForRecovery(host.id) }
        assertTrue(ended { files.delete(entry("doc")) })
        assertEquals(listOf("new list /", "new delete /doc", "new list /"), NotedFiles.asked.toList())
        assertTrue(ended { files.createFile("made.txt", state.origin) })
        NotedFiles.asked.clear()
        ended { files.retryDocument(host.id) }
        until { !files.viewer.value.loading }
        assertEquals(listOf("new read /made.txt"), NotedFiles.asked.toList())
    }

    /** The settings are the same, but another machine is at the address, and its key was trusted by now. */
    @Test(timeout = 60_000)
    fun whatOneServerListedIsNotChangedOnTheNext() = listing {
        val uri = android.net.Uri.parse("content://picked/doc")
        for (use in listOf<suspend (RemoteEntry) -> Any?>(
            { ended { files.delete(it) } }, { ended { files.rename(it, "other") } },
            { ended { files.createFile("made.txt", it.origin) } }, { ended { files.mkdir("made", it.origin) } },
            { ended { files.downloadForExternalApp(it.path, it.name, it.origin) } },
            { files.prepareUpload(state.path, it.origin).also { _ -> files.uploadHere(listOf(uri)) } },
        )) {
            NotedFiles.key = "SHA256:first"
            refreshed()
            val held = entry("doc")
            NotedFiles.key = "SHA256:second"
            NotedFiles.asked.clear()
            // Nothing says that the machine is another one until something is asked of it, or it was listed already.
            for (known in listOf(false, true)) {
                if (known) {
                    refreshed()
                    NotedFiles.asked.clear()
                }
                use(held)
                until { state.error.isNotEmpty() }
                assertEquals(app.localized(R.string.files_listing_other_key), state.error)
                assertEquals("" to emptyList<RemoteEntry>(), state.path to state.entries)
                // What is open about the listing goes with it.
                assertNotEquals(held.origin, state.origin)
                assertEquals(emptyList<String>(), NotedFiles.asked.toList())
                assertNull(files.uploadConflict.value)
            }
        }
        assertTrue(vm.transfers.tasks.value.isEmpty())
        // What it lists itself can be changed.
        refreshed()
        assertTrue(ended { files.delete(entry("doc")) })
        assertEquals("", state.error)
        assertTrue("old delete /doc" in NotedFiles.asked)
    }

    /** Forgets the key of [of] the way the user does, and says whether the listing went with it. */
    private suspend fun cleared(of: Host): Boolean {
        val shown = state
        assertTrue(vm.clearFingerprint(of.summary(), "SHA256:first"))
        if (state === shown) return false
        assertEquals("" to emptyList<RemoteEntry>(), state.path to state.entries)
        assertEquals(app.localized(R.string.files_listing_key_cleared), state.error)
        assertFalse(state.loading || state.canUpload)
        return true
    }

    @Test(timeout = 60_000)
    fun aListingEndsWhenItsHostKeyIsCleared() {
        val other = host.copy(host = "another")
        for (of in listOf(host, other)) app.knownHosts.store(KnownHosts.idOf(of.host, of.port, proxy.id), "SHA256:first")
        listing {
            val origin = state.origin
            assertTrue(files.prepareUpload(state.path, origin))
            files.uploadHere(listOf(android.net.Uri.parse("content://picked/doc")))
            until { files.uploadConflict.value != null }
            assertFalse(cleared(other))
            assertNotNull(files.uploadConflict.value)
            assertTrue(cleared(host))
            assertNull(files.uploadConflict.value)
            assertNotEquals(origin, state.origin)
        }
    }

    /** What was asked for before the key was cleared is answered after it. */
    @Test(timeout = 60_000)
    fun aLateListingDoesNotComeBackAfterItsHostKeyWasCleared() = listing {
        fun jobs() = vm.viewModelScope.coroutineContext.job.children.toSet()
        for (ask in listOf<suspend () -> Unit>(
            { files.navigate("/sub", state.origin) }, { files.delete(entry("doc")) }, { files.mkdir("made", state.origin) },
            { files.createFile("made.txt", state.origin) }, { files.goto("/sub", state.origin) },
            { files.open(host.summary()) }, { files.refresh() },
            {
                files.openDocument(entry("doc"))
                until { files.viewer.value.content != null }
                files.setDocMode(DocViewMode.EDIT)
                files.updateEditorState(0, true, true, false)
                files.saveText("B\n")
            },
        )) {
            NotedFiles.gate = null
            vm.closeFiles(place)
            files.open(host.summary())
            until { state.path == "/" && !state.loading }
            NotedFiles.asked.clear()
            val before = jobs()
            val gate = CompletableDeferred<Unit>().also { NotedFiles.gate = it }
            coroutineScope {
                val asking = launch(start = CoroutineStart.UNDISPATCHED) { ask() }
                until { NotedFiles.asked.any { "list" in it } }
                assertTrue(cleared(host))
                val closed = state
                gate.complete(Unit)
                until { asking.isCompleted && (jobs() - before).isEmpty() }
                assertEquals(closed, state)
            }
        }
    }

    /** The user let the new machine in, and reads and writes there what the old listing led to. */
    @Test(timeout = 60_000)
    fun anEntryIsCorrectedByTheServerThatListedItOnly() = listing {
        val listed = state.origin
        for ((key, seen) in listOf("SHA256:second" to 2L, "SHA256:first" to 7L)) {
            NotedFiles.key = key
            NotedFiles.size = 7
            files.openDocument(entry("doc"))
            until { files.viewer.value.content != null }
            files.refreshDocument()
            until { !files.viewer.value.refreshing }
            assertEquals(seen, entry("doc").size)
            files.setDocMode(DocViewMode.EDIT)
            files.updateEditorState(0, true, true, false)
            // The listing that follows a save has not come yet.
            val gate = CompletableDeferred<Unit>().also { NotedFiles.gate = it }
            NotedFiles.size = 9
            NotedFiles.asked.clear()
            files.saveText("B\n")
            until { NotedFiles.asked.any { "list" in it } }
            assertEquals(1, files.viewer.value.savedCount)
            assertEquals(if (seen == 7L) 9L else 2L, entry("doc").size)
            assertEquals(listed, state.origin)
            files.closeDocument()
            // Who sent the end of a file is not known.
            NotedFiles.gate = null
            gate.complete(Unit)
            refreshed()
            assertEquals(9L, entry("doc").size)
            assertEquals(key, state.origin?.server?.target)
            NotedFiles.size = 11
            files.openDocument(entry("doc"))
            until { files.viewer.value.content != null }
            files.loadTail()
            until { files.viewer.value.content is RemoteFileContent.TailText }
            assertEquals(9L, entry("doc").size)
            files.closeDocument()
            NotedFiles.key = "SHA256:first"
            NotedFiles.size = 2
            refreshed()
        }
    }

    @Test(timeout = 60_000)
    fun aLateRefreshDoesNotReplaceThePageOfAnOpenFile() = listing {
        store(host.copy(host = "new"))
        app.withRoutesHeld {
            files.refresh()
            assertFalse("its settings are still being read", state.loading)
            files.openDocument(entry("doc"))
            until { files.viewer.value.content != null }
            files.setDocMode(DocViewMode.EDIT)
            files.updateEditorState(0, true, true, false)
        }
        val draft = files.viewer.value
        // Read after the refresh read them.
        ended { app.fileRoute(host.id) }
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(draft, files.viewer.value)
        assertTrue(draft.unsaved)
        files.setDocMode(DocViewMode.SOURCE)
        files.refreshDocument()
        until { !files.viewer.value.refreshing }
        until { "old list /sub" in NotedFiles.asked && !state.loading }
        assertEquals(listOf("old list /sub", "old read /doc", "old read /doc"), NotedFiles.asked.sorted())

        files.closeDocument()
        files.refresh()
        until { !state.loading && state.path == "/" }
        assertEquals("new list /", NotedFiles.asked.last())
    }

    /** On a wide window both are in sight at once. */
    @Test(timeout = 60_000)
    fun aListingAndADocumentDoNotEndEachOther() = listing {
        val gate = CompletableDeferred<Unit>().also { NotedFiles.gate = it }
        files.navigate("/", state.origin)
        until { NotedFiles.asked.any { "list" in it } }
        files.openDocument(entry("doc"))
        NotedFiles.gate = null
        gate.complete(Unit)
        until { files.viewer.value.content != null && !state.loading }
        assertEquals("/", state.path)
        val text = files.viewer.value
        files.refresh()
        until { NotedFiles.asked.count { "list /" in it } == 2 && !state.loading }
        assertEquals("", state.error)
        assertEquals(text, files.viewer.value)
    }

    /** What was not read yet when the document was left is read once it is looked at again. */
    @Test(timeout = 60_000)
    fun aDocumentThatWasLeftUnreadIsReadLater() = listing {
        files.openDocument(entry("doc"))
        files.hide()
        assertFalse(files.viewer.value.loading)
        until { files.paused }
        files.reconnect()
        until { files.viewer.value.content != null }
        assertEquals("", files.viewer.value.error)
    }

    /** Left before it was known where the host leads, the files are opened when they are shown again. */
    @Test(timeout = 60_000)
    fun filesThatWereLeftBeforeTheyOpenedAreOpenedLater() = listing {
        app.withRoutesHeld {
            files.open(host.summary())
            assertTrue(state.loading)
            files.hide()
        }
        ended { app.fileRoute(host.id) }
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(emptyList<String>(), NotedFiles.asked.toList())
        files.reconnect()
        until { state.path == "/" && !state.loading }
        assertEquals("", state.error)
    }

    /** A file that was tapped but not read yet is not read from another machine later. */
    @Test(timeout = 60_000)
    fun aDocumentIsReadLaterOnlyFromWhereItWasListed() = listing {
        val gate = CompletableDeferred<Unit>().also { NotedFiles.reading = it }
        files.openDocument(entry("doc"))
        files.hide()
        until { files.paused }
        NotedFiles.reading = null
        gate.complete(Unit)
        NotedFiles.key = "SHA256:second"
        // Clearing the old key forgets the listing, not where the file was tapped.
        assertTrue(checkNotNull(state.host).let { files.keyCleared(KnownHosts.idOf(it.host, it.port, it.fingerprintNamespace)); state.path.isEmpty() })
        files.reconnect()
        until { !files.viewer.value.loading && files.viewer.value.error.isNotEmpty() }
        assertEquals(null, files.viewer.value.content)
    }

    /** So is one that could not be read the first time. */
    @Test(timeout = 60_000)
    fun aDocumentIsReadAgainOnlyFromWhereItWasListed() = listing {
        NotedFiles.failing = IOException("unreachable")
        files.openDocument(entry("doc"))
        until { files.viewer.value.error.isNotEmpty() && !files.viewer.value.loading }
        NotedFiles.failing = null
        NotedFiles.key = "SHA256:second"
        files.keyCleared(checkNotNull(state.host).let { KnownHosts.idOf(it.host, it.port, it.fingerprintNamespace) })
        files.retryDocument(host.id)
        until { !files.viewer.value.loading && files.viewer.value.error.isNotEmpty() }
        assertEquals(null, files.viewer.value.content)
        NotedFiles.key = "SHA256:first"
        files.retryDocument(host.id)
        until { files.viewer.value.content != null }
    }

    /** The files of a session may be listed before it got to its server. They stay if that is the same one. */
    @Test(timeout = 60_000)
    fun aListingIsHeldToTheServerOfItsSession() = listing {
        val scope = CoroutineScope(Dispatchers.Main + SupervisorJob())
        val files = FilesController(app, scope)
        val config = app.fileRoute(host.id).let { FilesConfig(host.summary(), network = proxy.summary(), networkEpoch = it.epoch, binding = it.root) }
        try {
            for (key in listOf("SHA256:first", "SHA256:second")) {
                files.open(config)
                until { files.state.value.path == "/" && !files.state.value.loading }
                files.holdTo(HostKeys(key, null))
                assertEquals(key == "SHA256:first", files.state.value.entries.isNotEmpty())
            }
            // A document goes with it, unless it holds what was typed since.
            for (typed in listOf(false, true)) {
                files.open(config)
                until { files.state.value.path == "/" && !files.state.value.loading }
                files.openViewer(files.state.value.entries.single { it.name == "doc" })
                until { files.viewerState.value.content != null }
                if (typed) files.updateViewerEditorState(0, dirty = true, canUndo = true, canRedo = false)
                files.holdTo(HostKeys("SHA256:second", null))
                assertEquals(typed, files.viewerState.value.content != null)
                NotedFiles.asked.clear()
                if (!typed) {
                    files.retryViewer()
                    until { !files.viewerState.value.loading }
                    assertEquals(emptyList<String>(), NotedFiles.asked.toList())
                    assertEquals(null, files.viewerState.value.content)
                }
            }
            // One that is on its way is not shown either.
            val gate = CompletableDeferred<Unit>().also { NotedFiles.gate = it }
            NotedFiles.asked.clear()
            files.open(config)
            until { NotedFiles.asked.isNotEmpty() }
            files.holdTo(HostKeys("SHA256:second", null))
            gate.complete(Unit)
            until { !files.state.value.loading }
            assertEquals(emptyList<RemoteEntry>(), files.state.value.entries)
            assertEquals(app.localized(R.string.session_other_server), files.state.value.error)
        } finally {
            files.close()
            scope.cancel()
        }
    }

    /** Leaving ends a refresh whose settings are still being read, which would connect with nobody to end it. */
    @Test(timeout = 60_000)
    fun nothingConnectsBehindAPageThatWasLeft() = listing {
        app.withRoutesHeld {
            files.refresh()
            files.hide()
        }
        ended { app.fileRoute(host.id) }
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(files.paused)
        assertEquals(emptyList<String>(), NotedFiles.asked.toList())
    }

    @Test(timeout = 60_000)
    fun aFailedRefreshElsewhereDoesNotBringTheOldListingBack() = listing {
        store(host.copy(host = "new"))
        NotedFiles.failing = IOException("unreachable")
        files.refresh()
        until { state.error.isNotEmpty() && !state.loading }
        assertEquals(emptyList<RemoteEntry>(), state.entries)
        assertEquals(app.localized(R.string.files_listing_elsewhere), vm.networkNotice.value)
        assertEquals(listOf("new list /"), NotedFiles.asked.toList())
        // With nothing listed there is nothing to load again: coming back connects to nothing by itself.
        NotedFiles.asked.clear()
        store(host.copy(host = "newer"))
        ended { files.resumeForRecovery(host.id) }
        shadowOf(Looper.getMainLooper()).idle()
        assertFalse(state.loading)
        assertEquals(emptyList<String>(), NotedFiles.asked.toList())
    }

    @Test(timeout = 60_000)
    fun aFileThatFailedToOpenIsNotTriedElsewhere() = listing {
        NotedFiles.failing = IOException("unread")
        files.openDocument(entry("doc"))
        until { files.viewer.value.error.isNotEmpty() }
        NotedFiles.failing = null
        store(host.copy(host = "new"))
        NotedFiles.asked.clear()
        repeat(2) {
            ended { files.retryDocument(host.id) }
            until { !files.viewer.value.loading && !state.loading }
            assertEquals(app.localized(R.string.viewer_other_target), files.viewer.value.error)
        }
        assertEquals(listOf("new list /"), NotedFiles.asked.toList())
    }

    /** The path leads through a link. What is shown keeps it, and what is changed or uploaded goes to the directory itself. */
    @Test(timeout = 60_000)
    fun whatIsListedThroughALinkIsChangedWhereItLed() = listing {
        NotedFiles.leads = { "/real$it" }
        refreshed()
        NotedFiles.asked.clear()
        assertTrue(ended { files.delete(entry("doc")) })
        assertTrue(ended { files.rename(entry("doc"), "other") })
        assertTrue(ended { files.mkdir("made", state.origin) })
        assertTrue(ended { files.createFile("made.txt", state.origin) })
        files.closeDocument()
        assertEquals("/sub", state.path)
        assertEquals(
            listOf("delete /real/sub/doc", "rename /real/sub/doc other", "mkdir /real/sub/made", "create /real/sub/made.txt")
                .flatMap { listOf("old $it", "old list /sub") }, NotedFiles.asked.toList(),
        )

        NotedFiles.asked.clear()
        shadowOf(app.packageManager).addOrUpdateProvider(ProviderInfo().apply {
            authority = "picked"
            packageName = "picked"
            name = "picked.Provider"
        })
        assertTrue(files.prepareUpload(state.path, state.origin))
        files.uploadHere(listOf(android.net.Uri.parse("content://picked/doc")))
        until { files.uploadConflict.value != null }
        assertEquals(listOf("old inspect /real/sub/doc"), NotedFiles.asked.toList())
        // Wherever the link is pointed while the files wait to be sent.
        NotedFiles.leads = { "/other$it" }
        files.confirmUploadOverwrite(checkNotNull(files.uploadConflict.value))
        until { vm.transfers.tasks.value.isNotEmpty() }
        assertEquals("/real/sub/doc", vm.transfers.tasks.value.single().remotePath)
        val commands = ReflectionHelpers.getField<TransferCommands>(vm.transfers, "commands")
        var folder: String? = null
        ended { commands.call { folder = it.snapshot()?.rows?.single()?.folder } }
        assertEquals("the queue makes sure of it when they are sent", "/real/sub", folder)

        // Once they arrived, the list that shows their directory by the other path is read again.
        commands.publish(TransferUpdate(ULong.MAX_VALUE, CheckpointStorage.Loading, emptyList(), emptyMap(), null, false,
            1u, listOf(TransferCompletion(1u, host.id, "/real/sub")), emptyList()))
        until { "old list /sub" in NotedFiles.asked && !state.loading }
        assertEquals("/other/sub", state.origin?.directory?.own)
    }

    @Test(timeout = 60_000)
    fun aListingStaysWhenItsHostLeadsToTheSamePlace() = listing {
        val shown = state.entries
        store(host.copy(label = "renamed"))
        ended { files.resumeForRecovery(host.id) }
        // The place in the list is kept by host and path.
        assertSame(shown, state.entries)
        assertEquals("/sub", state.path)
        assertFalse(state.loading)
        assertNull(vm.networkNotice.value)
        assertEquals(emptyList<String>(), NotedFiles.asked.toList())
        assertTrue(ended { files.delete(entry("doc")) })
        assertEquals(listOf("old delete /sub/doc", "old list /sub"), NotedFiles.asked.toList())

        // Nor is it taken away while the host leads nowhere, where nothing can be done to it either.
        store(host.copy(networkId = "gone"))
        ended { files.resumeForRecovery(host.id) }
        assertEquals(app.localized(R.string.route_missing_network), state.error)
        assertEquals(shown, state.entries)
        assertNull(vm.networkNotice.value)
        // Leading there again, it is still the same listing.
        store(host)
        ended { files.resumeForRecovery(host.id) }
        assertEquals("", state.error)
        assertEquals(shown, state.entries)
        assertEquals(listOf("old delete /sub/doc", "old list /sub"), NotedFiles.asked.toList())
    }
}
