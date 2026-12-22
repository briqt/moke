package com.briqt.moke.ui

import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import com.briqt.moke.MokeApplication
import com.briqt.moke.R
import com.briqt.moke.core.uniffi.EffectiveTarget
import com.briqt.moke.core.uniffi.HostKeys
import com.briqt.moke.data.Host
import com.briqt.moke.data.NetworkEntry
import com.briqt.moke.data.StoreResult.Saved
import com.briqt.moke.data.summary
import com.briqt.moke.localized
import com.briqt.moke.terminal.sftp.DecodedText
import com.briqt.moke.terminal.sftp.FileEvidence
import com.briqt.moke.terminal.sftp.FileOrigin
import com.briqt.moke.terminal.sftp.KernelFiles
import com.briqt.moke.terminal.sftp.LineEnding
import com.briqt.moke.terminal.sftp.RemoteEntry
import com.briqt.moke.terminal.sftp.RemoteFileContent
import com.briqt.moke.terminal.sftp.RemoteFileSnapshot
import com.briqt.moke.terminal.sftp.SftpAttributes
import com.briqt.moke.terminal.sftp.TextCharset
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
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
    }
    @RealObject private lateinit var page: KernelFiles
    private val target: EffectiveTarget get() = ReflectionHelpers.getField(page, "target")
    private fun note(what: String) {
        asked += "${target.host.endpoint.address} $what"
        failing?.let { throw it }
    }

    @Implementation suspend fun ensureConnected() = Unit
    @Implementation suspend fun homePath() = "/"
    @Implementation suspend fun list(path: String): List<RemoteEntry> {
        note("list $path")
        gate?.await()
        return listOf(
            RemoteEntry("sub", "/sub", true, false, 0, 1, "", target), RemoteEntry("doc", "/doc", false, false, 2, 1, "", target),
        )
    }
    @Implementation suspend fun createEmptyFile(dirPath: String, rawName: String): Pair<RemoteFileSnapshot, FileOrigin> {
        note("create $rawName")
        return RemoteFileSnapshot("/$rawName", rawName, 0, 1, false, false, 0, "") to FileOrigin(target, HostKeys("SHA256:any", null))
    }
    @Implementation suspend fun canonicalize(path: String): String {
        note("resolve $path")
        return path
    }
    @Implementation suspend fun mkdir(path: String) = note("mkdir $path")
    @Implementation suspend fun exportShared(path: String, name: String): File {
        note("export $path")
        return File.createTempFile("shared", name)
    }
    @Implementation suspend fun deleteEntry(path: String, isDir: Boolean, isLink: Boolean) = note("delete $path")
    @Implementation suspend fun renameEntry(parentDir: String, currentName: String, newName: String): String {
        note("rename $currentName $newName")
        return newName
    }
    @Implementation suspend fun inspectAndRead(path: String, confirmed: Boolean, onProgress: (Long, Long) -> Unit, server: HostKeys?): RemoteFileContent {
        note("read $path")
        val snapshot = RemoteFileSnapshot(path, path.substringAfterLast('/'), 2, 1, false, false, 0, "",
            FileEvidence(path, SftpAttributes(2, 1, null, 0x8180u, null), null, null, null))
        return RemoteFileContent.Text(snapshot, ViewerFormat.CODE_OR_TEXT, DecodedText("A\n", TextCharset.UTF_8, false, LineEnding.LF))
    }
}

/** What was listed on one machine never leads to another one. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = MokeApplication::class, shadows = [PreviewTestStorage::class, NotedFiles::class])
class ListingTargetTest {
    private val app = ApplicationProvider.getApplicationContext<MokeApplication>()
    private val proxy = NetworkEntry(name = "n-" + UUID.randomUUID(), proxyHost = "proxy.example")
    private val host = Host(host = "old", username = "u", networkId = proxy.id)
    private lateinit var vm: MokeViewModel
    private val state get() = vm.filesState.value

    @Before fun reset() {
        NotedFiles.asked.clear()
        NotedFiles.failing = null
        NotedFiles.gate = null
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
        assertEquals(listOf("old delete /doc", "old list /sub"), NotedFiles.asked.toList())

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
        assertEquals(listOf("old delete /doc", "old list /sub"), NotedFiles.asked.toList())
    }
}
