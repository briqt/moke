package com.briqt.moke.data.kernel

import androidx.test.core.app.ApplicationProvider
import com.briqt.moke.MokeApplication
import com.briqt.moke.core.uniffi.Admission
import com.briqt.moke.core.uniffi.StoreEdit
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = MokeApplication::class)
class StoreEpochTest {
    @Test fun retiringTheObserverStillUpdatesTheMirror(): Unit = runBlocking {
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
                sessions.applyNetworkEpoch("n", 1)
                assertEquals(2L, sessions.networkEpoch("n"))
                assertEquals(2uL, app.kernelStores.view()?.epochs?.get("n"))
            }
        } finally {
            bridge.finishApplication()
        }
    }
}
