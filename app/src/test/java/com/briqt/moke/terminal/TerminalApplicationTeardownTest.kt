package com.briqt.moke.terminal

import androidx.test.core.app.ApplicationProvider
import com.briqt.moke.MokeApplication
import com.briqt.moke.core.uniffi.Admission
import com.briqt.moke.core.uniffi.Decision
import com.briqt.moke.core.uniffi.EffectiveTarget
import com.briqt.moke.core.uniffi.Kernel
import com.briqt.moke.core.uniffi.Notice
import com.briqt.moke.core.uniffi.OperationId
import com.briqt.moke.core.uniffi.PlatformReply
import com.briqt.moke.core.uniffi.ReplyKind
import com.briqt.moke.core.uniffi.TmuxAction
import com.briqt.moke.core.uniffi.TmuxDelivery
import com.briqt.moke.core.uniffi.TmuxInput
import com.briqt.moke.core.uniffi.TmuxIntent as CoreTmuxIntent
import com.briqt.moke.core.uniffi.TmuxRegistration
import com.briqt.moke.core.uniffi.TmuxResource
import com.briqt.moke.core.uniffi.TmuxScope as CoreScope
import com.briqt.moke.core.uniffi.applicationKernel
import com.briqt.moke.core.uniffi.openFilePage
import com.briqt.moke.data.Host
import com.briqt.moke.data.Route
import com.briqt.moke.data.routeSpec
import com.briqt.moke.data.summary
import com.briqt.moke.ui.PreviewTestStorage
import com.briqt.moke.ui.finishTerminalApplication
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = MokeApplication::class, shadows = [PreviewTestStorage::class])
class TerminalApplicationTeardownTest {
    @Test(timeout = 30_000)
    fun drainsPendingMainThreadReleaseDuringShutdown(): Unit = runBlocking {
        val app = ApplicationProvider.getApplicationContext<MokeApplication>()
        val tmux = app.sessions.tmux
        val key = CoreScope("target", "conn-release", 0)
        val reg = TmuxRegistration(key, "host", "net-release", CoreTmuxIntent.None, null, 0uL, false, false, false)
        try {
            withTimeout(5_000) {
                assertTrue(tmux.fact(TmuxInput.Register(reg)).accepted)
                // The driver emits Release, but the host has no matching session to dispose.
                assertTrue(tmux.fact(TmuxInput.NetworkInvalidated("net-release", 1)).accepted)
            }
        } finally {
            finishTerminalApplication(advanceMain = false)
        }

        TmuxUiFixture(TmuxScope("target", "after-release")).use { terminal ->
            terminal.refresh { attachedFrame(it) }
        }
    }

    @Test(timeout = 30_000)
    fun unacknowledgedDeliveryKeepsHostBusy(): Unit = runBlocking {
        val app = ApplicationProvider.getApplicationContext<MokeApplication>()
        val host = app.kernelHost
        val tmux = app.sessions.tmux
        val key = CoreScope("target", "conn-batch", 0)
        val reg = TmuxRegistration(key, "host", "net-batch", CoreTmuxIntent.None, null, 0uL, false, false, false)
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        try {
            withTimeout(5_000) {
                assertTrue(tmux.fact(TmuxInput.Register(reg)).accepted)
                host.multiplexer = object : KernelHost.TmuxDeliveries by tmux {
                    override suspend fun deliver(kernel: Kernel, packet: TmuxDelivery) {
                        if (packet.resources.any { it is TmuxResource.Release }) {
                            entered.complete(Unit)
                            withTimeout(10_000) { release.await() }
                        }
                        tmux.deliver(kernel, packet)
                    }
                }
                assertTrue(host.start().tmuxFact(TmuxInput.NetworkInvalidated("net-batch", 1)).accepted)
                entered.await()
                assertFalse(host.idle)
                assertTrue(tmux.busy)
            }
        } finally {
            release.complete(Unit)
            host.multiplexer = tmux
            finishTerminalApplication()
        }
    }

    @Test(timeout = 30_000)
    fun failedTeardownStopsReaderAndIsolatesLaterKernelUsers(): Unit = runBlocking {
        val app = ApplicationProvider.getApplicationContext<MokeApplication>()
        val tmux = app.sessions.tmux
        val key = CoreScope("target", "conn-high", 0)
        val reg = TmuxRegistration(key, "host", "net-high", CoreTmuxIntent.None, null, 0uL, false, false, false)
        assertTrue(tmux.fact(TmuxInput.Register(reg)).accepted)
        assertTrue(tmux.fact(TmuxInput.Eof(key)).accepted)
        // Advance the shared multiplexer's high-water serial above TmuxUiFixture's starting serial (1).
        tmux.request(key, TmuxAction.Refresh)
        assertTrue(tmux.fact(TmuxInput.Close(key)).accepted)

        // Queue a Release delivery and keep an admitted file owner so normal shutdown times out.
        val releaseKey = CoreScope("target", "conn-pending-release", 0)
        val releaseReg = TmuxRegistration(
            releaseKey, "host", "net-pending", CoreTmuxIntent.None, null, 0uL, false, false, false,
        )
        assertTrue(tmux.fact(TmuxInput.Register(releaseReg)).accepted)
        assertTrue(tmux.fact(TmuxInput.NetworkInvalidated("net-pending", 1)).accepted)

        val host = Host().summary()
        val access = app.connectionAccess
        val owner = HostAttempt(app, access, access.bind(Route.Ok(host, null, null))) {}
        val (root, page) = app.kernelHost.submitOwned(owner) { _, id ->
            id to openFilePage(id, EffectiveTarget(host.routeSpec(), null, null), 0u)
        }
        try {
            val failure = runCatching { finishTerminalApplication(timeoutMs = 300L) }.exceptionOrNull()
            assertTrue("expected TimeoutCancellationException, got $failure", failure is TimeoutCancellationException)
            assertTrue(failure!!.suppressed.isEmpty())
            val scope = checkNotNull(app.kernelHost.scope.coroutineContext[Job])
            assertTrue(scope.isCancelled && scope.isCompleted)

            // Verify a direct control consumer receives its own request without a leaked reader competing.
            withTimeout(5_000) {
                applicationKernel().use { kernel ->
                    val probe = OperationId(kernel.instance(), root.serial + 1uL)
                    assertEquals(Admission.ACCEPTED, kernel.submit(probe, ReplyKind.PERMISSION, 1uL, 60_000uL))
                    val first = kernel.nextControl()
                    val request = first.items.filterIsInstance<Notice.Request>().singleOrNull { it.id.owner == probe }
                    assertNotNull("leaked reader or stale batch intercepted probe: $first", request)
                    assertEquals(Decision.ACCEPTED, kernel.reply(request!!.id, PlatformReply.Permission(true)))
                    assertTrue(kernel.ack(first.instance, first.sequence))
                    val terminal = kernel.nextControl()
                    assertTrue(terminal.items.any { it is Notice.Terminal && it.op == probe })
                    assertTrue(kernel.ack(terminal.instance, terminal.sequence))
                    assertTrue(kernel.dispose(probe))
                }
            }

            // Verify the shared multiplexer was reset so a fresh fixture starting at serial 1 is accepted.
            TmuxUiFixture(TmuxScope("target", "after-failed-teardown")).use { terminal ->
                terminal.refresh { attachedFrame(it) }
            }
        } finally {
            page.close()
            withTimeout(5_000) {
                applicationKernel().use { kernel ->
                    if (kernel.filesLookup(root) != null) {
                        kernel.filesCancel(root)
                        kernel.filesDrain(root)
                    }
                }
            }
        }
    }
}
