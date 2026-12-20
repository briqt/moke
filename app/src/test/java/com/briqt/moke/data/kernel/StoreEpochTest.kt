package com.briqt.moke.data.kernel

import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import com.briqt.moke.MokeApplication
import com.briqt.moke.core.uniffi.*
import com.briqt.moke.data.Host
import com.briqt.moke.data.NetworkEntry
import com.briqt.moke.data.Route
import com.briqt.moke.data.routeSpec
import com.briqt.moke.terminal.HostAttempt
import com.briqt.moke.data.summary
import com.briqt.moke.kernel.kernelUnavailable
import com.briqt.moke.ui.finishKernelHost
import com.briqt.moke.ui.finishTerminalApplication
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.withLock
import org.junit.After
import org.junit.Before
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = MokeApplication::class)
class StoreEpochTest {
    // Serialize the first native call with startup maintenance, which also initializes the bindings.
    @Before fun openKernel(): Unit = runBlocking {
        val app = ApplicationProvider.getApplicationContext<MokeApplication>()
        withTimeout(5_000) { app.maintenance?.join(); app.storeMutex.withLock { app.kernelHost.start() } }
    }

    @After fun finishApplication() {
        if (!kernelUnavailable()) finishTerminalApplication()
    }

    @Test(timeout = 20_000) fun retiringTheObserverStillUpdatesTheMirror(): Unit = runBlocking {
        val app = ApplicationProvider.getApplicationContext<MokeApplication>()
        val bridge = app.kernelHost
        val sessions = app.sessions
        try {
            withTimeout(10_000) {
                bridge.admission { kernel, id ->
                    val root = bridge.storeRoot
                    assertEquals(Admission.ACCEPTED, kernel.storeSubmit(root, id, StoreEdit.EpochAdvance("n")))
                    kernel.storeRetire(root, id)
                }
                while (sessions.networkEpoch("n") == 0L) yield()
                assertTrue(sessions.invalidateTmuxNetwork("n"))
                sessions.applyNetworkEpoch(bridge.storeRoot, "n", 1)
                assertEquals(2L, sessions.networkEpoch("n"))
                assertEquals(2uL, app.kernelStores.view()?.epochs?.get("n"))
                assertEquals(1L, sessions.nextTmuxChoice("host"))
                val first = bridge.storeRoot
                finishKernelHost(bridge)
                bridge.start()
                assertTrue(first != bridge.storeRoot)
                assertEquals(0L, sessions.networkEpoch("n"))
                assertFalse(sessions.applyNetworkEpoch(first, "n", 3))
                assertEquals(0L, sessions.networkEpoch("n"))
                assertTrue(sessions.invalidateTmuxNetwork("n"))
                assertFalse(sessions.applyNetworkEpoch(first, "n", 4))
                assertEquals(1L, sessions.networkEpoch("n"))
                assertEquals(1uL, app.kernelStores.view()?.epochs?.get("n"))
                assertEquals(1L, sessions.nextTmuxChoice("host"))
            }
        } finally {
            finishTerminalApplication()
        }
    }

    @Test(timeout = 15_000) fun teardownResumesAfterTheStoreWasUnbound(): Unit = runBlocking {
        val app = ApplicationProvider.getApplicationContext<MokeApplication>()
        val bridge = app.kernelHost
        val host = Host().summary()
        val access = app.connectionAccess
        val owner = HostAttempt(app, access, access.bind(Route.Ok(host, null, null))) {}
        withTimeout(10_000) {
            val kernel = bridge.start()
            val (root, page) = bridge.submitOwned(owner) { _, id ->
                id to openFilePage(id, EffectiveTarget(host.routeSpec(), null, null), 0u, bridge.storeRoot)
            }
            try {
                assertTrue(runCatching { bridge.finishApplication() }.exceptionOrNull() is IllegalStateException)
                assertTrue(runCatching { bridge.start() }.isFailure)
                assertTrue(runCatching { bridge.admission { _, _ -> Unit } }.isFailure)
                bridge.closeOwned(root, owner)
                assertTrue(bridge.idle)
            } finally {
                page.close()
                if (!bridge.idle) {
                    kernel.filesCancel(root)
                    kernel.filesDrain(root)
                    bridge.forget(root)
                }
                finishKernelHost(bridge)
            }
            bridge.start()
            bridge.closeOwned(root, owner)
            finishKernelHost(bridge)
        }
    }

    @Test(timeout = 20_000) fun delayedInvalidationCannotReachTheNextHub(): Unit = runBlocking {
        val app = ApplicationProvider.getApplicationContext<MokeApplication>()
        val bridge = app.kernelHost
        val sessions = app.sessions
        val tmux = sessions.tmux
        val mirrored = CompletableDeferred<Unit>()
        val release = CountDownLatch(1)
        withTimeout(12_000) {
            sessions.nextTmuxChoice("host")
            val root = bridge.storeRoot
            val receipt = async(Dispatchers.Default) {
                sessions.applyNetworkEpoch(root, "n", 2) { source, network, epoch ->
                    mirrored.complete(Unit)
                    check(release.await(8, TimeUnit.SECONDS))
                    tmux.invalidateNetwork(source, network, epoch)
                }
            }
            try {
                mirrored.await()
                assertEquals(2L, sessions.networkEpoch("n"))
                assertTrue(sessions.applyNetworkEpoch(root, "n", 2))
                finishKernelHost(bridge)
                bridge.start()
                val link = sessions.open(Host().summary(), networkEpoch = sessions.networkEpoch("n"), network = NetworkEntry(id = "n").summary(),
                    ephemeral = true, observeTmux = true, suppressLogin = true, temporaryObserver = true)
                try {
                    tmux.beforePublish(link)
                    val key = link.tmux.key
                    assertEquals(0L, key.networkEpoch)
                    assertTrue(tmux.fact(TmuxInput.Ready(key, TmuxReady(null, false, null))).accepted)
                    release.countDown()
                    assertTrue(receipt.await())
                    // A later fact passes the same ingress queue as the invalidation.
                    sessions.nextTmuxChoice("host")
                    assertFalse(checkNotNull(tmux.snapshot(key)).targetChanged)
                    assertTrue(sessions.applyNetworkEpoch(bridge.storeRoot, "n", 1))
                    sessions.nextTmuxChoice("host")
                    // A changed target publishes a new pane sample on the main looper
                    // before the control reader acknowledges the snapshot.
                    val changed = async { tmux.snapshot(key) }
                    while (!changed.isCompleted) {
                        shadowOf(Looper.getMainLooper()).idle()
                        yield()
                    }
                    assertTrue(checkNotNull(changed.await()).targetChanged)
                } finally {
                    sessions.dispose(link, notifyBackend = true)
                }
            } finally {
                release.countDown()
                // The target change can still be publishing a pane sample on the main looper.
                finishTerminalApplication()
            }
        }
    }

    @Test(timeout = 20_000) fun admittedWaiterCanRetireDuringShutdown(): Unit = runBlocking {
        val app = ApplicationProvider.getApplicationContext<MokeApplication>()
        val bridge = app.kernelHost
        val tmux = app.sessions.tmux
        val key = TmuxScope("target", "connection", 0)
        val delivered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        withTimeout(12_000) {
            val reg = TmuxRegistration(key, "host", "n", TmuxIntent.None, null, 0uL, false, false, false)
            assertTrue(tmux.fact(TmuxInput.Register(reg)).accepted)
            assertTrue(tmux.fact(TmuxInput.Eof(key)).accepted)
            val root = bridge.storeRoot
            var pending: Pair<Kernel, OperationId>? = null
            var closed = false
            try {
                coroutineScope {
                    val waiter = async {
                        tmux.withRequest(key, TmuxAction.Refresh, false) { kernel, id ->
                            pending = kernel to id
                            val value = kernel.tmuxResult(id)
                            check(value is TmuxOutcome.Refreshed)
                            delivered.complete(Unit)
                            release.await()
                            value
                        }
                    }
                    try {
                        delivered.await()
                        closed = tmux.fact(TmuxInput.Close(key)).accepted
                        assertTrue(closed)
                        // Close can return before the reader acknowledges the last delivery.
                        while (!bridge.idle) yield()
                        assertTrue(runCatching { bridge.finishApplication() }.exceptionOrNull() is IllegalStateException)
                        assertTrue(runCatching { bridge.start() }.isFailure)
                    } finally {
                        release.complete(Unit)
                    }
                    assertTrue(waiter.await() is TmuxOutcome.Refreshed)
                }
                finishKernelHost(bridge)
                pending = null
                assertEquals(1L, app.sessions.nextTmuxChoice("host"))
                assertTrue(root != bridge.storeRoot)
            } finally {
                // Keep a failed assertion from stranding a waiter on the shared kernel.
                withContext(NonCancellable) {
                    withTimeout(5_000) {
                        if (!closed) tmux.fact(TmuxInput.Close(key))
                        pending?.let { (kernel, id) -> kernel.tmuxRetire(id, false) }
                        finishKernelHost(bridge)
                    }
                }
            }
        }
    }

    @Test(timeout = 20_000) fun staleStoreReceiptReturnsCancelledAfterRebind(): Unit = runBlocking {
        val app = ApplicationProvider.getApplicationContext<MokeApplication>()
        val bridge = app.kernelHost
        val received = CompletableDeferred<Unit>()
        val release = CountDownLatch(1)
        val stores = KernelStores(bridge) { root, network, epoch ->
            received.complete(Unit)
            check(release.await(8, TimeUnit.SECONDS))
            app.sessions.applyNetworkEpoch(root, network, epoch)
        }
        withTimeout(12_000) {
            val receipt = async(Dispatchers.Default) { stores.submit(StoreEdit.EpochAdvance("n")) }
            try {
                received.await()
                finishKernelHost(bridge)
                bridge.start()
                release.countDown()
                assertEquals(StoreStatus.CANCELLED, receipt.await().status)
                assertEquals(0L, app.sessions.networkEpoch("n"))
            } finally {
                release.countDown()
                finishKernelHost(bridge)
            }
        }
    }
}
