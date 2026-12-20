package com.briqt.moke.terminal

import com.briqt.moke.data.StoreResult.Saved
import com.briqt.moke.core.uniffi.TmuxAction
import com.briqt.moke.core.uniffi.StoreCall
import com.briqt.moke.core.uniffi.StoreReply
import com.briqt.moke.core.uniffi.Block
import com.briqt.moke.data.AuthType
import com.briqt.moke.data.KeyEntry
import com.briqt.moke.data.UnreadableKind
import com.briqt.moke.data.summary
import com.briqt.moke.ui.MokeViewModel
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
import org.robolectric.Shadows.shadowOf
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = MokeApplication::class, shadows = [PreviewTestStorage::class])
class TmuxRouteTrackTest {
    @org.junit.Before fun isolateStorage() = com.briqt.moke.ui.finishTerminalApplication()

    @After fun finish() = finishTerminalApplication()

    @Test(timeout = 15_000) fun openingGateDoesNotBlockEditsOrCredentialChecks(): Unit = runBlocking {
        val app = ApplicationProvider.getApplicationContext<MokeApplication>()
        val vm = MokeViewModel(app)
        val host = Host(id = "gate", password = "old")
        check(vm.saveHost(host, false) is Saved)
        val saved = app.sessions.storedRouteOf(host.id)
        val access = app.connectionAccess
        val binding = access.bind(saved.route as Route.Ok, saved.epoch)
        val job = async(Dispatchers.IO, start = CoroutineStart.LAZY) {
            check(vm.saveHost(host.copy(password = "new"), true, host) is Saved)
            access.authenticate(binding, false) {
                assertEquals("new", (it as com.briqt.moke.data.AuthenticationMaterial.Password).value)
            }
            check(vm.saveHost(host.copy(port = 2223), true) is Saved)
            assertTrue(runCatching { access.check(binding) }.exceptionOrNull() is com.briqt.moke.data.RouteUnavailable)
        }
        app.storeMutex.withLock { withTimeout(5000) { job.await() } }
    }

    @Test(timeout = 20_000) fun pendingWriteRechecksWithoutInvalidatingTheTarget(): Unit = runBlocking {
        val app = ApplicationProvider.getApplicationContext<MokeApplication>()
        val sessions = app.sessions
        val tmux = sessions.tmux
        val host = Host(id = "profile", persistence = SessionPersistence.TMUX)
        withTimeout(12_000) {
            assertTrue(app.kernelStores.putHost(host, false) is Saved)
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

    @Test(timeout = 15_000) fun retiringARequestReleasesItsRouteWait(): Unit = runBlocking {
        val app = ApplicationProvider.getApplicationContext<MokeApplication>()
        val sessions = app.sessions
        val waiting = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val tmux = KernelTmuxBackend(sessions, app, app.hostStore, app.networkStore, app.keyStore,
            app.settingsStore, app.storeMutex) { _, wait ->
            if (wait) {
                waiting.complete(Unit)
                release.await()
            }
            val route = if (release.isCompleted) Route.Unreadable(UnreadableKind.HOSTS) else Route.Loading
            StoredRoute(route, 0, 0u)
        }
        withTimeout(10_000) {
            val ts = sessions.open(Host().summary(), networkEpoch = 0, ephemeral = true,
                suppressLogin = true, observeTmux = true, temporaryObserver = true)
            val key = ts.tmux.key
            suspend fun until(done: () -> Boolean) {
                while (!done()) {
                    shadowOf(app.mainLooper).idle()
                    yield()
                }
            }
            try {
                tmux.beforePublish(ts)
                assertTrue(tmux.fact(TmuxInput.Eof(key)).accepted)
                val create = async { tmux.request(key, TmuxAction.Create("new")) }
                try {
                    until { waiting.isCompleted }
                    create.cancelAndJoin()
                    assertNotNull("cancelled worker still waiting", withTimeoutOrNull(3_000) { until { !tmux.hasWorkers } })
                    assertNotNull(tmux.snapshot(key))
                    assertFalse(release.isCompleted)
                } finally {
                    release.complete(Unit)
                    create.cancelAndJoin()
                }
            } finally {
                tmux.close(ts)
                sessions.dispose(ts)
                until { !tmux.busy }
            }
        }
    }

    @Test(timeout = 15_000) fun aFailedKeyReadOnlyBlocksRoutesThatNeedAKey(): Unit = runBlocking {
        val app = ApplicationProvider.getApplicationContext<MokeApplication>()
        val direct = Host(id = "direct")
        val keyed = Host(id = "keyed", authType = AuthType.KEY, keyId = "k", persistence = SessionPersistence.TMUX)
        val sessions = app.sessions
        var reads = 0
        app.kernelHost.storeRequests = object : KernelHost.StoreRequests {
            override suspend fun answer(request: StoreCall, authorize: () -> Boolean): StoreReply {
                if (request is StoreCall.Read && request.name == Block.KEYS) {
                    reads++
                    return StoreReply.Io
                }
                return app.legacyBlobs.answer(request, authorize)
            }
        }
        withTimeout(10_000) {
            for (entry in listOf(direct, keyed)) assertTrue(app.kernelStores.putHost(entry, false) is Saved)
            assertTrue(sessions.storedRouteOf(direct.id).route is Route.Ok)
            assertEquals(Route.Unreadable(UnreadableKind.KEYS), sessions.storedRouteOf(keyed.id).route)
            val ts = sessions.open(keyed.summary(), networkEpoch = 0, ephemeral = true, suppressLogin = true,
                observeTmux = true, temporaryObserver = true)
            try {
                sessions.tmux.beforePublish(ts)
                ts.tmux.refusal = "unchanged"
                assertNull(withTimeout(2_000) { sessions.tmux.updateRoute(ts.tmux) })
                assertTrue(reads in 1..3)
                assertEquals("unchanged", ts.tmux.refusal)
                assertFalse(checkNotNull(sessions.tmux.snapshot(ts.tmux.key)).targetChanged)
            } finally {
                sessions.dispose(ts, notifyBackend = true)
            }
        }
    }

    @Test(timeout = 15_000) fun retryWaitsUntilTheKeyCatalogWasRefreshed(): Unit = runBlocking {
        val app = ApplicationProvider.getApplicationContext<MokeApplication>()
        val host = Host(id = "retry", authType = AuthType.KEY, keyId = "retry-key")
        val key = KeyEntry(id = "retry-key", name = "key", privateKeyPem = "sample")
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        var first = true
        withTimeout(10_000) {
            assertTrue(app.kernelStores.putHost(host, false) is Saved)
            assertTrue(app.kernelStores.putKey(key, false, null) is Saved)
            app.kernelHost.storeRequests = object : KernelHost.StoreRequests {
                override suspend fun answer(request: StoreCall, authorize: () -> Boolean): StoreReply {
                    if (request is StoreCall.Read && request.name == Block.KEYS) {
                        if (first) {
                            first = false
                            return StoreReply.Unreadable
                        }
                        entered.complete(Unit)
                        withTimeout(5_000) { release.await() }
                    }
                    return app.legacyBlobs.answer(request, authorize)
                }
            }
            app.kernelStores.refresh(Block.KEYS)
            assertTrue(app.sessions.storedRouteOf(host.id).route is Route.Unreadable)
            val vm = MokeViewModel(app)
            val retry = async(start = CoroutineStart.UNDISPATCHED) { vm.refreshNetworkReads() }
            try {
                entered.await()
                assertFalse(retry.isCompleted)
            } finally {
                release.complete(Unit)
            }
            retry.await()
            assertTrue(app.sessions.storedRouteOf(host.id).route is Route.Ok)
        }
    }
}
