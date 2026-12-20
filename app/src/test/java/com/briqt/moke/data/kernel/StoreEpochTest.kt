package com.briqt.moke.data.kernel

import androidx.test.core.app.ApplicationProvider
import com.briqt.moke.MokeApplication
import com.briqt.moke.core.uniffi.Admission
import com.briqt.moke.core.uniffi.StoreEdit
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = MokeApplication::class)
class StoreEpochTest {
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
                bridge.finishApplication()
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
            bridge.finishApplication()
        }
    }

    @Test(timeout = 15_000) fun teardownResumesAfterTheStoreWasUnbound(): Unit = runBlocking {
        val bridge = ApplicationProvider.getApplicationContext<MokeApplication>().kernelHost
        val owner = bridge.submit(com.briqt.moke.terminal.KernelOwner()) { _, id -> id }
        try {
            assertTrue(runCatching { bridge.finishApplication() }.exceptionOrNull() is IllegalStateException)
            assertTrue(runCatching { bridge.start() }.isFailure)
            assertTrue(runCatching { bridge.admission { _, _ -> Unit } }.isFailure)
        } finally {
            bridge.forget(owner)
            bridge.finishApplication()
        }
        bridge.start()
        bridge.finishApplication()
    }
}
