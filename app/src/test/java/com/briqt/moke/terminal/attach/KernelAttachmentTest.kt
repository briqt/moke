package com.briqt.moke.terminal.attach

import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import com.briqt.moke.MokeApplication
import com.briqt.moke.core.uniffi.AttachSource
import com.briqt.moke.core.uniffi.HostAnswer
import com.briqt.moke.core.uniffi.HostRequest
import com.briqt.moke.core.uniffi.HostWork
import com.briqt.moke.core.uniffi.UniffiLib
import com.briqt.moke.core.uniffi.uniffiCallbackInterfaceSshHooks
import com.briqt.moke.terminal.KernelTerminal
import com.briqt.moke.terminal.KernelScreen
import com.briqt.moke.terminal.TmuxPresence
import com.briqt.moke.terminal.SshConnector
import com.briqt.moke.terminal.execTmuxChannel
import com.briqt.moke.data.Host
import com.briqt.moke.data.Route
import com.briqt.moke.data.summary
import com.briqt.moke.terminal.FileRequests
import com.briqt.moke.terminal.HostKeyPrompt
import com.briqt.moke.terminal.sftp.KernelFiles
import com.briqt.moke.terminal.sftp.RemoteFileContent
import com.briqt.moke.ui.PreviewTestStorage
import com.briqt.moke.ui.finishTerminalApplication
import com.sun.jna.NativeLibrary
import java.io.File
import java.util.UUID
import kotlinx.coroutines.*
import org.junit.After
import org.junit.Assert.*
import org.junit.Assume.assumeNotNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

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
    private class Source(val file: File, val beforeOpen: suspend () -> Unit = {}) : FileRequests {
        override suspend fun answer(source: ULong, resource: ULong, job: HostWork, hand: (AutoCloseable) -> Unit): HostAnswer {
            val request = job.request as HostRequest.FileOpen
            check(request.uri == file.path)
            beforeOpen()
            val lib = NativeLibrary.getProcess()
            val fd = lib.getFunction("open").invokeInt(arrayOf<Any>(file.path, 0))
            check(fd >= 0)
            hand(AutoCloseable { lib.getFunction("close").invokeInt(arrayOf(fd)) })
            return HostAnswer.File(resource, fd, file.path, 0u, true, true, false, null, null)
        }
    }

    @Test(timeout = 90_000)
    fun attachmentBatchUploadsThroughTheKernel(): Unit = runBlocking {
        val host = host()
        assertTrue(app.kernelStores.updateHosts { listOf(host) })
        val old = app.kernelHost.fileRequests
        val trust = HostKeyPrompt.autoTrust
        val file = File.createTempFile("source", ".txt", app.cacheDir)
        try {
            file.writeText("one batch")
            app.kernelHost.fileRequests = Source(file)
            HostKeyPrompt.autoTrust = true
            val route = Route.Ok(host.summary(), null, null)
            val source = AttachSource(file.path, "${UUID.randomUUID()}.txt", "text/plain", "file")
            withTimeout(30_000) {
                val pending = async(Dispatchers.IO) { uploadAttachments(app, route, 0, null, listOf(source, source)) {} }
                until("upload") { pending.isCompleted }
                val result = pending.await()
                assertFalse(result.inserted)
                assertEquals(2, result.paths.distinct().size)
                KernelFiles(host.summary(), null, app).use { reader ->
                    for (path in result.paths) {
                        assertTrue(path.startsWith(result.directory + "/"))
                        val content = reader.inspectAndRead(path) as RemoteFileContent.Text
                        assertEquals("one batch", content.decoded.text)
                        reader.deleteEntry(path, isDir = false, isLink = false)
                    }
                }
            }
        } finally {
            file.delete()
            HostKeyPrompt.autoTrust = trust
            app.kernelHost.fileRequests = old
        }
    }

    private suspend fun until(label: String, ready: () -> Boolean) {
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
        assertTrue(app.kernelStores.updateHosts { listOf(host) })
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
            val access = app.connectionAccess
            uniffiCallbackInterfaceSshHooks.register(UniffiLib)
            val connecting = async(Dispatchers.IO) { SshConnector(app, access).connect(access.bind(route)) }
            until("observer") { connecting.isCompleted }
            val observer = connecting.await()
            observer.use {
                fun exec(command: String) = checkNotNull(execTmuxChannel(observer.exec, command)) { command }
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
                    val probe = "END-OK\r\u0004".toByteArray()
                    terminal.write(probe, 0, probe.size)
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
