package com.briqt.moke.terminal

import androidx.test.core.app.ApplicationProvider
import com.briqt.moke.MokeApplication
import com.briqt.moke.core.uniffi.TmuxInput
import com.briqt.moke.core.uniffi.TmuxReady
import com.briqt.moke.data.Host
import com.briqt.moke.data.Route
import com.briqt.moke.data.SessionPersistence
import com.briqt.moke.data.kernel.StoredRoute
import com.briqt.moke.ui.PreviewTestStorage
import com.briqt.moke.ui.finishTerminalApplication
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.withLock
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = MokeApplication::class, shadows = [PreviewTestStorage::class])
class TmuxRouteTrackTest {
    @After fun finish() = finishTerminalApplication()

    @Test(timeout = 20_000) fun pendingWriteRechecksWithoutInvalidatingTheTarget(): Unit = runBlocking {
        val app = ApplicationProvider.getApplicationContext<MokeApplication>()
        val sessions = app.sessions
        val tmux = sessions.tmux
        val host = Host(id = "profile", persistence = SessionPersistence.TMUX)
        withTimeout(12_000) {
            app.storeMutex.withLock { assertTrue(app.kernelStores.updateHosts { listOf(host) }) }
            val saved = sessions.storedRouteOf(host.id)
            val route = saved.route as Route.Ok
            val ts = sessions.open(route.host, networkEpoch = saved.epoch, ephemeral = true,
                suppressLogin = true, observeTmux = true, temporaryObserver = true)
            val link = ts.tmux
            val waiting = CompletableDeferred<Unit>()
            val resolved = CompletableDeferred<Unit>()
            var probes = 0
            try {
                tmux.beforePublish(ts)
                assertTrue(tmux.fact(TmuxInput.Ready(link.key, TmuxReady(null, false, null))).accepted)
                link.refusal = "unchanged"
                val track = async {
                    tmux.updateRoute(link) { id, wait ->
                        if (wait) {
                            waiting.complete(Unit)
                            resolved.await()
                        } else if (++probes == 1) {
                            return@updateRoute StoredRoute(Route.Loading, 0, 0u)
                        }
                        sessions.storedRouteOf(id, wait)
                    }
                }
                waiting.await()
                app.storeMutex.withLock {
                    assertEquals("unchanged", link.refusal)
                    assertFalse(checkNotNull(tmux.snapshot(link.key)).targetChanged)
                }
                resolved.complete(Unit)
                assertEquals(route, track.await())
                assertEquals(2, probes)
                assertNull(link.refusal)
                val current = checkNotNull(tmux.snapshot(link.key))
                assertFalse(current.targetChanged)
                assertTrue(current.canOpen)

                val blocked = CompletableDeferred<Unit>()
                val abandoned = async {
                    tmux.updateRoute(link) { _, wait ->
                        if (wait) {
                            blocked.complete(Unit)
                            awaitCancellation()
                        }
                        StoredRoute(Route.Loading, 0, 0u)
                    }
                }
                blocked.await()
                sessions.dispose(ts, notifyBackend = true)
                assertNull(abandoned.await())
            } finally {
                resolved.complete(Unit)
                sessions.dispose(ts, notifyBackend = true)
            }
        }
    }
}
