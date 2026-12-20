package com.briqt.moke.terminal

import com.briqt.moke.data.StoreResult.Saved
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import com.briqt.moke.MokeApplication
import com.briqt.moke.core.uniffi.Block
import com.briqt.moke.data.Host
import com.briqt.moke.data.SessionPersistence
import com.briqt.moke.data.TmuxTargetStamp
import com.briqt.moke.data.kernel.records
import com.briqt.moke.data.summary
import com.briqt.moke.ui.PreviewTestStorage
import com.briqt.moke.ui.finishTerminalApplication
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

    @Test(timeout = 90_000)
    fun createAfterEofAndOperateOnTheNewAttachment(): Unit = runBlocking {
        val server = System.getenv("MOKE_SSH_IT")
        assumeNotNull(server)
        val app = ApplicationProvider.getApplicationContext<MokeApplication>()
        val sessions = app.sessions
        val host = Host(persistence = SessionPersistence.TMUX, host = server!!.substringBeforeLast(':'), port = server.substringAfterLast(':').toInt(),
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
        } finally {
            sessions.sessions.value.forEach { sessions.close(it.id) }
            HostKeyPrompt.autoTrust = old
        }
    }
}
