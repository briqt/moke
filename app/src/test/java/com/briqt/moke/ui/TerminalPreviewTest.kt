package com.briqt.moke.ui

import android.app.Activity
import android.os.Looper
import android.view.MotionEvent
import androidx.test.core.app.ApplicationProvider
import com.briqt.moke.MokeApplication
import com.briqt.moke.R
import com.briqt.moke.terminal.sftp.SftpStatus
import com.briqt.moke.terminal.sftp.SftpStatusException
import com.briqt.moke.core.uniffi.TextAction
import com.briqt.moke.core.uniffi.TextEntity
import com.briqt.moke.data.CredentialCrypto
import com.briqt.moke.localized
import com.briqt.moke.data.Host
import com.briqt.moke.data.HostProtocol
import com.briqt.moke.data.NetworkEntry
import com.briqt.moke.data.Route
import com.briqt.moke.data.resolveRouteSummaries
import com.briqt.moke.net.RecoveryKind
import com.briqt.moke.data.summary
import com.briqt.moke.terminal.KernelSshTransport
import com.termux.terminal.TerminalEngine
import com.termux.terminal.TerminalOutput
import com.termux.terminal.TerminalSessionClient
import com.briqt.moke.terminal.VtEngine
import com.termux.terminal.TerminalSession
import com.termux.view.TerminalView
import com.termux.view.textselection.TextSelectionCursorController
import com.briqt.moke.terminal.sftp.DirectoryPreviewException
import com.briqt.moke.terminal.sftp.RemoteEntry
import com.briqt.moke.terminal.sftp.RemoteFileContent
import com.briqt.moke.terminal.sftp.RemoteFileSnapshot
import com.briqt.moke.terminal.sftp.SftpSession
import java.io.File
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.annotation.GraphicsMode

@Implements(CredentialCrypto::class, isInAndroidSdk = false)
class PreviewTestStorage {
    @Implementation fun encrypt(plain: String) = plain
    @Implementation fun decrypt(blob: String) = blob
}

@Implements(KernelSshTransport::class, isInAndroidSdk = false)
class PreviewTestShell {
    // These fixtures inject local output and exercise file actions without a remote session.
    @Implementation fun create(events: TerminalOutput, columns: Int, rows: Int, cellWidth: Int, cellHeight: Int,
        transcriptRows: Int?, client: TerminalSessionClient): TerminalEngine =
        VtEngine.create(events, columns, rows, cellWidth, cellHeight, transcriptRows, client)
    @Implementation fun start(session: TerminalSession, columns: Int, rows: Int, cellWidthPixels: Int, cellHeightPixels: Int) {}
}

@Implements(SftpSession::class, isInAndroidSdk = false)
class PreviewTestSftp {
    companion object {
        val operations = CopyOnWriteArrayList<String>()
        val connections = AtomicInteger()
    }

    private var connected = false
    private fun connect() {
        if (!connected) {
            connected = true
            connections.incrementAndGet()
        }
    }

    @Implementation fun homePath() = "/"
    @Implementation fun ensureConnected() { connect(); operations.add("directory connection") }
    @Implementation fun list(path: String): List<RemoteEntry> {
        connect()
        operations.add("list $path")
        return emptyList()
    }
    @Implementation fun inspectAndRead(
        path: String, cacheDir: File, cancelled: () -> Boolean, confirmed: Boolean, onProgress: (Long, Long) -> Unit,
    ): RemoteFileContent {
        connect()
        operations.add(path)
        when (path) {
            "/missing" -> throw SftpStatusException(SftpStatus.NO_SUCH_FILE, "no such file")
            "/directory" -> throw DirectoryPreviewException()
            "/retry" -> if (operations.count { it == path } == 1) throw java.net.SocketTimeoutException()
            "/private" -> throw IOException("Permission denied")
            "/restricted" -> throw IOException("Authentication failed")
        }
        return RemoteFileContent.Binary(RemoteFileSnapshot(path, path.substringAfterLast('/'), 1, 1, false, false, 0, ""))
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = MokeApplication::class, shadows = [PreviewTestStorage::class, PreviewTestShell::class, PreviewTestSftp::class])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class TerminalPreviewTest {
    // The native runtime survives the test application. Release its sole
    // control reader before another fixture installs a new one.
    @org.junit.After fun finishApplication() = runBlocking {
        val app = ApplicationProvider.getApplicationContext<MokeApplication>()
        withTimeout(5_000) {
            val closing = async {
                while (!app.kernelHost.idle) kotlinx.coroutines.yield()
                app.kernelHost.finishApplication()
            }
            while (!closing.isCompleted) {
                shadowOf(Looper.getMainLooper()).idle()
                kotlinx.coroutines.yield()
            }
            closing.await()
        }
    }

    @Test fun genericTerminalFailuresAreDisplayedOnce() {
        val app = ApplicationProvider.getApplicationContext<MokeApplication>()
        val generic = app.localized(R.string.session_connect_failed)
        assertEquals(generic, TerminalSession.statusText.connectFailed(generic))
        assertEquals(app.localized(R.string.term_connect_failed, "detail"), TerminalSession.statusText.connectFailed("detail"))
    }

    @Test fun filesRetryRechecksTheStoredRouteAndReopensOnlyTheFailedFile(): Unit = runBlocking {
        val app = ApplicationProvider.getApplicationContext<MokeApplication>()
        val host = Host()
        assertTrue(app.hostStore.save(listOf(host)))
        val vm = MokeViewModel(app)
        val ops = PreviewTestSftp.operations
        ops.clear()
        suspend fun awaitState(check: () -> Boolean) = withTimeout(5_000) {
            while (!check()) { shadowOf(Looper.getMainLooper()).idle(); delay(10) }
        }
        try {
            awaitState { resolveRouteSummaries(host.id, vm.hostsState.value, vm.networksState.value, vm.keysState.value) is Route.Ok }
            vm.openFiles(host.summary())
            awaitState { vm.filesState.value.path == "/" }
            ops.clear()
            vm.openFileViewer(RemoteEntry("retry", "/retry", false, false, 1, 0, ""))
            awaitState { vm.fileViewerState.value.error.isNotEmpty() }
            assertEquals(RecoveryKind.RETRY, vm.fileViewerState.value.recovery?.kind)
            vm.retryFileViewer(host.id)
            awaitState { vm.fileViewerState.value.content != null }
            assertEquals(listOf("/retry", "/retry"), ops.toList())
            assertTrue(app.hostStore.save(emptyList()))
            vm.retryFileViewer(host.id)
            assertEquals(app.localized(R.string.route_missing_host), vm.fileViewerState.value.error)
            assertEquals(listOf("/retry", "/retry"), ops.toList())
        } finally {
            vm.closeFiles()
        }
    }

    @Test fun previewReadsOnlyTheSelectedSessionPathAndRechecksTheSavedRoute(): Unit = runBlocking {
        val app = ApplicationProvider.getApplicationContext<MokeApplication>()
        val vm = MokeViewModel(app)
        val network = NetworkEntry(id = "proxy", proxyHost = "proxy.example")
        val host = Host(id = "target", host = "target.example", useMosh = true, networkId = network.id)
        assertTrue(app.networkStore.save(listOf(network)))
        assertTrue(app.hostStore.save(listOf(host)))
        val route = vm.sessions.storedRouteOf(host.id) as Route.Ok
        val ts = vm.sessions.open(route.host, route.jump, route.network, sshInsteadOfMosh = true, ephemeral = true)
        val ops = PreviewTestSftp.operations
        ops.clear()
        PreviewTestSftp.connections.set(0)
        suspend fun awaitState(check: () -> Boolean) = withTimeout(5_000) {
            while (!check()) { shadowOf(Looper.getMainLooper()).idle(); delay(10) }
        }
        try {
            val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
            val view = TerminalView(activity, null)
            val controller = ts.controller
            controller.selectionSessionId = ts.id
            controller.view = view
            controller.canPreviewPath = { vm.canPreviewPath(ts) }
            controller.onContentAction = { action, selection, _ ->
                assertEquals(TextAction.PREVIEW, action)
                runBlocking { assertTrue(vm.openTerminalPreview(ts, selection.hit.path!!.resolved!!) { true }) }
            }
            view.setTerminalViewClient(controller)
            view.setTextSize(16)
            view.isFocusableInTouchMode = true
            activity.setContentView(view)
            view.layout(0, 0, 600, 400)
            view.attachSession(ts.session)
            "/work/a:12:5 ".toByteArray().let { view.mEmulator.append(it, it.size) }
            ts.dataReady.value = true
            ts.session.onTransportFinished(0)
            awaitState { !ts.alive.value && vm.canPreviewPath(ts) }
            assertTrue(ts.sshInsteadOfMosh)
            assertTrue(ops.isEmpty())
            assertFalse(vm.openTerminalPreview(ts, "/work/a") { false })
            assertTrue(ops.isEmpty())
            val event = MotionEvent.obtain(0, 1, MotionEvent.ACTION_DOWN, view.getPointX(3).toFloat(), view.getPointY(0) + 1f, 0)
            try { view.startTextSelectionMode(event) } finally { event.recycle() }
            val cursors = TerminalView::class.java.getDeclaredMethod("getTextSelectionCursorController")
                .apply { isAccessible = true }.invoke(view) as TextSelectionCursorController
            val menu = checkNotNull(cursors.actionMode).menu
            assertNotNull(menu.findItem(TextAction.PREVIEW.ordinal + 1))
            assertTrue(ops.isEmpty())
            assertEquals(0, PreviewTestSftp.connections.get())
            menu.performIdentifierAction(TextAction.PREVIEW.ordinal + 1, 0)
            awaitState { vm.fileViewerState.value.content != null }
            assertEquals(listOf("/work/a"), ops.toList())
            assertEquals(1, PreviewTestSftp.connections.get())
            assertEquals("", vm.filesState.value.path)
            // The renderer can also request retry while its old content is still present.
            assertTrue(vm.openTerminalPreview(ts, "/work/a", retry = true) { true })
            awaitState { vm.fileViewerState.value.content != null && !vm.fileViewerState.value.loading }
            assertEquals(listOf("/work/a", "/work/a"), ops.toList())
            assertEquals(1, PreviewTestSftp.connections.get())
            val refused = vm.sessions.open(route.host, network = route.network, refusal = "unavailable", ephemeral = true)
            val telnet = host.copy(hostProtocol = HostProtocol.TELNET).summary()
            val plain = vm.sessions.open(telnet, network = route.network, ephemeral = true)
            try {
                assertNull(vm.sessions.previewRoute(refused, route))
                assertNull(vm.sessions.previewRoute(plain, Route.Ok(telnet, null, route.network)))
            } finally {
                vm.sessions.close(refused.id)
                vm.sessions.close(plain.id)
            }
            assertTrue(vm.openTerminalPreview(ts, "/missing") { true })
            awaitState { vm.fileViewerState.value.error.isNotEmpty() }
            assertEquals(app.localized(R.string.viewer_file_missing, "/missing"), vm.fileViewerState.value.error)
            vm.filesPauseForRecovery()
            assertEquals(listOf("/work/a", "/work/a", "/missing"), ops.toList())
            assertTrue(vm.openTerminalPreview(ts, "/missing", retry = true) { true })
            awaitState { vm.fileViewerState.value.error.isNotEmpty() }
            assertEquals(app.localized(R.string.viewer_file_missing, "/missing"), vm.fileViewerState.value.error)
            assertEquals(listOf("/work/a", "/work/a", "/missing", "/missing"), ops.toList())
            for (path in listOf("/directory", "/private", "/restricted")) {
                assertTrue(vm.openTerminalPreview(ts, path) { true })
                awaitState { vm.fileViewerState.value.error.isNotEmpty() }
                assertNull(vm.fileViewerState.value.content)
                assertEquals(path, vm.fileViewerState.value.path)
                if (path == "/directory") assertEquals(app.localized(R.string.viewer_is_directory), vm.fileViewerState.value.error)
            }
            val before = ops.toList()
            assertEquals(listOf("/directory", "/private", "/restricted"), before.takeLast(3))

            assertTrue(app.hostStore.save(listOf(host.copy(port = 2222))))
            assertFalse(vm.openTerminalPreview(ts, "/restricted", retry = true) { true })
            assertFalse(vm.openTerminalPreview(ts, "/work/a") { true })
            assertTrue(app.hostStore.save(listOf(host)))
            vm.sessions.invalidateTmuxNetwork(network.id)
            assertSame(ts, vm.sessions.get(ts.id))
            assertFalse(vm.openTerminalPreview(ts, "/work/a") { true })
            assertFalse(vm.openTerminalPreview(ts, "/restricted", retry = true) { true })
            assertEquals(before, ops.toList())
        } finally {
            vm.closeFiles()
            vm.sessions.close(ts.id)
        }
    }

    @Test fun relativePathResolvesAgainstMatchingOsc7ReportsAndReconfirmsDirectory(): Unit = runBlocking {
        val app = ApplicationProvider.getApplicationContext<MokeApplication>()
        val vm = MokeViewModel(app)
        val host = Host(id = "rel-target", host = "target.example")
        assertTrue(app.hostStore.save(listOf(host)))
        val route = vm.sessions.storedRouteOf(host.id) as Route.Ok
        val ts = vm.sessions.open(route.host, route.jump, route.network, ephemeral = true)
        val ops = PreviewTestSftp.operations
        ops.clear()
        PreviewTestSftp.connections.set(0)
        val rejected = AtomicInteger()
        suspend fun awaitState(check: () -> Boolean) = withTimeout(5_000) {
            while (!check()) { shadowOf(Looper.getMainLooper()).idle(); delay(10) }
        }
        try {
            val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
            val view = TerminalView(activity, null)
            val controller = ts.controller
            controller.selectionSessionId = ts.id
            controller.view = view
            controller.canPreviewPath = { vm.canPreviewPath(ts) }
            controller.directoryEvidence = { vm.terminalDirectory(ts) }
            controller.onContentAction = { action, selected, _ ->
                assertEquals(TextAction.PREVIEW, action)
                val file = checkNotNull(selected.hit.path?.resolved)
                val relative = selected.hit.entity == TextEntity.RELATIVE_PATH
                val directory = selected.evidence.source.takeIf { relative }
                val evidence = selected.evidence
                val anchored = { directory?.pane != true || controller.anchorHolds(evidence) }
                runBlocking {
                    if (directory != null && (!vm.confirmTerminalDirectory(ts, directory) || !anchored())) {
                        rejected.incrementAndGet()
                    } else {
                        assertTrue(vm.openTerminalPreview(ts, file) { true })
                    }
                }
            }
            view.setTerminalViewClient(controller)
            view.setTextSize(16)
            view.isFocusableInTouchMode = true
            activity.setContentView(view)
            view.attachSession(ts.session)
            shadowOf(Looper.getMainLooper()).idle()
            ts.dataReady.value = true
            "\u001b]7;file://target.example/work\u0007src/main.rs:12:5 \r\n\u001b]7;file://target.example/work\u0007"
                .toByteArray()
                .let { view.mEmulator.append(it, it.size) }
            awaitState { vm.terminalDirectory(ts)?.key != null }

            fun longPressRow0(): android.view.Menu {
                val event = MotionEvent.obtain(0, 1, MotionEvent.ACTION_DOWN, view.getPointX(4).toFloat(), view.getPointY(0) + 1f, 0)
                try { view.startTextSelectionMode(event) } finally { event.recycle() }
                val cursors = TerminalView::class.java.getDeclaredMethod("getTextSelectionCursorController")
                    .apply { isAccessible = true }.invoke(view) as TextSelectionCursorController
                return checkNotNull(cursors.actionMode).menu
            }

            val menu = longPressRow0()
            assertNotNull(menu.findItem(TextAction.PREVIEW.ordinal + 1))
            menu.performIdentifierAction(TextAction.PREVIEW.ordinal + 1, 0)
            awaitState { vm.fileViewerState.value.content != null }
            assertEquals(listOf("/work/src/main.rs"), ops.toList())
            assertEquals(0, rejected.get())
            shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(350))

            val capturedEvidence = checkNotNull(vm.terminalDirectory(ts))
            assertTrue(vm.confirmTerminalDirectory(ts, capturedEvidence))

            // Layer 1: if a newer OSC 7 directory arrives in the terminal stream after selection starts,
            // selection refresh invalidates the stale action before onContentAction is even invoked.
            val staleMenu = longPressRow0()
            assertNotNull(staleMenu.findItem(TextAction.PREVIEW.ordinal + 1))
            "\u001b]7;file://target.example/other\u0007".toByteArray().let { view.mEmulator.append(it, it.size) }
            awaitState { vm.terminalDirectory(ts)?.path == "/other" }
            staleMenu.performIdentifierAction(TextAction.PREVIEW.ordinal + 1, 0)
            assertEquals(0, rejected.get())
            assertEquals(listOf("/work/src/main.rs"), ops.toList())

            // Layer 2: once the session route changes, confirmTerminalDirectory rejects the captured evidence.
            assertTrue(app.hostStore.save(listOf(host.copy(port = 2222))))
            awaitState { !vm.canPreviewPath(ts) }
            assertFalse(vm.confirmTerminalDirectory(ts, capturedEvidence))
        } finally {
            vm.closeFiles()
            vm.sessions.close(ts.id)
        }
    }
}
