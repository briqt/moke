package com.briqt.moke.terminal

import androidx.test.core.app.ApplicationProvider
import com.briqt.moke.MokeApplication
import com.briqt.moke.core.uniffi.Kernel
import com.briqt.moke.core.uniffi.TmuxDelivery
import com.briqt.moke.core.uniffi.TmuxInput
import com.briqt.moke.core.uniffi.TmuxIntent as CoreTmuxIntent
import com.briqt.moke.core.uniffi.TmuxRegistration
import com.briqt.moke.core.uniffi.TmuxResource
import com.briqt.moke.core.uniffi.TmuxScope as CoreScope
import com.briqt.moke.kernel.KERNEL_FAILURE
import com.briqt.moke.kernel.KernelApplicationGuard
import com.briqt.moke.kernel.checkSharedKernel
import com.briqt.moke.ui.PreviewTestStorage
import com.briqt.moke.ui.finishKernelHost
import com.briqt.moke.ui.finishTerminalApplication
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadows.ShadowApplication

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

    @Test(timeout = 10_000)
    @Config(shadows = [NoStartup::class])
    fun failedTeardownBlocksLaterKernelUsers() {
        val app = ApplicationProvider.getApplicationContext<MokeApplication>()
        val host = app.kernelHost
        // Keep the host busy without opening the native store or starting a reader.
        host.multiplexer = object : KernelHost.TmuxDeliveries by app.sessions.tmux {
            override val busy = true
        }
        val origin = "TerminalApplicationTeardownTest#failedTeardownBlocksLaterKernelUsers"
        try {
            val failure = runCatching { finishTerminalApplication(timeoutMs = 300L) }.exceptionOrNull()
            assertTrue("expected timeout, got $failure", failure is TimeoutCancellationException)
            assertTrue(host.scope.coroutineContext[Job]!!.isCancelled)

            val rejected = runCatching {
                TmuxUiFixture(TmuxScope("target", "after-failed-teardown")).use { }
            }.exceptionOrNull()
            assertTrue("expected immediate rejection, got $rejected", rejected is IllegalStateException)
            val reason = checkNotNull(System.getProperty(KERNEL_FAILURE))
            assertTrue(reason, origin in reason && failure.toString() in reason)
            assertEquals(reason, rejected!!.message)
        } finally {
            System.clearProperty(KERNEL_FAILURE)
        }
    }

    @Test(timeout = 10_000)
    @Config(shadows = [NoStartup::class])
    fun failedDirectHostTeardownBlocksLaterApplicationUsers() {
        val app = ApplicationProvider.getApplicationContext<MokeApplication>()
        val host = app.kernelHost
        // Fail shutdown before opening the native store or starting a reader.
        host.stopTransfers = { error("transfer teardown failed") }
        val origin = "TerminalApplicationTeardownTest#failedDirectHostTeardownBlocksLaterApplicationUsers"
        try {
            val failure = runCatching { runBlocking { finishKernelHost(host) } }.exceptionOrNull()
            assertTrue("expected shutdown failure, got $failure", failure is IllegalStateException)
            assertTrue(host.scope.coroutineContext[Job]!!.isCancelled)

            val reason = checkNotNull(System.getProperty(KERNEL_FAILURE))
            assertTrue(reason, origin in reason && failure.toString() in reason)
            val appRejected = runCatching { KernelApplicationGuard().onSetupApplicationState() }.exceptionOrNull()
            assertTrue("expected application guard rejection, got $appRejected", appRejected is IllegalStateException)
            assertEquals(reason, appRejected!!.message)
            val directRejected = runCatching { checkSharedKernel() }.exceptionOrNull()
            assertTrue("expected direct kernel rejection, got $directRejected", directRejected is IllegalStateException)
            assertEquals(reason, directRejected!!.message)
        } finally {
            host.stopTransfers = null
            System.clearProperty(KERNEL_FAILURE)
        }
    }

    @Test(timeout = 10_000)
    @Config(shadows = [NoStartup::class])
    fun suspendingDirectHostTeardownHonorsCallerCancellation(): Unit = runBlocking {
        val app = ApplicationProvider.getApplicationContext<MokeApplication>()
        val host = app.kernelHost
        val entered = CompletableDeferred<Unit>()
        val block = CompletableDeferred<Unit>()
        host.stopTransfers = {
            entered.complete(Unit)
            block.await()
        }
        try {
            val failure = CompletableDeferred<Throwable?>()
            val job = launch(Dispatchers.Default) {
                failure.complete(runCatching { finishKernelHost(host) }.exceptionOrNull())
            }
            withTimeout(2_000) { entered.await() }
            job.cancel(CancellationException("outer budget expired"))
            withTimeout(1_000) { job.join() }
            val thrown = withTimeout(1_000) { failure.await() }
            assertTrue("expected cancellation, got $thrown", thrown is CancellationException)
            assertTrue(host.scope.coroutineContext[Job]!!.isCancelled)
            val reason = checkNotNull(System.getProperty(KERNEL_FAILURE))
            assertTrue(reason, "outer budget expired" in reason)
        } finally {
            block.complete(Unit)
            host.stopTransfers = null
            System.clearProperty(KERNEL_FAILURE)
        }
    }

    @Test(timeout = 10_000)
    @Config(shadows = [NoStartup::class])
    fun storeEpochAfterRunsFallbackOnlyBeforeShutdownFailureIsMarked() {
        val app = ApplicationProvider.getApplicationContext<MokeApplication>()
        val host = app.kernelHost
        var calls = 0
        var fail = false
        host.stopTransfers = {
            calls++
            if (fail) error("transfer teardown failed")
        }
        val epochTest = com.briqt.moke.data.kernel.StoreEpochTest()
        try {
            epochTest.finishApplication()
            assertEquals(1, calls)

            fail = true
            val first = runCatching { runBlocking { finishKernelHost(host) } }.exceptionOrNull()
            assertTrue("expected shutdown failure, got $first", first is IllegalStateException)
            assertEquals(2, calls)

            epochTest.finishApplication()
            assertEquals(2, calls)
        } finally {
            host.stopTransfers = null
            System.clearProperty(KERNEL_FAILURE)
        }
    }

    @Implements(MokeApplication::class, isInAndroidSdk = false)
    class NoStartup : ShadowApplication() {
        @Implementation fun onCreate() {}
    }
}
