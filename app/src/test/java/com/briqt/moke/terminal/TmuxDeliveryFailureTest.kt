package com.briqt.moke.terminal

import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import com.briqt.moke.MokeApplication
import com.briqt.moke.core.uniffi.*
import com.briqt.moke.core.uniffi.TmuxIntent as CoreIntent
import com.briqt.moke.core.uniffi.TmuxPhase as CorePhase
import com.briqt.moke.core.uniffi.TmuxScope as CoreScope
import com.briqt.moke.data.Host
import com.briqt.moke.data.StoreResult.Saved
import com.briqt.moke.data.summary
import com.briqt.moke.ui.PreviewTestShell
import com.briqt.moke.ui.PreviewTestStorage
import com.briqt.moke.ui.finishTerminalApplication
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** A tmux update that cannot be shown is lost alone. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = MokeApplication::class, shadows = [PreviewTestStorage::class, PreviewTestShell::class])
class TmuxDeliveryFailureTest {
    private val app = ApplicationProvider.getApplicationContext<MokeApplication>()
    private val tmux get() = app.sessions.tmux
    @After fun finish() = finishTerminalApplication(timeoutMs = 20_000L)

    @Test(timeout = 30_000)
    fun theControlReaderOutlivesAFailedUpdate(): Unit = runBlocking {
        val key = CoreScope("target", "failing", 0)
        val failed = CompletableDeferred<Unit>()
        val shown = CompletableDeferred<Unit>()
        try {
            withTimeout(10_000) {
                // Any call starts the reader, which has nothing to hand over yet.
                tmux.fact(TmuxInput.Issue("host"))
                app.kernelHost.multiplexer = object : KernelHost.TmuxDeliveries by tmux {
                    override suspend fun deliver(kernel: Kernel, packet: TmuxDelivery) {
                        if (failed.complete(Unit)) error("injected failure")
                        tmux.deliver(kernel, packet)
                        shown.complete(Unit)
                    }
                }
                val registration = TmuxRegistration(key, "host", "net", CoreIntent.None, null, 0uL, true, true, false)
                val kernel = app.kernelHost.start()
                assertTrue(kernel.tmuxFact(TmuxInput.Register(registration)).accepted)
                kernel.tmuxFact(TmuxInput.Visibility(key, true, true, false))
                failed.await()
                // Answered only once every earlier batch was acknowledged, the failed one too.
                assertNotNull(kernel.tmuxSnapshot(key))
                assertTrue(kernel.tmuxFact(TmuxInput.NetworkInvalidated("net", 1)).accepted)
                shown.await()
            }
        } finally {
            app.kernelHost.multiplexer = tmux
        }
    }

    @Test(timeout = 30_000)
    fun oneFailedPartLeavesTheRestOfTheUpdate(): Unit = runBlocking {
        app.maintenance?.join()
        val host = Host(label = "Parts", host = "server.example", username = "u")
        assertTrue(app.kernelStores.putHost(host, false) is Saved)
        val ts = app.sessions.open(host.summary(), networkEpoch = 0)
        val key = ts.scopeKey.core()
        val kernel = app.kernelHost.start()
        // The kernel hears of it after it opened, and its route is looked up once more. From there on nobody else tells anything about it.
        checkNotNull((ts.transport as KernelTransport).registration).join()
        ts.tmux.tracker?.cancelAndJoin()
        val view = checkNotNull(withTimeout(10_000) { kernel.tmuxSnapshot(key) })
        fun update(phase: CorePhase, samples: List<ULong>, vararg resources: TmuxResource) =
            TmuxDelivery(0uL, listOf(view.copy(phase = phase)), samples, emptyList(), resources.toList())
        // Without its sample the first part of a view fails.
        tmux.deliver(kernel, update(CorePhase.ERROR, emptyList()))
        assertEquals(TmuxPhase.ERROR, ts.tmuxState.value.phase)
        // The next update starts at its beginning.
        tmux.deliver(kernel, update(CorePhase.CHECKING, listOf(0uL)))
        assertEquals(TmuxPhase.CHECKING, ts.tmuxState.value.phase)
        // To be cancelled is no failure. The last part waits for the main thread, which is this one.
        val offer = TmuxResource.Handoff(OperationId(kernel.instance(), 1uL), key, true, 80u, 24u)
        val finished = CompletableDeferred<Unit>()
        val waiting = launch(Dispatchers.Default) {
            tmux.deliver(kernel, update(CorePhase.READY, listOf(0uL), offer))
            finished.complete(Unit)
        }
        withTimeout(10_000) { ts.tmuxState.first { it.phase == TmuxPhase.READY } }
        waiting.cancel()
        while (!waiting.isCompleted) {
            shadowOf(Looper.getMainLooper()).idle()
            delay(10)
        }
        assertFalse(finished.isCompleted)
    }

    /** Whoever asked for something waits for the step, however the update went. */
    @Test(timeout = 30_000)
    fun aStepThatCannotStartIsAnswered(): Unit = runBlocking {
        val key = CoreScope("target", "stuck", 0)
        val ready = TmuxReady(null, false, null)
        val registration = TmuxRegistration(key, "host", "net", CoreIntent.None, ready, 0uL, true, false, false)
        assertTrue(tmux.fact(TmuxInput.Register(registration)).accepted)
        val scope = TmuxBackend::class.java.getDeclaredField("scope").apply { isAccessible = true }
        (scope.get(tmux) as CoroutineScope).cancel()
        withTimeout(10_000) { tmux.request(key, TmuxAction.Refresh) }
        assertTrue(tmux.fact(TmuxInput.Close(key)).accepted)
    }

    /** A temporary connection that cannot be handed over is given back, and what follows it is, too. */
    @Test(timeout = 30_000)
    fun aConnectionThatCannotBeHandedOverIsGivenBack(): Unit = runBlocking {
        app.maintenance?.join()
        val hosts = listOf("First", "Second").map { Host(label = it, host = "server.example", username = "u") }
        val opened = hosts.map { host ->
            assertTrue(app.kernelStores.putHost(host, false) is Saved)
            app.sessions.open(host.summary(), networkEpoch = 0)
        }
        val (first, second) = opened
        // The queue is empty once an answer comes back through it.
        for (ts in opened) {
            checkNotNull((ts.transport as KernelTransport).registration).join()
            ts.tmux.tracker?.cancelAndJoin()
        }
        tmux.reconnectIntent(first.scopeKey.core())
        val broken = object : Kernel(NoHandle) {
            override suspend fun tmuxStartTemp(id: OperationId, scope: CoreScope): Boolean = error("injected failure")
        }
        val offer = TmuxResource.Handoff(OperationId(1uL, 1uL), first.scopeKey.core(), true, 80u, 24u)
        val release = TmuxResource.Release(second.scopeKey.core())
        // What the kernel answers meanwhile is delivered after it, as there is one reader for all of it.
        val delivery = CompletableDeferred<Unit>()
        app.kernelHost.multiplexer = object : KernelHost.TmuxDeliveries by tmux {
            override suspend fun deliver(kernel: Kernel, packet: TmuxDelivery) {
                app.kernelHost.multiplexer = tmux
                tmux.deliver(broken, TmuxDelivery(0uL, emptyList(), emptyList(), emptyList(), listOf(offer, release)))
                tmux.deliver(kernel, packet)
                delivery.complete(Unit)
            }
        }
        val next = first.scopeKey.core().let { TmuxInput.RouteChanged(it, it.targetStamp, it.networkEpoch) }
        assertTrue(app.kernelHost.start().tmuxFact(next).accepted)
        withTimeout(10_000) {
            // The kernel hears that the connection is over, and ends what it had it for.
            while (!delivery.isCompleted || first.tmuxState.value.presence !is TmuxPresence.Ended) {
                shadowOf(Looper.getMainLooper()).idle()
                delay(10)
            }
        }
        assertEquals(listOf(first), app.sessions.sessions.value)
        // The kernel had not asked for that, and still knows it.
        assertTrue(tmux.fact(TmuxInput.Close(second.scopeKey.core())).accepted)
    }
}
