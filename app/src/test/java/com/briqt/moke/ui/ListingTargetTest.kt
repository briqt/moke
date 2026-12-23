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
import com.briqt.moke.terminal.store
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
import java.io.File
import java.io.IOException
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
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
    private val state get() = vm.filesState.value

    @Before fun reset() {
        NotedFiles.asked.clear()
        NotedFiles.failing = null
        NotedFiles.gate = null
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
            vm.openFiles(host.summary())
            until { state.path == "/" && !state.loading }
            vm.filesNavigate("/sub", state.origin)
            until { state.path == "/sub" && !state.loading }
            NotedFiles.asked.clear()
            test()
        } finally {
            vm.closeFiles()
        }
    }
    private suspend fun refreshed() {
        val before = state
        vm.filesRefresh()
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
        { vm.filesDelete(held) }, { vm.filesRename(held, "other") },
        { vm.filesCreateFile("made.txt", held.origin) }, { vm.filesMkdir("made", held.origin) },
        { vm.filesNavigate("/sub", held.origin) }, { vm.filesGoto("/sub", held.origin) },
        { vm.downloadFileForExternalApp(held.path, held.name, held.origin) }, { vm.download(held, null) },
        { vm.prepareUpload("/sub", held.origin) },
    )

    @Test(timeout = 60_000)
    fun aListingDoesNotFollowItsHostElsewhere() = listing {
        val held = entry("doc")
        store(host.copy(host = "new"))
        val gate = CompletableDeferred<Unit>().also { NotedFiles.gate = it }
        ended { vm.filesResumeForRecovery(host.id) }
        until { NotedFiles.asked.isNotEmpty() }
        // Refused while the new listing is on its way, which is not disturbed.
        for (use in uses(held)) ended(use)
        assertFalse(vm.prepareUpload(state.path, state.origin))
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
        vm.openFileViewer(held)
        until { !vm.fileViewerState.value.loading && !state.loading }
        assertEquals(listOf("new list /"), NotedFiles.asked.toList())
        assertEquals(app.localized(R.string.viewer_other_target), vm.fileViewerState.value.error)
        assertTrue(vm.transfers.tasks.value.isEmpty())
        vm.closeFileViewer()

        // What the new machine lists is its own.
        assertFalse("another folder than the one shown with the button", vm.prepareUpload("/sub", state.origin))
        assertTrue(vm.prepareUpload("/", state.origin))
        // Nor does an old entry bring back a page of its own under what is listed now.
        ended { vm.filesPauseForRecovery() }
        store(host)
        assertNull(ended { vm.downloadFileForExternalApp(held.path, held.name, held.origin) })
        assertTrue(vm.filesPaused)
        store(host.copy(host = "new"))
        ended { vm.filesResumeForRecovery(host.id) }
        assertTrue(ended { vm.filesDelete(entry("doc")) })
        assertEquals(listOf("new list /", "new delete /doc", "new list /"), NotedFiles.asked.toList())
        assertTrue(ended { vm.filesCreateFile("made.txt", state.origin) })
        NotedFiles.asked.clear()
        ended { vm.retryFileViewer(host.id) }
        until { !vm.fileViewerState.value.loading }
        assertEquals(listOf("new read /made.txt"), NotedFiles.asked.toList())
    }

    /** The settings are the same, but another machine is at the address, and its key was trusted by now. */
    @Test(timeout = 60_000)
    fun whatOneServerListedIsNotChangedOnTheNext() = listing {
        val uri = android.net.Uri.parse("content://picked/doc")
        for (use in listOf<suspend (RemoteEntry) -> Any?>(
            { ended { vm.filesDelete(it) } }, { ended { vm.filesRename(it, "other") } },
            { ended { vm.filesCreateFile("made.txt", it.origin) } }, { ended { vm.filesMkdir("made", it.origin) } },
            { ended { vm.downloadFileForExternalApp(it.path, it.name, it.origin) } },
            { vm.prepareUpload(state.path, it.origin).also { _ -> vm.uploadHere(listOf(uri)) } },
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
                assertNull(vm.uploadConflict.value)
            }
        }
        assertTrue(vm.transfers.tasks.value.isEmpty())
        // What it lists itself can be changed.
        refreshed()
        assertTrue(ended { vm.filesDelete(entry("doc")) })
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
            assertTrue(vm.prepareUpload(state.path, origin))
            vm.uploadHere(listOf(android.net.Uri.parse("content://picked/doc")))
            until { vm.uploadConflict.value != null }
            assertFalse(cleared(other))
            assertNotNull(vm.uploadConflict.value)
            assertTrue(cleared(host))
            assertNull(vm.uploadConflict.value)
            assertNotEquals(origin, state.origin)
        }
    }

    /** What was asked for before the key was cleared is answered after it. */
    @Test(timeout = 60_000)
    fun aLateListingDoesNotComeBackAfterItsHostKeyWasCleared() = listing {
        fun jobs() = vm.viewModelScope.coroutineContext.job.children.toSet()
        for (ask in listOf<suspend () -> Unit>(
            { vm.filesNavigate("/sub", state.origin) }, { vm.filesDelete(entry("doc")) }, { vm.filesMkdir("made", state.origin) },
            { vm.filesCreateFile("made.txt", state.origin) }, { vm.filesGoto("/sub", state.origin) },
            { vm.openFiles(host.summary()) }, { vm.filesRefresh() },
            {
                vm.openFileViewer(entry("doc"))
                until { vm.fileViewerState.value.content != null }
                vm.setFileViewerDocMode(DocViewMode.EDIT)
                vm.updateFileViewerEditorState(0, true, true, false)
                vm.saveFileViewerText("B\n")
            },
        )) {
            NotedFiles.gate = null
            vm.closeFiles()
            vm.openFiles(host.summary())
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
            vm.openFileViewer(entry("doc"))
            until { vm.fileViewerState.value.content != null }
            vm.refreshFileViewer()
            until { !vm.fileViewerState.value.refreshing }
            assertEquals(seen, entry("doc").size)
            vm.setFileViewerDocMode(DocViewMode.EDIT)
            vm.updateFileViewerEditorState(0, true, true, false)
            // The listing that follows a save has not come yet.
            val gate = CompletableDeferred<Unit>().also { NotedFiles.gate = it }
            NotedFiles.size = 9
            NotedFiles.asked.clear()
            vm.saveFileViewerText("B\n")
            until { NotedFiles.asked.any { "list" in it } }
            assertEquals(1, vm.fileViewerState.value.savedCount)
            assertEquals(if (seen == 7L) 9L else 2L, entry("doc").size)
            assertEquals(listed, state.origin)
            vm.closeFileViewer()
            // Who sent the end of a file is not known.
            NotedFiles.gate = null
            gate.complete(Unit)
            until { entry("doc").size == 9L }
            assertEquals(key, state.origin?.server?.target)
            NotedFiles.size = 11
            vm.openFileViewer(entry("doc"))
            until { vm.fileViewerState.value.content != null }
            vm.loadFileViewerTail()
            until { vm.fileViewerState.value.content is RemoteFileContent.TailText }
            assertEquals(9L, entry("doc").size)
            vm.closeFileViewer()
            NotedFiles.key = "SHA256:first"
            NotedFiles.size = 2
            refreshed()
        }
    }

    @Test(timeout = 60_000)
    fun aLateRefreshDoesNotReplaceThePageOfAnOpenFile() = listing {
        store(host.copy(host = "new"))
        app.withRoutesHeld {
            vm.filesRefresh()
            assertFalse("its settings are still being read", state.loading)
            vm.openFileViewer(entry("doc"))
            until { vm.fileViewerState.value.content != null }
            vm.setFileViewerDocMode(DocViewMode.EDIT)
            vm.updateFileViewerEditorState(0, true, true, false)
        }
        val draft = vm.fileViewerState.value
        // Read after the refresh read them.
        ended { app.fileRoute(host.id) }
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(draft, vm.fileViewerState.value)
        assertTrue(draft.unsaved)
        vm.setFileViewerDocMode(DocViewMode.SOURCE)
        vm.refreshFileViewer()
        until { !vm.fileViewerState.value.refreshing }
        assertEquals(listOf("old read /doc", "old read /doc"), NotedFiles.asked.toList())

        vm.closeFileViewer()
        vm.filesRefresh()
        until { !state.loading && state.path == "/" }
        assertEquals("new list /", NotedFiles.asked.last())
    }

    @Test(timeout = 60_000)
    fun aFailedRefreshElsewhereDoesNotBringTheOldListingBack() = listing {
        store(host.copy(host = "new"))
        NotedFiles.failing = IOException("unreachable")
        vm.filesRefresh()
        until { state.error.isNotEmpty() && !state.loading }
        assertEquals(emptyList<RemoteEntry>(), state.entries)
        assertEquals(app.localized(R.string.files_listing_elsewhere), vm.networkNotice.value)
        assertEquals(listOf("new list /"), NotedFiles.asked.toList())
        // With nothing listed there is nothing to load again: coming back connects to nothing by itself.
        NotedFiles.asked.clear()
        store(host.copy(host = "newer"))
        ended { vm.filesResumeForRecovery(host.id) }
        shadowOf(Looper.getMainLooper()).idle()
        assertFalse(state.loading)
        assertEquals(emptyList<String>(), NotedFiles.asked.toList())
    }

    @Test(timeout = 60_000)
    fun aFileThatFailedToOpenIsNotTriedElsewhere() = listing {
        NotedFiles.failing = IOException("unread")
        vm.openFileViewer(entry("doc"))
        until { vm.fileViewerState.value.error.isNotEmpty() }
        NotedFiles.failing = null
        store(host.copy(host = "new"))
        NotedFiles.asked.clear()
        repeat(2) {
            ended { vm.retryFileViewer(host.id) }
            until { !vm.fileViewerState.value.loading && !state.loading }
            assertEquals(app.localized(R.string.viewer_other_target), vm.fileViewerState.value.error)
        }
        assertEquals(listOf("new list /"), NotedFiles.asked.toList())
    }

    /** The path leads through a link. What is shown keeps it, and what is changed or uploaded goes to the directory itself. */
    @Test(timeout = 60_000)
    fun whatIsListedThroughALinkIsChangedWhereItLed() = listing {
        NotedFiles.leads = { "/real$it" }
        refreshed()
        NotedFiles.asked.clear()
        assertTrue(ended { vm.filesDelete(entry("doc")) })
        assertTrue(ended { vm.filesRename(entry("doc"), "other") })
        assertTrue(ended { vm.filesMkdir("made", state.origin) })
        assertTrue(ended { vm.filesCreateFile("made.txt", state.origin) })
        vm.closeFileViewer()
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
        assertTrue(vm.prepareUpload(state.path, state.origin))
        vm.uploadHere(listOf(android.net.Uri.parse("content://picked/doc")))
        until { vm.uploadConflict.value != null }
        assertEquals(listOf("old inspect /real/sub/doc"), NotedFiles.asked.toList())
        // Wherever the link is pointed while the files wait to be sent.
        NotedFiles.leads = { "/other$it" }
        vm.confirmUploadOverwrite(checkNotNull(vm.uploadConflict.value))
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
        ended { vm.filesResumeForRecovery(host.id) }
        // The place in the list is kept by host and path.
        assertSame(shown, state.entries)
        assertEquals("/sub", state.path)
        assertFalse(state.loading)
        assertNull(vm.networkNotice.value)
        assertEquals(emptyList<String>(), NotedFiles.asked.toList())
        assertTrue(ended { vm.filesDelete(entry("doc")) })
        assertEquals(listOf("old delete /sub/doc", "old list /sub"), NotedFiles.asked.toList())

        // Nor is it taken away while the host leads nowhere, where nothing can be done to it either.
        store(host.copy(networkId = "gone"))
        ended { vm.filesResumeForRecovery(host.id) }
        assertEquals(app.localized(R.string.route_missing_network), state.error)
        assertEquals(shown, state.entries)
        assertNull(vm.networkNotice.value)
        // Leading there again, it is still the same listing.
        store(host)
        ended { vm.filesResumeForRecovery(host.id) }
        assertEquals("", state.error)
        assertEquals(shown, state.entries)
        assertEquals(listOf("old delete /sub/doc", "old list /sub"), NotedFiles.asked.toList())
    }
}
