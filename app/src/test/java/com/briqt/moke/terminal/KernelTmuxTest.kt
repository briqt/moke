package com.briqt.moke.terminal

import com.briqt.moke.data.StoreResult.Saved
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import com.briqt.moke.MokeApplication
import com.briqt.moke.R
import com.briqt.moke.core.uniffi.Block
import com.briqt.moke.data.Host
import com.briqt.moke.data.SessionPersistence
import com.briqt.moke.data.TmuxTargetStamp
import com.briqt.moke.data.kernel.records
import com.briqt.moke.data.summary
import com.briqt.moke.localized
import com.briqt.moke.ui.PreviewTestStorage
import com.briqt.moke.ui.finishTerminalApplication
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.Collections
import kotlin.concurrent.thread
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
class KernelTmuxTest {
    @After fun finishApplication() = finishTerminalApplication(timeoutMs = 20_000L)

    /** Stands for the name of a host: connections go on to wherever it [leads]. */
    private class Name(@Volatile var leads: String) : AutoCloseable {
        private val listener = ServerSocket(0, 50, InetAddress.getLoopbackAddress())
        private val open = Collections.synchronizedList(mutableListOf<Socket>())
        val port: Int get() = listener.localPort

        init {
            thread(isDaemon = true) {
                while (true) {
                    val near = try { listener.accept() } catch (_: IOException) { return@thread }
                    val far = Socket(leads.substringBeforeLast(':'), leads.substringAfterLast(':').toInt())
                    open += listOf(near, far)
                    for ((from, to) in listOf(near to far, far to near)) thread(isDaemon = true) {
                        try { from.getInputStream().copyTo(to.getOutputStream()) } catch (_: IOException) {}
                        near.close()
                        far.close()
                    }
                }
            }
        }

        override fun close() {
            listener.close()
            synchronized(open) { open.forEach { it.close() } }
        }
    }

    @Test(timeout = 90_000)
    fun createAfterEofAndOperateOnTheNewAttachment(): Unit = runBlocking {
        val servers = listOf("MOKE_SSH_IT", "MOKE_SSH_IT_JUMP").map { System.getenv(it) }
        assumeNotNull(*servers.toTypedArray())
        val route = Name(servers[0]!!)
        val app = ApplicationProvider.getApplicationContext<MokeApplication>()
        val sessions = app.sessions
        val host = Host(persistence = SessionPersistence.TMUX, host = "127.0.0.1", port = route.port,
            username = checkNotNull(System.getenv("MOKE_SSH_IT_USER")), password = checkNotNull(System.getenv("MOKE_SSH_IT_PASS")))
        val other = Host(persistence = SessionPersistence.TMUX)
        assertTrue(app.kernelStores.putHost(other, false) is Saved)
        assertTrue(app.kernelStores.putHost(host, false) is Saved)
        val old = HostKeyPrompt.autoTrust
        HostKeyPrompt.autoTrust = true
        val name = "test-" + System.nanoTime()
        suspend fun until(label: String, check: () -> Boolean) {
            val limit = System.nanoTime() + 20_000_000_000L
            while (!check()) {
                check(System.nanoTime() < limit) { label }
                HostKeyPrompt.pending.value?.let { HostKeyPrompt.resolve(it.id, true) }
                shadowOf(Looper.getMainLooper()).idle()
                yield()
            }
        }
        suspend fun <T> action(label: String, body: suspend () -> T): T {
            val job = async(Dispatchers.Default) { body() }
            try {
                until(label) { job.isCompleted }
                return job.await()
            } finally {
                if (!job.isCompleted) {
                    job.cancel()
                    withContext(NonCancellable) {
                        withTimeoutOrNull(5_000) {
                            while (!job.isCompleted) {
                                shadowOf(Looper.getMainLooper()).idle()
                                yield()
                            }
                        }
                    }
                }
            }
        }
        try {
            suspend fun remembered(expected: String) = action("remembered") {
                val stamp = TmuxTargetStamp.of(host.summary(), null, null)
                withTimeout(15_000) {
                    while (true) {
                        val block = app.kernelStores.view(Block.HOSTS, wait = true)?.blocks?.single()
                        val rows = block?.records(Host::fromJson)
                        val saved = rows?.singleOrNull { it.id == host.id }
                        if (saved?.tmuxSessionName == expected && saved.tmuxTargetStamp == stamp) {
                            assertEquals(other, rows.single { it.id == other.id })
                            break
                        }
                        yield()
                    }
                }
            }
            val source = sessions.open(host.summary(), rememberEpoch = sessions.nextTmuxChoice(host.id), startupCommand = "exit 0", networkEpoch = 0, ephemeral = true)
            source.session.updateSize(80, 24, 8, 16)
            until("source ended") { !source.alive.value && source.tmuxState.value.presence is TmuxPresence.Ended }
            val id = action("create") { sessions.tmux.create(source, name) }
            val attached = checkNotNull(id?.let(sessions::get)) { "Missing destination: " + source.tmuxState.value.message }
            assertEquals(2, sessions.sessions.value.size)
            // Opening the shell can precede the remote client's attachment.
            // Keep the same observation lease as a visible terminal.
            val visit = Any()
            attached.tmux.visibility(visit, true)
            try {
                attached.session.updateSize(80, 24, 8, 16)
                until("attachment") { attached.tmuxState.value.currentBinding?.session?.name == name }
            } finally {
                attached.tmux.visibility(visit, false)
            }
            remembered(name)
            fun selected(label: String): TmuxSelection {
                val state = attached.tmuxState.value
                return checkNotNull(state.selectionFor(state.sessions.single { it.name == label }))
            }
            assertEquals(id, action("reuse") { sessions.tmux.select(attached, selected(name), false) })
            assertTrue(action("rename") { sessions.tmux.rename(attached, selected(name), name + "a") })
            remembered(name + "a")
            assertTrue(action("end") { sessions.tmux.endCurrent(attached, selected(name + "a")) })
            until("end acknowledged") { !attached.alive.value }

            // The address leads to another server now, and the host trusts that one and can log in there.
            // Neither the ended terminal nor one that is still there has anything created or opened on it.
            val live = sessions.open(host.summary(), startupCommand = "while read line; do :; done", networkEpoch = 0, observeTmux = true)
            live.session.updateSize(80, 24, 8, 16)
            val target = action("another session") { sessions.tmux.create(live, name + "b") }?.let(sessions::get)
            checkNotNull(target).session.updateSize(80, 24, 8, 16)
            action("listed") { while (live.tmux.refresh().sessions.none { it.name == name + "b" }) yield() }
            route.leads = servers[1]!!
            val record = KnownHosts.idOf("127.0.0.1", route.port)
            suspend fun forget() = assertEquals(KnownHosts.Commit.Written, action("cleared") {
                app.kernelStores.fingerprint(record, checkNotNull(app.knownHosts.stored(record)))
            })
            forget()
            val before = sessions.sessions.value.size
            assertNull(action("create elsewhere") { sessions.tmux.create(source, name + "c") })
            val refused = app.localized(R.string.session_other_server)
            assertEquals(refused, source.tmuxState.value.message)
            assertEquals(before, sessions.sessions.value.size)
            val choice = live.tmuxState.value.let { state -> state.selectionFor(state.sessions.single { it.name == name + "b" }) }
            val taken = action("take over elsewhere") { sessions.tmux.select(live, checkNotNull(choice), true) }?.let(sessions::get)
            checkNotNull(taken).session.updateSize(80, 24, 8, 16)
            until("refused") { !taken.alive.value }
            assertTrue(taken.connectFailed.value && !taken.dataReady.value)
            val screen = taken.session.emulator as KernelScreen
            screen.viewport(1, 0, 0f)
            until("reason") {
                screen.frame(1, 0, 0f)?.let { screen.displayed(it) }
                screen.visibleText(0).replace("\n", "").replace(" ", "").contains(refused.replace(" ", ""))
            }
            assertNull(app.knownHosts.stored(record))
            // One that the user opens from the host itself goes there like any other.
            val fresh = sessions.open(host.summary(), startupCommand = "while read line; do :; done", networkEpoch = 0)
            fresh.session.updateSize(80, 24, 8, 16)
            until("opened by the user") { fresh.dataReady.value }
            assertTrue(live.alive.value)
            route.leads = servers[0]!!
            forget()
            assertTrue(action("end the other") {
                val state = live.tmux.refresh()
                sessions.tmux.kill(live, checkNotNull(state.selectionFor(state.sessions.single { it.name == name + "b" })))
            })
        } finally {
            sessions.sessions.value.forEach { sessions.close(it.id) }
            HostKeyPrompt.autoTrust = old
            route.close()
        }
    }
}
