package com.briqt.moke.ui

import com.briqt.moke.data.StoreResult.Saved
import com.briqt.moke.core.uniffi.HostKeys
import android.app.Activity
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import com.briqt.moke.MokeApplication
import com.briqt.moke.R
import com.briqt.moke.terminal.HostTerminalSession
import com.briqt.moke.terminal.sftp.SftpStatus
import com.briqt.moke.terminal.sftp.SftpStatusException
import com.briqt.moke.data.AuthType
import com.briqt.moke.data.CredentialCrypto
import com.briqt.moke.localized
import com.briqt.moke.data.Host
import com.briqt.moke.data.HostProtocol
import com.briqt.moke.data.KeyEntry
import com.briqt.moke.data.NetworkEntry
import com.briqt.moke.data.Route
import com.briqt.moke.data.resolveRouteSummaries
import com.briqt.moke.net.RecoveryKind
import com.briqt.moke.data.summary
import com.briqt.moke.terminal.KernelTerminal
import com.briqt.moke.terminal.TerminalStatusText
import com.termux.view.TerminalView
import com.briqt.moke.terminal.sftp.DirectoryPreviewException
import com.briqt.moke.terminal.sftp.FileOrigin
import com.briqt.moke.terminal.sftp.RemoteEntry
import com.briqt.moke.terminal.sftp.RemoteFileContent
import com.briqt.moke.terminal.sftp.RemoteFileSnapshot
import com.briqt.moke.terminal.sftp.KernelFiles
import com.briqt.moke.terminal.sftp.RemoteListing
import com.briqt.moke.terminal.sftp.fileRoute
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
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
import org.robolectric.annotation.RealObject
import org.robolectric.util.ReflectionHelpers
import org.robolectric.annotation.GraphicsMode

@Implements(CredentialCrypto::class, isInAndroidSdk = false)
class PreviewTestStorage {
    @Implementation fun encrypt(plain: String) = plain
    @Implementation fun decrypt(blob: String) = blob
}

@Implements(KernelTerminal::class, isInAndroidSdk = false)
internal class PreviewTestShell {
    // These fixtures report directories and exercise file actions without a remote session.
    @Implementation fun start(session: HostTerminalSession) {}
    @Implementation(methodName = "server\$app") suspend fun server() = server

    companion object { @Volatile var server: HostKeys? = HostKeys("SHA256:terminal", null) }
}

@Implements(KernelFiles::class, isInAndroidSdk = false)
class PreviewTestSftp {
    companion object {
        val operations = CopyOnWriteArrayList<String>()
        val connections = AtomicInteger()
        /** The only server the last file was to be read from, if any. */
        @Volatile var server: HostKeys? = null
    }

    @RealObject private lateinit var page: KernelFiles
    private var connected = false
    private fun connect() {
        if (!connected) {
            connected = true
            connections.incrementAndGet()
        }
    }

    @Implementation suspend fun homePath() = "/"
    @Implementation suspend fun canonicalize(path: String) = path
    @Implementation suspend fun ensureConnected() { connect(); operations.add("directory connection") }
    @Implementation suspend fun list(path: String): RemoteListing {
        connect()
        operations.add("list $path")
        return RemoteListing(emptyList(), FileOrigin(ReflectionHelpers.getField(page, "target"), HostKeys("SHA256:terminal", null)))
    }
    @Implementation suspend fun inspectAndRead(
        path: String, confirmed: Boolean, onProgress: (Long, Long) -> Unit, server: HostKeys?,
    ): RemoteFileContent {
        connect()
        operations.add(path)
        PreviewTestSftp.server = server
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
    @org.junit.After fun finishApplication() = finishTerminalApplication()

    @Test fun genericTerminalFailuresAreDisplayedOnce() {
        val app = ApplicationProvider.getApplicationContext<MokeApplication>()
        val generic = app.localized(R.string.session_connect_failed)
        assertEquals(generic, TerminalStatusText.connectFailed(app, generic))
        assertEquals(app.localized(R.string.term_connect_failed, "detail"), TerminalStatusText.connectFailed(app, "detail"))
    }

    @Test fun filesRetryRechecksTheStoredRouteAndReopensOnlyTheFailedFile(): Unit = runBlocking {
        val app = ApplicationProvider.getApplicationContext<MokeApplication>()
        val host = Host()
        assertTrue(app.kernelStores.putHost(host, false) is Saved)
        val vm = MokeViewModel(app)
        val ops = PreviewTestSftp.operations
        ops.clear()
        suspend fun awaitState(check: () -> Boolean) = withTimeout(5_000) {
            while (!check()) { shadowOf(Looper.getMainLooper()).idle(); delay(10) }
        }
        val place = FilesPlace.OfHost(host.id)
        val files = vm.files(place)
        try {
            awaitState { resolveRouteSummaries(host.id, vm.hostsState.value, vm.networksState.value, vm.keysState.value) is Route.Ok }
            files.open(host.summary())
            awaitState { files.state.value.path == "/" }
            ops.clear()
            files.openDocument(RemoteEntry("retry", "/retry", false, false, 1, 0, "", FileOrigin(checkNotNull(app.fileRoute(host.id).target))))
            awaitState { files.viewer.value.error.isNotEmpty() }
            assertEquals(RecoveryKind.RETRY, files.viewer.value.recovery?.kind)
            files.retryDocument(host.id)
            awaitState { files.viewer.value.content != null }
            assertEquals(listOf("/retry", "/retry"), ops.toList())
            assertTrue(app.kernelStores.removeHost(host.id) is Saved)
            files.retryDocument(host.id)
            assertEquals(app.localized(R.string.route_missing_host), files.viewer.value.error)
            assertEquals(listOf("/retry", "/retry"), ops.toList())
        } finally {
            vm.closeFiles(place)
        }
    }

    @Test fun previewReadsOnlyTheSelectedSessionPathAndRechecksTheSavedRoute(): Unit = runBlocking {
        val app = ApplicationProvider.getApplicationContext<MokeApplication>()
        val vm = MokeViewModel(app)
        val network = NetworkEntry(id = "preview", name = "preview", proxyHost = "proxy.example")
        val host = Host(id = "target", host = "target.example", useMosh = true, networkId = network.id)
        assertTrue(app.kernelStores.putNetwork(network, false) is Saved)
        assertTrue(app.kernelStores.putHost(host, false) is Saved)
        val saved = vm.sessions.storedRouteOf(host.id)
        val route = saved.route as Route.Ok
        val ts = vm.sessions.open(route.host, route.jump, route.network, networkEpoch = saved.epoch, sshInsteadOfMosh = true, ephemeral = true)
        val ops = PreviewTestSftp.operations
        ops.clear()
        PreviewTestSftp.connections.set(0)
        suspend fun awaitState(check: () -> Boolean) = withTimeout(5_000) {
            while (!check()) { shadowOf(Looper.getMainLooper()).idle(); delay(10) }
        }
        val place = FilesPlace.FromTerminal(ts.id)
        val preview = vm.files(place)
        try {
            val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
            val view = TerminalView(activity, null)
            val controller = ts.controller
            controller.selectionSessionId = ts.id
            controller.view = view
            controller.canPreviewPath = { vm.canPreviewPath(ts) }
            view.setTerminalViewClient(controller)
            view.setTextSize(16)
            view.isFocusableInTouchMode = true
            activity.setContentView(view)
            view.layout(0, 0, 600, 400)
            view.attachSession(ts.session)
            ts.dataReady.value = true
            ts.session.onProjectedEnd(0)
            awaitState { !ts.alive.value && vm.canPreviewPath(ts) }
            assertTrue(ts.sshInsteadOfMosh)
            assertTrue(ops.isEmpty())
            assertFalse(preview.preview(ts, "/work/a") { false })
            assertTrue(ops.isEmpty())
            assertEquals(0, PreviewTestSftp.connections.get())
            // The terminal preview action opens the path the selection resolved.
            assertTrue(preview.preview(ts, "/work/a") { true })
            awaitState { preview.viewer.value.content != null }
            assertEquals(listOf("/work/a"), ops.toList())
            assertEquals(PreviewTestShell.server, PreviewTestSftp.server)
            assertEquals(1, PreviewTestSftp.connections.get())
            assertEquals("", preview.state.value.path)
            // One that never got to a server showed no path of any.
            val known = PreviewTestShell.server
            PreviewTestShell.server = null
            try { assertFalse(preview.preview(ts, "/work/a") { true }) } finally { PreviewTestShell.server = known }
            // The renderer can also request retry while its old content is still present.
            assertTrue(preview.preview(ts, "/work/a", retry = true) { true })
            awaitState { preview.viewer.value.content != null && !preview.viewer.value.loading }
            assertEquals(listOf("/work/a", "/work/a"), ops.toList())
            assertEquals(1, PreviewTestSftp.connections.get())
            val refused = vm.sessions.open(route.host, network = route.network, refusal = "unavailable", networkEpoch = saved.epoch, ephemeral = true)
            val telnet = host.copy(hostProtocol = HostProtocol.TELNET).summary()
            val plain = vm.sessions.open(telnet, network = route.network, networkEpoch = saved.epoch, ephemeral = true)
            try {
                assertNull(vm.sessions.previewRoute(refused, route))
                assertNull(vm.sessions.previewRoute(plain, Route.Ok(telnet, null, route.network)))
            } finally {
                vm.sessions.close(refused.id)
                vm.sessions.close(plain.id)
            }
            assertTrue(preview.preview(ts, "/missing") { true })
            awaitState { preview.viewer.value.error.isNotEmpty() }
            assertEquals(app.localized(R.string.viewer_file_missing, "/missing"), preview.viewer.value.error)
            preview.pauseForRecovery()
            assertEquals(listOf("/work/a", "/work/a", "/missing"), ops.toList())
            assertTrue(preview.preview(ts, "/missing", retry = true) { true })
            awaitState { preview.viewer.value.error.isNotEmpty() }
            assertEquals(app.localized(R.string.viewer_file_missing, "/missing"), preview.viewer.value.error)
            assertEquals(listOf("/work/a", "/work/a", "/missing", "/missing"), ops.toList())
            for (path in listOf("/directory", "/private", "/restricted")) {
                assertTrue(preview.preview(ts, path) { true })
                awaitState { preview.viewer.value.error.isNotEmpty() }
                assertNull(preview.viewer.value.content)
                assertEquals(path, preview.viewer.value.path)
                if (path == "/directory") assertEquals(app.localized(R.string.viewer_is_directory), preview.viewer.value.error)
            }
            val before = ops.toList()
            assertEquals(listOf("/directory", "/private", "/restricted"), before.takeLast(3))

            assertTrue(app.kernelStores.putHost(host.copy(port = 2222), true) is Saved)
            assertFalse(preview.preview(ts, "/restricted", retry = true) { true })
            assertFalse(preview.preview(ts, "/work/a") { true })
            assertTrue(app.kernelStores.putHost(host, true) is Saved)
            vm.sessions.invalidateTmuxNetwork(network.id)
            assertSame(ts, vm.sessions.get(ts.id))
            assertFalse(preview.preview(ts, "/work/a") { true })
            assertFalse(preview.preview(ts, "/restricted", retry = true) { true })
            assertEquals(before, ops.toList())
        } finally {
            vm.closeFiles(place)
            vm.sessions.close(ts.id)
        }
    }

    @Test fun relativePathResolvesAgainstMatchingOsc7ReportsAndReconfirmsDirectory(): Unit = runBlocking {
        val app = ApplicationProvider.getApplicationContext<MokeApplication>()
        val vm = MokeViewModel(app)
        val host = Host(id = "rel-target", host = "target.example")
        assertTrue(app.kernelStores.putHost(host, false) is Saved)
        val saved = vm.sessions.storedRouteOf(host.id)
        val route = saved.route as Route.Ok
        val ts = vm.sessions.open(route.host, route.jump, route.network, networkEpoch = saved.epoch, ephemeral = true)
        val ops = PreviewTestSftp.operations
        ops.clear()
        PreviewTestSftp.connections.set(0)
        suspend fun awaitState(check: () -> Boolean) = withTimeout(5_000) {
            while (!check()) { shadowOf(Looper.getMainLooper()).idle(); delay(10) }
        }
        val previewPlace = FilesPlace.FromTerminal(ts.id)
        val sessionPlace = FilesPlace.OfSession(ts.id)
        val preview = vm.files(previewPlace)
        val sessionFiles = vm.files(sessionPlace)
        try {
            val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
            val view = TerminalView(activity, null)
            val controller = ts.controller
            controller.selectionSessionId = ts.id
            controller.view = view
            controller.canPreviewPath = { vm.canPreviewPath(ts) }
            controller.directoryEvidence = { vm.terminalDirectory(ts) }
            view.setTerminalViewClient(controller)
            view.setTextSize(16)
            view.isFocusableInTouchMode = true
            activity.setContentView(view)
            view.attachSession(ts.session)
            shadowOf(Looper.getMainLooper()).idle()
            ts.dataReady.value = true
            fun report(path: String, row: Int) =
                controller.onDirectoryAt(checkNotNull(ts.session.emulator), "file://target.example$path", row, 0, false, 0, 0, 0)
            report("/work", 0)
            report("/work", 1)
            awaitState { vm.terminalDirectory(ts)?.key != null }
            assertTrue(preview.preview(ts, "/work/src/main.rs") { true })
            awaitState { preview.viewer.value.content != null }
            assertEquals(listOf("/work/src/main.rs"), ops.toList())

            val capturedEvidence = checkNotNull(vm.terminalDirectory(ts))
            assertTrue(vm.confirmTerminalDirectory(ts, capturedEvidence))
            report("/other", 2)
            awaitState { vm.terminalDirectory(ts)?.path == "/other" }

            // The files page of the session starts in its directory.
            sessionFiles.open(host.summary(), ts)
            awaitState { sessionFiles.state.value.path.isNotEmpty() }
            assertEquals("/other", sessionFiles.state.value.path)

            // Another login may have other files under the same path, and the session would be sent paths of those.
            ops.clear()
            val key = KeyEntry(id = "rel-key", name = "key", privateKeyPem = "sample")
            assertTrue(app.kernelStores.putKey(key, false, null) is Saved)
            assertTrue(app.kernelStores.putHost(host.copy(authType = AuthType.KEY, keyId = key.id), true) is Saved)
            awaitState { (resolveRouteSummaries(host.id, vm.hostsState.value, vm.networksState.value, vm.keysState.value) as? Route.Ok)?.host?.keyId == key.id }
            assertFalse(preview.preview(ts, "/work/src/main.rs") { true })
            assertFalse(vm.canPreviewPath(ts))
            sessionFiles.open(host.summary(), ts)
            awaitState { sessionFiles.state.value.error.isNotEmpty() }
            assertEquals(app.localized(R.string.route_changed), sessionFiles.state.value.error)
            assertEquals(emptyList<String>(), ops.toList())

            // Once the session route changes, confirmTerminalDirectory rejects the captured evidence.
            assertTrue(app.kernelStores.putHost(host.copy(port = 2222), true) is Saved)
            awaitState { !vm.canPreviewPath(ts) }
            assertFalse(vm.confirmTerminalDirectory(ts, capturedEvidence))
        } finally {
            vm.closeFiles(previewPlace)
            vm.closeFiles(sessionPlace)
            vm.sessions.close(ts.id)
        }
    }
}
