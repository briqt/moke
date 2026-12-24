package com.briqt.moke.terminal.attach

import com.briqt.moke.data.StoreResult.Saved
import android.app.Activity
import android.content.pm.ProviderInfo
import android.net.Uri
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import com.briqt.moke.MokeApplication
import com.briqt.moke.core.uniffi.AttachSource
import com.briqt.moke.core.uniffi.HostAnswer
import com.briqt.moke.core.uniffi.HostRequest
import com.briqt.moke.core.uniffi.HostWork
import com.briqt.moke.localized
import com.briqt.moke.terminal.KernelTerminal
import com.briqt.moke.terminal.KernelScreen
import com.briqt.moke.terminal.KnownHosts
import com.briqt.moke.terminal.TerminalAlerts
import com.briqt.moke.terminal.TmuxPresence
import com.briqt.moke.data.Host
import com.briqt.moke.data.Route
import com.briqt.moke.data.summary
import com.briqt.moke.terminal.FileRequests
import com.briqt.moke.terminal.HostKeyPrompt
import com.briqt.moke.terminal.sftp.KernelFiles
import com.briqt.moke.terminal.sftp.Relay
import com.briqt.moke.terminal.sftp.RemoteFileContent
import com.briqt.moke.terminal.sftp.TransferDiscardTest
import com.briqt.moke.terminal.sftp.deleteListed
import com.briqt.moke.ui.FileViewerUiState
import com.briqt.moke.ui.FilesPlace
import com.briqt.moke.ui.MokeViewModel
import com.briqt.moke.ui.PreviewTestStorage
import com.briqt.moke.ui.finishTerminalApplication
import com.sun.jna.NativeLibrary
import com.termux.view.TerminalView
import java.io.File
import java.util.UUID
import kotlinx.coroutines.*
import org.junit.After
import org.junit.Assert.*
import org.junit.Assume.assumeNotNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = MokeApplication::class, shadows = [PreviewTestStorage::class])
class KernelAttachmentTest {
    private val app = ApplicationProvider.getApplicationContext<MokeApplication>()

    // Startup maintenance also opens the kernel when the server fixture is absent.
    @After fun releaseApplication() = finishTerminalApplication()

    private fun host(): Host {
        val server = System.getenv("MOKE_SSH_IT")
        assumeNotNull(server)
        return Host(host = server!!.substringBeforeLast(':'), port = server.substringAfterLast(':').toInt(),
            username = checkNotNull(System.getenv("MOKE_SSH_IT_USER")), password = checkNotNull(System.getenv("MOKE_SSH_IT_PASS")))
    }

    /** Only replace the device provider. Hand the real kernel a newly owned descriptor. */
    private class Source(val file: File, val uri: String = file.path, val beforeOpen: suspend () -> Unit = {}) : FileRequests {
        override suspend fun answer(source: ULong, resource: ULong, job: HostWork, hand: (AutoCloseable) -> Unit): HostAnswer {
            val request = job.request as HostRequest.FileOpen
            check(request.uri == uri)
            beforeOpen()
            val lib = NativeLibrary.getProcess()
            val fd = lib.getFunction("open").invokeInt(arrayOf<Any>(file.path, 0))
            check(fd >= 0)
            hand(AutoCloseable { lib.getFunction("close").invokeInt(arrayOf(fd)) })
            return HostAnswer.File(resource, fd, uri, 0u, true, true, false, null, null, null)
        }
    }

    /** The terminal stays with its server when another one takes the address over, and so do its files. */
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Test(timeout = 90_000)
    fun attachmentBatchUploadsThroughTheKernel(): Unit = runBlocking {
        val first = host()
        val second = checkNotNull(System.getenv("MOKE_SSH_IT_JUMP"))
        val old = app.kernelHost.fileRequests
        val trust = HostKeyPrompt.autoTrust
        val file = File.createTempFile("source", ".txt", app.cacheDir)
        val window = Robolectric.buildActivity(Activity::class.java).setup()
        TerminalAlerts.onAppStarted()
        Relay().use { relay ->
            relay.lead("${first.host}:${first.port}")
            val host = first.copy(id = UUID.randomUUID().toString(), host = "127.0.0.1", port = relay.port)
            assertTrue(app.kernelStores.putHost(host, false) is Saved)
            assertTrue(app.kernelStores.putHost(first, false) is Saved)
            try {
                file.writeText("one batch")
                app.kernelHost.fileRequests = Source(file)
                HostKeyPrompt.autoTrust = true
                val route = Route.Ok(host.summary(), null, null)
                val source = AttachSource(file.path, "${UUID.randomUUID()}.txt", "text/plain", "file")
                val ts = app.sessions.open(host.summary(), networkEpoch = 0)
                // Pasted while the terminal still starts: it is not even admitted before it has a size.
                val pending = async(Dispatchers.IO) {
                    uploadAttachments(app, route, 0, checkNotNull(ts.transport.admitted()), listOf(source, source)) {}
                }
                ts.session.updateSize(90, 30, 8, 16)
                until("upload") { pending.isCompleted }
                val result = pending.await()
                assertFalse(result.inserted)
                assertEquals(2, result.paths.distinct().size)
                suspend fun <T> page(at: Host = host, use: suspend (KernelFiles) -> T): T {
                    val done = async(Dispatchers.IO) { KernelFiles(at.summary(), null, app).use { use(it) } }
                    until("page") { done.isCompleted }
                    return done.await()
                }
                page { reader ->
                    for (path in result.paths) {
                        assertTrue(path.startsWith(result.directory + "/"))
                        val content = reader.inspectAndRead(path, server = null) as RemoteFileContent.Text
                        assertEquals("one batch", content.decoded.text)
                        reader.deleteListed(path)
                    }
                }

                // The same from another page: its paths go in by themselves once the terminal is shown.
                val uri = Uri.parse("content://files/document")
                val provider = ProviderInfo().apply {
                    authority = uri.authority
                    packageName = "documents"
                    name = "documents.Provider"
                }
                shadowOf(app.packageManager).addOrUpdateProvider(provider)
                Robolectric.buildContentProvider(TransferDiscardTest.Media::class.java).create(provider)
                app.kernelHost.fileRequests = Source(file, uri.toString())
                val tag = "share" + UUID.randomUUID().toString().replace("-", "")
                suspend fun atFirst(command: String) = page(first) { checkNotNull(it.probe(command)) { command } }
                /** What the share ended with, and the line that the terminal got from it. */
                suspend fun share(): Pair<AttachmentStatus?, String> {
                    ts.transport.write("stty -echo; cat > $tag\r")
                    until("reader") { atFirst("test -e $tag && echo ready || echo waiting").trim() == "ready" }
                    assertTrue(app.sessions.attachmentUploads.start(ts, listOf(uri), opening = true))
                    val view = TerminalView(window.get(), null)
                    ts.controller.view = view
                    view.setTerminalViewClient(ts.controller)
                    view.setTextSize(16)
                    window.get().setContentView(view)
                    view.layout(0, 0, 720, 480)
                    view.attachSession(ts.session)
                    TerminalAlerts.visibleSessionId = ts.id
                    until("share") { ts.attachments.value !is AttachmentStatus.Uploading }
                    ts.transport.write("END\r\u0004")
                    until("line") { atFirst("grep -c END $tag; true").trim() == "1" }
                    TerminalAlerts.visibleSessionId = null
                    ts.controller.view = null
                    return ts.attachments.value to atFirst("cat $tag; rm $tag")
                }
                val shared = share().let { (status, line) ->
                    val done = status as? AttachmentStatus.Uploaded ?: error("$status")
                    assertTrue(done.inserted)
                    assertEquals("${done.paths.single()} END\n", line)
                    done
                }
                assertEquals("one batch", atFirst("cat ${shared.paths.single()}; rm ${shared.paths.single()}"))
                app.sessions.attachmentUploads.dismiss(ts, shared)

                relay.lead(second, cut = false)
                val gate = KnownHosts.idOf(host.host, host.port)
                app.kernelStores.fingerprint(gate, checkNotNull(app.knownHosts.stored(gate)))
                // The other one is trusted by now, as after its files were opened.
                val holds = "test -e ${result.paths.first()} && echo there || echo missing"
                assertEquals("missing", page { it.probe(holds) }?.trim())
                val root = checkNotNull(ts.transport.root)
                val late = async(Dispatchers.IO) {
                    runCatching { uploadAttachments(app, route, 0, root, listOf(source)) {} }.exceptionOrNull()
                }
                until("refusal") { late.isCompleted }
                assertEquals(com.briqt.moke.R.string.attach_other_server, (late.await() as? AttachmentProblem)?.text)
                assertEquals("missing", page { it.probe(holds) }?.trim())
                val files = "find ${result.directory} 2>/dev/null; echo end"
                val before = page { it.probe(files) }
                val (refused, line) = share()
                assertEquals(AttachmentStatus.Failed(app.getString(com.briqt.moke.R.string.attach_other_server), false), refused)
                assertEquals("END\n", line)
                assertEquals(before, page { it.probe(files) })
                assertTrue(ts.alive.value)

                // Nor is a file opened there that this terminal tells of, though there is one of that name.
                val name = "$tag.txt"
                val there = checkNotNull(page { it.probe("echo second > $name; echo \$PWD/$name") }).trim()
                assertEquals(there, atFirst("echo first > $name; echo \$PWD/$name").trim())
                val vm = MokeViewModel(app)
                val place = FilesPlace.FromTerminal(ts.id)
                val previewFiles = vm.files(place)
                suspend fun preview(): FileViewerUiState {
                    val opened = async(Dispatchers.Main.immediate) { previewFiles.preview(ts, there) { true } }
                    until("preview") { opened.isCompleted && !previewFiles.viewer.value.loading }
                    assertTrue(opened.await())
                    return previewFiles.viewer.value
                }
                try {
                    preview().let {
                        assertNull(it.content)
                        assertEquals(app.localized(com.briqt.moke.R.string.terminal_preview_other_server), it.error)
                    }
                    page { it.probe("rm $name") }
                    // The first one is back, and the terminal has ended with its connection.
                    app.kernelStores.fingerprint(gate, checkNotNull(app.knownHosts.stored(gate)))
                    relay.lead("${first.host}:${first.port}")
                    until("end") { !ts.alive.value }
                    assertEquals("first\n", (preview().content as RemoteFileContent.Text).decoded.text)
                    atFirst("rm $name; echo gone")
                } finally {
                    vm.closeFiles(place)
                }
            } finally {
                file.delete()
                app.sessions.sessions.value.forEach { app.sessions.close(it.id) }
                window.pause().stop().destroy()
                // Later tests of the same process share the list of hosts.
                for (id in listOf(host.id, first.id)) app.kernelStores.removeHost(id)
                TerminalAlerts.visibleSessionId = null
                TerminalAlerts.resetVisibilityForTest()
                HostKeyPrompt.autoTrust = trust
                app.kernelHost.fileRequests = old
            }
        }
    }

    private suspend fun until(label: String, ready: suspend () -> Boolean) {
        val limit = System.nanoTime() + 20_000_000_000L
        while (!ready()) {
            check(System.nanoTime() < limit) { label }
            HostKeyPrompt.pending.value?.let { HostKeyPrompt.resolve(it.id, true) }
            shadowOf(Looper.getMainLooper()).idle()
            yield()
        }
    }

    @Test(timeout = 100_000)
    fun insertionWaitsForEarlierChangesAndStaysInItsPane(): Unit = runBlocking {
        val host = host()
        assertTrue(app.kernelStores.putHost(host, false) is Saved)
        val route = Route.Ok(host.summary(), null, null)
        val original = app.kernelHost.fileRequests
        val trust = HostKeyPrompt.autoTrust
        val file = File.createTempFile("attachment", ".txt", app.cacheDir)
        val opening = CompletableDeferred<Unit>()
        val proceed = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val queued = CompletableDeferred<Unit>()
        val tag = "batch" + UUID.randomUUID().toString().replace("-", "")
        val sessions = app.sessions
        try {
            file.writeText("payload")
            app.kernelHost.fileRequests = Source(file) {
                opening.complete(Unit)
                withTimeout(30_000) { proceed.await() }
            }
            HostKeyPrompt.autoTrust = true
            KernelFiles(host.summary(), null, app).use { observer ->
                val connecting = async(Dispatchers.IO) { withTimeout(20_000) { observer.ensureConnected() } }
                until("observer") { connecting.isCompleted }
                connecting.await()
                suspend fun exec(command: String) = withTimeout(15_000) {
                    checkNotNull(observer.probe(command)) { command }
                }
                fun reader(index: Int) = "stty -echo; cat > $tag.$index; touch $tag.done$index; cat > $tag.next$index; touch $tag.end$index; cat >/dev/null"
                val source = sessions.open(host.summary(), networkEpoch = 0, startupCommand = "exit 0", ephemeral = true)
                source.session.updateSize(90, 30, 8, 16)
                until("source ended") { !source.alive.value && source.tmuxState.value.presence is TmuxPresence.Ended }
                val creating = async(Dispatchers.Default) { sessions.tmux.create(source, tag) }
                until("new session") { creating.isCompleted }
                val ts = checkNotNull(creating.await()?.let(sessions::get))
                val visit = Any()
                ts.tmux.visibility(visit, true)
                try {
                    ts.session.updateSize(90, 30, 8, 16)
                    until("client attached") { ts.tmuxState.value.currentBinding?.session?.name == tag }
                    val observed = async(Dispatchers.Default) { ts.tmux.freshPane() }
                    until("first observation") { observed.isCompleted }
                    val first = checkNotNull(observed.await()).pane.id
                    exec("tmux send-keys -t $first '${reader(1)}' Enter")
                    val second = exec("tmux split-window -d -t $first -P -F '#{pane_id}' '${reader(2)}'").trim()
                    assertTrue(second.matches(Regex("%[0-9]+")))
                    until("both readers ready") {
                        exec("test -f $tag.1 && test -f $tag.2 && test ! -s $tag.1 && test ! -s $tag.2 && echo ready || echo waiting").trim() == "ready"
                    }
                    val terminal = ts.transport as KernelTerminal
                    val root = checkNotNull(terminal.root)
                    val screen = ts.session.emulator as KernelScreen
                    val expected = screen.context().copy(visible = true)
                    val paused = CompletableDeferred<Unit>()
                    assertTrue(terminal.dispatch {
                        it.changeContext(expected, 0u)
                        paused.complete(Unit)
                        withTimeout(30_000) { release.await() }
                    })
                    until("command pump held") { paused.isCompleted }
                    val task = async(Dispatchers.IO) {
                        uploadAttachments(app, route, 0, root,
                            listOf(AttachSource(file.path, "$tag.txt", "text/plain", "file")), expected,
                            barrier = {
                                AttachmentBarrier(checkNotNull(terminal.barrier())) { true }.also { queued.complete(Unit) }
                            }) {}
                    }
                    until("source requested") { opening.isCompleted }
                    exec("tmux select-pane -t $second")
                    val changed = async(Dispatchers.Default) { ts.tmux.freshPane() }
                    until("pane switch observed") { changed.isCompleted && ts.tmuxState.value.currentPane?.pane?.id == second }
                    assertEquals(second, changed.await()?.pane?.id)
                    proceed.complete(Unit)
                    until("settlement behind pane change") { queued.isCompleted }
                    assertFalse(task.isCompleted)
                    release.complete(Unit)
                    until("batch completed") { task.isCompleted }
                    val receipt = task.await()
                    assertFalse(receipt.inserted)
                    // A stray paste has no newline. Each probe also checks the prefix of its line.
                    exec("tmux send-keys -t $first END-1 Enter C-d; tmux send-keys -t $second END-2 Enter C-d")
                    until("both readers closed") {
                        exec("test -f $tag.done1 && test -f $tag.done2 && echo done || echo waiting").trim() == "done"
                    }
                    assertEquals("END-1\n", exec("cat $tag.1"))
                    assertEquals("END-2\n", exec("cat $tag.2"))
                    exec("rm -- ${receipt.paths.single()}")

                    // With no intervening change the writer inserts once without pressing return.
                    val current = screen.context().copy(visible = true)
                    assertTrue(terminal.dispatch { it.changeContext(current, 0u) })
                    val same = async(Dispatchers.IO) {
                        uploadAttachments(app, route, 0, root,
                            listOf(AttachSource(file.path, "$tag.txt", "text/plain", "file")), current,
                            barrier = { AttachmentBarrier(checkNotNull(terminal.barrier())) { true } }) {}
                    }
                    until("unchanged batch") { same.isCompleted }
                    val inserted = same.await()
                    assertTrue(inserted.inserted)
                    terminal.write("END-OK\r\u0004")
                    until("inserted line complete") {
                        exec("test -f $tag.end2 && echo done || echo waiting").trim() == "done"
                    }
                    assertEquals("${inserted.paths.single()} END-OK\n", exec("cat $tag.next2"))
                    exec("rm -- ${inserted.paths.single()}")
                } finally {
                    release.complete(Unit)
                    proceed.complete(Unit)
                    ts.tmux.visibility(visit, false)
                    sessions.close(ts.id)
                    exec("tmux kill-session -t $tag 2>/dev/null || true; rm -f -- $tag.1 $tag.2 $tag.done1 $tag.done2 $tag.next1 $tag.next2 $tag.end1 $tag.end2")
                }
            }
        } finally {
            release.complete(Unit)
            proceed.complete(Unit)
            file.delete()
            sessions.sessions.value.forEach { sessions.close(it.id) }
            app.kernelHost.fileRequests = original
            HostKeyPrompt.autoTrust = trust
        }
    }
}
