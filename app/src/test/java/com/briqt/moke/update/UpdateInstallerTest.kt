package com.briqt.moke.update

import android.app.Application
import android.content.Intent
import android.system.ErrnoException
import android.system.OsConstants
import androidx.test.core.app.ApplicationProvider
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.concurrent.thread
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class UpdateInstallerTest {
    private val app = ApplicationProvider.getApplicationContext<Application>()
    private val dir = File(app.noBackupFilesDir, "update")
    private val partial = File(dir, "update.apk.part")
    private val verified = File(dir, "update.apk")
    private val marker = File(app.noBackupFilesDir, "update-resume.json")
    private val release = UpdateRelease("v0.3.0", "https://example.invalid/releases/tag/v0.3.0")
    private val ownCert = "aa".repeat(32)
    private val otherCert = "bb".repeat(32)
    private val payload = ByteArray(196 * 1024) { i -> ((i * 31 + 7) and 0xff).toByte() }
    private val updatedPayload = ByteArray(160 * 1024) { i -> ((i * 17 + 3) and 0xff).toByte() }
    private lateinit var scope: CoroutineScope
    private val sessions = FakeSessionInstaller()

    @Before fun setUp() {
        dir.deleteRecursively()
        marker.delete()
        scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    }

    @After fun tearDown() {
        scope.cancel()
        dir.deleteRecursively()
    }

    private class FakeSessionInstaller : ApkSessionInstaller {
        val committed = CopyOnWriteArrayList<Pair<Int, ByteArray>>()
        val abandoned = CopyOnWriteArrayList<Int>()
        private val nextId = AtomicInteger(10)
        private val listeners = mutableMapOf<Int, (Int, InstallEvent) -> Unit>()

        override fun commit(apkFile: File, expectedPackage: String, onEvent: (Int, InstallEvent) -> Unit): Int {
            val id = nextId.incrementAndGet()
            committed += id to apkFile.readBytes()
            listeners[id] = onEvent
            return id
        }

        var leftoversAbandoned = 0
        /** Keeps the first piece of work on the files from ending. */
        var held: CountDownLatch? = null

        override fun abandonLeftovers() {
            held?.await(5, TimeUnit.SECONDS)
            leftoversAbandoned++
        }

        override fun abandon(sessionId: Int) {
            abandoned += sessionId
        }

        fun send(sessionId: Int, event: InstallEvent) {
            listeners[sessionId]?.invoke(sessionId, event)
        }
    }

    private data class RecordedRequest(val headers: Map<String, String>)

    private class LocalHttpServer(
        private val handler: (index: Int, req: RecordedRequest, socket: Socket) -> Unit,
    ) : AutoCloseable {
        private val server = ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))
        val requests = CopyOnWriteArrayList<RecordedRequest>()
        val url: String get() = "http://127.0.0.1:${server.localPort}/moke-terminal.apk"
        private val count = AtomicInteger(0)
        @Volatile private var running = true
        private val worker = thread(isDaemon = true) {
            while (running) {
                val socket = runCatching { server.accept() }.getOrNull() ?: break
                thread(isDaemon = true) {
                    socket.use { s ->
                        val reader = s.getInputStream().bufferedReader()
                        val requestLine = reader.readLine() ?: return@use
                        if (requestLine.isEmpty()) return@use
                        val headers = linkedMapOf<String, String>()
                        while (true) {
                            val line = reader.readLine() ?: break
                            if (line.isEmpty()) break
                            val sep = line.indexOf(':')
                            if (sep > 0) headers[line.substring(0, sep).trim().lowercase()] = line.substring(sep + 1).trim()
                        }
                        val rec = RecordedRequest(headers)
                        requests += rec
                        handler(count.getAndIncrement(), rec, s)
                    }
                }
            }
        }

        override fun close() {
            running = false
            try { server.close() } catch (_: Exception) {}
            worker.join(1_000)
        }
    }

    private fun writeHttp(socket: Socket, status: String, headers: Map<String, String>, body: ByteArray, flush: Boolean = true) {
        val out = socket.getOutputStream()
        val head = buildString {
            append("HTTP/1.1 ").append(status).append("\r\n")
            append("Connection: close\r\n")
            for ((k, v) in headers) append(k).append(": ").append(v).append("\r\n")
            append("\r\n")
        }
        out.write(head.toByteArray())
        out.write(body)
        if (flush) out.flush()
    }

    private fun own(version: String = "0.3.0") = ApkIdentity(app.packageName, version, listOf(ownCert), hasMultipleSigners = false)

    private fun installer(
        url: () -> String,
        apk: () -> ApkIdentity? = { own() },
        permitted: () -> Boolean = { true },
        other: () -> Boolean = { false },
        busy: Boolean = false,
        write: (java.io.RandomAccessFile, ByteArray, Int) -> Unit = { raf, buf, len -> raf.write(buf, 0, len) },
    ) = UpdateInstaller(
        app = app, scope = scope, interrupts = { busy }, downloadUrl = { url() }, readApk = { apk() }, readOwnSigners = { listOf(ownCert) },
        otherInstalled = other, canInstallPackages = permitted, sessionInstaller = sessions, writeChunk = write,
    )

    /** Opens the panel and asks for the download, as the button does. */
    private fun UpdateInstaller.download(of: UpdateRelease = this@UpdateInstallerTest.release) {
        openPanel(of)
        start(of)
    }

    private suspend inline fun <reified T : UpdateInstaller.State> UpdateInstaller.awaitState(): T =
        withTimeout(10_000) { state.first { it is T } } as T

    /** The work on the files that follows a state change. */
    private suspend fun awaitGone(vararg files: File) = withTimeout(10_000) {
        while (files.any { it.exists() }) kotlinx.coroutines.delay(5)
    }

    private fun serving(body: ByteArray) = LocalHttpServer { _, _, socket ->
        writeHttp(socket, "200 OK", mapOf("Content-Length" to body.size.toString(), "ETag" to "\"e\""), body)
    }

    /** The first answer breaks off half way; [then] answers what follows. */
    private fun cutOnce(etag: String = "\"old\"", then: (RecordedRequest, Socket) -> Unit) = LocalHttpServer { index, req, socket ->
        if (index == 0) {
            writeHttp(socket, "200 OK", mapOf("Content-Length" to payload.size.toString(), "ETag" to etag), payload.copyOfRange(0, payload.size / 2))
        } else then(req, socket)
    }

    @Test fun onlyThisAppOrTheTerminalPackageInTheReleasesVersionAndSignedAlikeIsInstalled() {
        fun allowed(apk: ApkIdentity?, signers: List<String> = listOf(ownCert)) = isInstallableUpdate(apk, app.packageName, "0.3.0", signers)
        assertTrue(allowed(own()))
        assertTrue(allowed(own().copy(packageName = TERMINAL_PACKAGE)))
        assertFalse(allowed(null))
        assertFalse(allowed(own().copy(packageName = "com.other.app")))
        assertFalse(allowed(own("0.2.6")))
        assertFalse(allowed(own().copy(signerDigests = listOf(otherCert))))
        assertFalse(allowed(own().copy(packageName = TERMINAL_PACKAGE, signerDigests = listOf(otherCert))))
        assertFalse(allowed(own().copy(hasMultipleSigners = true)))
        assertFalse(allowed(own().copy(signerDigests = listOf(ownCert, otherCert))))
        assertFalse(allowed(own(), signers = emptyList()))

        // The system's reader takes a damaged archive for no package at all.
        val damaged = File(app.cacheDir, "damaged.apk")
        damaged.writeBytes(ByteArrayOutputStream().also { out ->
            ZipOutputStream(out).use { z -> z.putNextEntry(ZipEntry("AndroidManifest.xml")); z.write("corrupt".toByteArray()) }
        }.toByteArray())
        assertNull(readApkIdentity(app.packageManager, damaged))
        damaged.delete()
    }

    @Test fun aRefusedPackageIsDeletedAndNotHandedToTheSystem() = runBlocking {
        serving(payload).use { server ->
            val installer = installer({ server.url }, apk = { own().copy(signerDigests = listOf(otherCert)) })
            installer.download()
            assertEquals(UpdateInstaller.Failure.VERIFY, installer.awaitState<UpdateInstaller.State.Failed>().reason)
            assertTrue(sessions.committed.isEmpty())
            assertFalse(partial.exists() || verified.exists())
        }
    }

    @Test fun aDownloadThatBrokeOffGoesOnFromWhereItStopped() = runBlocking {
        val cut = payload.size / 2
        cutOnce { req, socket ->
            assertEquals("bytes=$cut-", req.headers["range"])
            assertEquals("\"old\"", req.headers["if-range"])
            val rest = payload.copyOfRange(cut, payload.size)
            val headers = mapOf("Content-Length" to rest.size.toString(), "Content-Range" to "bytes $cut-${payload.size - 1}/${payload.size}", "ETag" to "\"old\"")
            writeHttp(socket, "206 Partial Content", headers, rest)
        }.use { server ->
            val installer = installer({ server.url })
            installer.download()
            assertEquals(UpdateInstaller.Failure.NETWORK, installer.awaitState<UpdateInstaller.State.Failed>().reason)
            assertEquals(cut.toLong(), partial.length())

            installer.download()
            installer.awaitState<UpdateInstaller.State.Installing>()
            assertArrayEquals(payload, sessions.committed.single().second)

            val sid = sessions.committed.single().first
            val confirm = Intent("confirm")
            sessions.send(sid, InstallEvent.PendingUserAction(confirm))
            assertEquals(UpdateInstaller.State.Installing(confirm), installer.state.value)
            installer.consumeConfirmIntent(confirm)
            assertEquals(UpdateInstaller.State.Installing(), installer.state.value)
            // Declined at the system's question: the package stays for another try.
            sessions.send(sid, InstallEvent.Aborted)
            assertEquals(UpdateInstaller.State.Ready(replacesThisApp = true), installer.state.value)
            assertTrue(verified.isFile)

            installer.install()
            installer.awaitState<UpdateInstaller.State.Installing>()
            // The question that does not come up, or is left with the button, keeps it as well.
            installer.declined()
            assertEquals(UpdateInstaller.State.Ready(replacesThisApp = true), installer.state.value)
            assertTrue(verified.isFile)
        }
    }

    @Test fun aFileThatChangedMeanwhileIsDownloadedFromTheStart() = runBlocking {
        // The second answer ignores the condition and sends the tail of another file.
        val answers = AtomicInteger()
        cutOnce { _, socket ->
            if (answers.getAndIncrement() == 0) {
                val cut = payload.size / 2
                val tail = payload.copyOfRange(cut, payload.size)
                val headers = mapOf("Content-Length" to tail.size.toString(), "Content-Range" to "bytes $cut-${payload.size - 1}/${payload.size}", "ETag" to "\"new\"")
                writeHttp(socket, "206 Partial Content", headers, tail)
            } else {
                writeHttp(socket, "200 OK", mapOf("Content-Length" to updatedPayload.size.toString(), "ETag" to "\"new\""), updatedPayload)
            }
        }.use { server ->
            val installer = installer({ server.url })
            installer.download()
            installer.awaitState<UpdateInstaller.State.Failed>()
            installer.download()
            installer.awaitState<UpdateInstaller.State.Installing>()
            assertArrayEquals(updatedPayload, sessions.committed.single().second)
        }
    }

    @Test fun anotherReleaseDoesNotContinueWhatWasKept() = runBlocking {
        cutOnce { req, socket ->
            assertNull(req.headers["range"])
            writeHttp(socket, "200 OK", mapOf("Content-Length" to updatedPayload.size.toString()), updatedPayload)
        }.use { server ->
            val installer = installer({ server.url }, apk = { own("0.3.1") })
            installer.download()
            installer.awaitState<UpdateInstaller.State.Failed>()
            installer.download(UpdateRelease("v0.3.1", release.pageUrl))
            installer.awaitState<UpdateInstaller.State.Installing>()
            assertArrayEquals(updatedPayload, sessions.committed.single().second)
        }
    }

    @Test fun cancellingOrTurningToAnotherReleaseStopsAndDeletes() = runBlocking {
        val finish = CountDownLatch(1)
        LocalHttpServer { _, _, socket ->
            val out = socket.getOutputStream()
            out.write("HTTP/1.1 200 OK\r\nConnection: close\r\nContent-Length: ${payload.size}\r\n\r\n".toByteArray())
            out.write(payload, 0, 16 * 1024)
            out.flush()
            finish.await(5, TimeUnit.SECONDS)
        }.use { server ->
            try {
                var chunk = CountDownLatch(1)
                val installer = installer({ server.url }, write = { raf, buf, len -> raf.write(buf, 0, len); chunk.countDown() })
                for (drop in listOf(installer::cancel, { installer.offered("v0.3.1") })) {
                    chunk = CountDownLatch(1)
                    installer.download()
                    assertTrue(chunk.await(5, TimeUnit.SECONDS))
                    drop()
                    assertEquals(UpdateInstaller.State.Idle, installer.state.value)
                    awaitGone(dir)
                }
                assertTrue(sessions.committed.isEmpty())
            } finally {
                finish.countDown()
            }
        }
    }

    @Test fun theSystemIsNotAskedWhileThePanelIsClosed() = runBlocking {
        val release = CountDownLatch(1)
        LocalHttpServer { _, _, socket ->
            release.await(5, TimeUnit.SECONDS)
            writeHttp(socket, "200 OK", mapOf("Content-Length" to payload.size.toString()), payload)
        }.use { server ->
            // Closed while downloading: nothing is handed to the system.
            val installer = installer({ server.url })
            installer.download()
            installer.closePanel()
            release.countDown()
            assertTrue(installer.awaitState<UpdateInstaller.State.Ready>().replacesThisApp)
            assertTrue(sessions.committed.isEmpty())

            // Closed while the system was preparing its question: it is dropped when it arrives.
            installer.openPanel(this@UpdateInstallerTest.release)
            installer.install()
            installer.awaitState<UpdateInstaller.State.Installing>()
            installer.closePanel()
            val sid = sessions.committed.single().first
            sessions.send(sid, InstallEvent.PendingUserAction(Intent("confirm")))
            assertEquals(UpdateInstaller.State.Ready(replacesThisApp = true), installer.state.value)
            assertEquals(listOf(sid), sessions.abandoned)
        }
    }

    @Test fun whatIsInUseStopsOnlyAnInstallThatWouldCutIt() = runBlocking {
        serving(payload).use { server ->
            val own = installer({ server.url }, busy = true)
            own.download()
            assertTrue(own.awaitState<UpdateInstaller.State.Ready>().replacesThisApp)
            assertTrue(sessions.committed.isEmpty())
            own.cancel()

            val other = installer({ server.url }, apk = { own().copy(packageName = TERMINAL_PACKAGE) }, busy = true)
            other.download()
            other.awaitState<UpdateInstaller.State.Installing>()
            assertEquals(1, sessions.committed.size)
        }
    }

    @Test fun afterAFailedInstallRetryingDownloadsAgain() = runBlocking {
        serving(payload).use { server ->
            val installer = installer({ server.url })
            installer.download()
            installer.awaitState<UpdateInstaller.State.Installing>()
            sessions.send(sessions.committed.single().first, InstallEvent.Failed(UpdateInstaller.Failure.OTHER))
            assertEquals(UpdateInstaller.State.Failed(UpdateInstaller.Failure.OTHER, installing = true), installer.state.value)
            awaitGone(dir)
            installer.download()
            installer.awaitState<UpdateInstaller.State.Installing>()
            assertEquals(2, server.requests.size)
            assertNull(server.requests.last().headers["range"])
        }
    }

    @Test fun thePermissionIsAskedForBeforeAnythingIsDownloaded() = runBlocking {
        serving(payload).use { server ->
            var permitted = false
            val installer = installer({ server.url }, permitted = { permitted })
            installer.download()
            assertEquals(UpdateInstaller.State.NeedsPermission, installer.state.value)
            assertTrue(server.requests.isEmpty())

            // Given up in the dialog: permitting it later starts nothing, here or in a later process.
            installer.markOpeningPermissionSettings()
            installer.closePanel()
            permitted = true
            installer.onForeground()
            assertEquals(UpdateInstaller.State.Idle, installer.state.value)
            installer.startUp()
            awaitGone(marker)
            assertNull(installer.panel.value)

            // Android 11 ends the process when the permission is granted: the next one takes it up.
            permitted = false
            installer.download()
            installer.markOpeningPermissionSettings()
            permitted = true
            val restarted = installer({ server.url }, permitted = { permitted })
            restarted.startUp()
            restarted.awaitState<UpdateInstaller.State.Installing>()
            assertEquals(this@UpdateInstallerTest.release, restarted.panel.value)
        }
    }

    @Test fun whatIsRememberedForTheSettingsKeepsItsPlaceAmongTheWorkOnTheFiles() = runBlocking {
        val installer = installer({ error("nothing to download") }, permitted = { false })
        val hold = CountDownLatch(1)
        sessions.held = hold
        installer.startUp()
        installer.download()
        val written = launch(start = CoroutineStart.UNDISPATCHED) { installer.markOpeningPermissionSettings() }
        // Written past the queue, it would be there now, for the start of this run to delete.
        withTimeoutOrNull(500) { while (!marker.exists()) delay(5) }
        hold.countDown()
        withTimeout(10_000) { written.join() }
        awaitQueued(installer)
        assertTrue(marker.isFile)
    }

    @Test fun aPanelTheUserOpenedIsNotTakenOverByWhatIsRemembered() = runBlocking {
        marker.writeText("""{"tag":"v0.3.0","page":"${release.pageUrl}"}""")
        val installer = installer({ error("nothing to download") })
        val hold = CountDownLatch(1)
        sessions.held = hold
        installer.startUp()
        val chosen = UpdateRelease("v0.3.1", release.pageUrl)
        installer.openPanel(chosen)
        hold.countDown()
        awaitQueued(installer)
        assertEquals(chosen, installer.panel.value)
        assertEquals(UpdateInstaller.State.Idle, installer.state.value)
    }

    /** Returns once what was queued on the files before has ended. */
    private suspend fun awaitQueued(installer: UpdateInstaller) = withTimeout(10_000) { installer.settled() }

    @Test fun aRunStartsWithNothingFromTheOneBefore() = runBlocking {
        cutOnce { _, _ -> }.use { server ->
            val installer = installer({ server.url })
            installer.download()
            installer.awaitState<UpdateInstaller.State.Failed>()
            assertTrue(partial.isFile)
            installer({ server.url }).startUp()
            awaitGone(dir)
            assertEquals(1, sessions.leftoversAbandoned)
        }
    }

    @Test fun whereTheNewAppIsInstalledItIsOpenedInsteadOfDownloaded() = runBlocking {
        cutOnce { _, _ -> }.use { server ->
            var installed = false
            val installer = installer({ server.url }, other = { installed })
            installer.download()
            installer.awaitState<UpdateInstaller.State.Failed>()
            installed = true
            installer.openPanel(release)
            assertEquals(UpdateInstaller.State.Installed, installer.state.value)
            awaitGone(dir)
        }
    }

    @Test fun failuresSayWhy() = runBlocking {
        for ((status, reason) in listOf("404 Not Found" to UpdateInstaller.Failure.MISSING, "503 Unavailable" to UpdateInstaller.Failure.HTTP)) {
            LocalHttpServer { _, _, socket -> writeHttp(socket, status, mapOf("Content-Length" to "0"), ByteArray(0)) }.use { server ->
                val installer = installer({ server.url })
                installer.download()
                assertEquals(reason, installer.awaitState<UpdateInstaller.State.Failed>().reason)
            }
        }
        LocalHttpServer { _, _, socket -> writeHttp(socket, "206 Partial Content", mapOf("Content-Length" to "0"), ByteArray(0)) }.use { server ->
            val installer = installer({ server.url })
            installer.download()
            assertEquals(UpdateInstaller.State.Failed(UpdateInstaller.Failure.HTTP, code = 0), installer.awaitState<UpdateInstaller.State.Failed>())
        }
        serving(payload).use { server ->
            val installer = installer({ server.url }, write = { _, _, _ -> throw IOException("disk full", ErrnoException("write", OsConstants.ENOSPC)) })
            installer.download()
            assertEquals(UpdateInstaller.Failure.NO_SPACE, installer.awaitState<UpdateInstaller.State.Failed>().reason)
            awaitGone(dir)
        }
    }

    @Test fun whenOnePackageIsWantedNoOtherPasses() {
        fun apk(name: String) = ApkIdentity(name, "0.3.0", listOf(ownCert), false)
        val wanted = "com.briqt.moke"
        assertTrue(isInstallableUpdate(apk(wanted), TERMINAL_PACKAGE, "0.3.0", listOf(ownCert), wanted))
        assertFalse(isInstallableUpdate(apk(TERMINAL_PACKAGE), TERMINAL_PACKAGE, "0.3.0", listOf(ownCert), wanted))
        assertFalse("not without being asked for", isInstallableUpdate(apk(wanted), TERMINAL_PACKAGE, "0.3.0", listOf(ownCert)))
    }
}
