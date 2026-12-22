package com.briqt.moke.terminal

import com.briqt.moke.data.StoreResult.Saved
import androidx.test.core.app.ApplicationProvider
import com.briqt.moke.MokeApplication
import com.briqt.moke.core.uniffi.HostAnswer
import com.briqt.moke.core.uniffi.HostRequest
import com.briqt.moke.core.uniffi.HostWork
import com.briqt.moke.core.uniffi.Block
import com.briqt.moke.core.uniffi.StoreCall
import com.briqt.moke.core.uniffi.StoreReply
import com.briqt.moke.data.AuthType
import com.briqt.moke.data.Host
import com.briqt.moke.data.NetworkEntry
import com.briqt.moke.data.Route
import com.briqt.moke.data.summary
import com.briqt.moke.ui.PreviewTestStorage
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = MokeApplication::class, shadows = [PreviewTestStorage::class])
class HostAttemptTest {
    @org.junit.After fun closeKernel() = com.briqt.moke.ui.finishTerminalApplication()

    @Test(timeout = 20_000)
    fun resumeWaitsForTheOriginalRouteAfterLeaseVerification(): Unit = runBlocking {
        val app = ApplicationProvider.getApplicationContext<MokeApplication>()
        val network = NetworkEntry(name = "resume-${java.util.UUID.randomUUID()}", proxyHost = "proxy.example")
        val host = Host(host = "target.example", networkId = network.id)
        val saved = app.kernelStores.putNetwork(network, false)
        assertTrue(saved.toString(), saved is Saved)
        assertTrue(app.kernelStores.putHost(host, false) is Saved)
        val route = Route.Ok(host.summary(), null, network.summary())
        val round = AtomicInteger(1)
        val settled = mutableListOf<Pair<Int, Boolean>>()
        suspend fun resume(epoch: Int, supersede: Boolean) = coroutineScope {
            val leases = CompletableDeferred<Boolean>()
            val retry = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val reads = AtomicInteger()
            val access = com.briqt.moke.data.ConnectionAccess { names ->
                check(leases.isCompleted)
                when (reads.incrementAndGet()) {
                    1 -> null
                    2 -> {
                        retry.complete(Unit)
                        release.await()
                        app.kernelStores.view(*names, wait = true)
                    }
                    else -> app.kernelStores.view(*names, wait = true)
                }
            }
            val attempt = HostAttempt(app, access, access.bind(route)) {}
            val work = async(start = CoroutineStart.UNDISPATCHED) {
                attempt.reconcileResume(leases::await, { round.get() == epoch }) { settled.add(epoch to it) }
            }
            try {
                assertEquals(0, reads.get())
                leases.complete(true)
                withTimeout(5000) {
                    select<Unit> {
                        work.onAwait { fail("settled without a route: $settled") }
                        retry.onAwait {}
                    }
                    assertTrue(settled.isEmpty())
                    if (supersede) {
                        round.incrementAndGet()
                        attempt.reconcileResume({ true }, { round.get() == epoch + 1 }) {
                            settled.add(epoch + 1 to it)
                        }
                    }
                    release.complete(Unit)
                    work.await()
                }
                assertEquals(listOf(round.get() to true), settled)
            } finally {
                release.complete(Unit)
                attempt.cancel()
            }
        }
        resume(1, false)
        settled.clear()
        resume(round.incrementAndGet(), true)
    }

    @Test(timeout = 20_000)
    fun resumeRecoversOnceTheStoredRouteCanBeReadAgain(): Unit = runBlocking {
        val app = ApplicationProvider.getApplicationContext<MokeApplication>()
        app.maintenance?.join()
        val host = Host(host = "recovering.example")
        assertTrue(app.kernelStores.putHost(host, false) is Saved)
        val writes = AtomicInteger()
        val reads = AtomicInteger()
        app.kernelHost.storeRequests = object : KernelHost.StoreRequests {
            override suspend fun answer(request: StoreCall, authorize: () -> Boolean): StoreReply = when {
                request is StoreCall.Write && request.name == Block.HOSTS && writes.getAndIncrement() == 0 -> StoreReply.Unreadable
                request is StoreCall.Read && request.name == Block.HOSTS && reads.getAndIncrement() == 0 -> StoreReply.Unreadable
                else -> app.legacyBlobs.answer(request, authorize)
            }
        }
        // The refused write drops the cached hosts, and the first read after it fails as well.
        assertFalse(app.kernelStores.putHost(Host(host = "other.example"), false) is Saved)
        assertEquals(0, reads.get())
        val access = app.connectionAccess
        val attempt = HostAttempt(app, access, access.bind(Route.Ok(host.summary(), null, null))) {}
        val settled = mutableListOf<Boolean>()
        try {
            withTimeout(5_000) { attempt.reconcileResume({ true }, { true }) { settled.add(it) } }
            assertEquals(listOf(true), settled)
            assertEquals(2, reads.get())
        } finally {
            attempt.cancel()
        }
    }

    @Test(timeout = 20_000)
    fun interruptedReadsEndBeforeTheStoreRecovers(): Unit = runBlocking {
        val app = ApplicationProvider.getApplicationContext<MokeApplication>()
        val network = NetworkEntry(id = "n", name = "network")
        val host = Host(id = "h", networkId = network.id)
        val route = Route.Ok(host.summary(), null, network.summary())
        for (kind in listOf("interrupt", "deadline", "resume")) {
            val entered = CompletableDeferred<Unit>()
            val recover = CompletableDeferred<Unit>()
            val access = com.briqt.moke.data.ConnectionAccess {
                entered.complete(Unit)
                recover.await()
                null
            }
            val attempt = HostAttempt(app, access, access.bind(route, 0L)) {}
            val waiter = TailscaleSshAuth.Owner()
            val work = async(Dispatchers.IO) {
                runCatching {
                    if (kind == "resume") attempt.revalidate() else {
                        val request = HostRequest.Prepare
                        val deadline = if (kind == "deadline") android.os.SystemClock.elapsedRealtime().toULong() + 500u
                            else ULong.MAX_VALUE
                        attempt.answer(HostWork(request, deadline), waiter, 1u)
                    }
                }
            }
            try {
                withTimeout(3000) {
                    entered.await()
                    when (kind) {
                        "resume" -> attempt.cancel()
                        "deadline" -> Unit
                        else -> waiter.cancel()
                    }
                    val result = work.await()
                    assertTrue(kind, result.exceptionOrNull() is kotlinx.coroutines.CancellationException)
                }
            } finally {
                recover.complete(Unit)
                attempt.cancel()
            }
        }
    }

    @Test(timeout = 30_000)
    fun verificationReadsTheRightHopAndCannotWriteWithoutARequest(): Unit = runBlocking {
        val app = ApplicationProvider.getApplicationContext<MokeApplication>()
        val network = NetworkEntry(name = "network", proxyHost = "proxy.example")
        val jump = Host(host = "jump.example", port = 2222, networkId = network.id)
        val target = Host(host = "target.example", jumpHostId = jump.id)
        assertTrue(app.kernelStores.putNetwork(network, false) is Saved)
        for (entry in listOf(jump, target)) assertTrue(app.kernelStores.putHost(entry, false) is Saved)
        val access = app.connectionAccess
        val route = Route.Ok(target.summary(), jump.summary(), network.summary())
        val attempt = HostAttempt(app, access, access.bind(route)) {}
        val known = app.knownHosts
        val gateway = KnownHosts.idOf(jump.host, jump.port, network.id)
        val destination = KnownHosts.idOf(target.host, target.port)

        suspend fun verify(viaJump: Boolean, key: String, serial: ULong): HostAnswer {
            val host = if (viaJump) jump else target
            // Resolve either prompt so a wrong namespace fails the record assertion immediately.
            return withTrustedHostKey(KnownHosts.idOf(host.host, host.port)) {
                withTrustedHostKey(KnownHosts.idOf(host.host, host.port, network.id)) {
                    val request = HostRequest.Verify(viaJump, "ssh-ed25519", key, null)
                    attempt.answer(HostWork(request, ULong.MAX_VALUE), TailscaleSshAuth.Owner(), serial)
                }
            }
        }

        try {
            // Synthetic work cannot mint a verification. Refresh the fixture after each seed.
            known.store(gateway, "SHA256:jump")
            app.kernelStores.refresh(com.briqt.moke.core.uniffi.Block.TRUST)
            assertTrue((verify(true, "SHA256:jump", 1u) as HostAnswer.Verified).trusted)
            assertEquals(mapOf(gateway to "SHA256:jump"), known.all())
            known.store(destination, "SHA256:target")
            app.kernelStores.refresh(com.briqt.moke.core.uniffi.Block.TRUST)
            assertTrue((verify(false, "SHA256:target", 2u) as HostAnswer.Verified).trusted)
            assertEquals(mapOf(gateway to "SHA256:jump", destination to "SHA256:target"), known.all())

            assertEquals(KnownHosts.Commit.Written, app.kernelStores.fingerprint(destination, "SHA256:target"))
            assertTrue(app.kernelStores.removeHost(target.id) is com.briqt.moke.data.StoreResult.Saved)
            val late = verify(false, "SHA256:late", 3u) as HostAnswer.Verified
            assertEquals(mapOf(gateway to "SHA256:jump"), known.all())
            assertFalse(late.trusted)
        } finally {
            attempt.cancel()
        }
    }

    @Test(timeout = 60_000)
    fun aLateEndOfOneDialLeavesThePromptOfTheNextDial(): Unit = runBlocking {
        val app = ApplicationProvider.getApplicationContext<MokeApplication>()
        val host = Host(host = "approval.example", username = "u", authType = AuthType.TAILSCALE_SSH)
        assertTrue(app.kernelStores.putHost(host, false) is Saved)
        val access = app.connectionAccess
        val cancelled = AtomicInteger()
        val attempt = HostAttempt(app, access, access.bind(Route.Ok(host.summary(), null, null))) { cancelled.incrementAndGet() }
        val dismissed = AtomicInteger()
        suspend fun ask(request: HostRequest, serial: ULong) = attempt.answer(
            HostWork(request, ULong.MAX_VALUE), TailscaleSshAuth.Owner(), serial) { dismissed.incrementAndGet() }
        suspend fun prompt(serial: ULong, url: String): TailscaleSshAuth.Request {
            assertEquals(HostAnswer.Approval, ask(HostRequest.Authenticate(false), serial))
            assertEquals(HostAnswer.Done, ask(HostRequest.Banner(false, "Approve $url", serial), serial + 1u))
            return TailscaleSshAuth.pending.value.single { it.url == url }
        }

        fun pausing(serial: ULong): Pair<CountDownLatch, CountDownLatch> {
            val paused = CountDownLatch(1)
            val resume = CountDownLatch(1)
            attempt.beforePromptChangeForTest = {
                if (it == serial) {
                    paused.countDown()
                    check(resume.await(5, TimeUnit.SECONDS))
                }
            }
            return paused to resume
        }

        // A file reader leaves after its normal end passed the liveness check. The replacement end
        // runs first and the same page admits a new dial before the original worker continues.
        val first = prompt(10u, "https://login.example/a")
        val (endingPaused, resumeEnd) = pausing(12u)
        val leaving = TailscaleSshAuth.Owner()
        val lateEnd = async(Dispatchers.IO) {
            attempt.answer(HostWork(HostRequest.Authenticated(10u), ULong.MAX_VALUE), leaving, 12u)
        }
        val next = try {
            assertTrue(endingPaused.await(5, TimeUnit.SECONDS))
            leaving.cancel()
            assertEquals(HostAnswer.Done, ask(HostRequest.Authenticated(10u), 13u))
            assertTrue(TailscaleSshAuth.pending.value.none { it.id == first.id })
            prompt(20u, "https://login.example/b")
        } finally {
            resumeEnd.countDown()
        }
        assertEquals(HostAnswer.Done, lateEnd.await())
        assertEquals(next, TailscaleSshAuth.pending.value.single { it.id == next.id })
        assertEquals(HostAnswer.Done, ask(HostRequest.Authenticated(null), 14u))
        assertTrue(ask(HostRequest.Route(false, 10u), 15u) is HostAnswer.Route)
        assertEquals(HostAnswer.Done, ask(HostRequest.Banner(false, "Late https://login.example/late", 10u), 16u))
        // A dial that has shown nothing yet starts without ending it either.
        assertTrue(ask(HostRequest.Route(false, null), 17u) is HostAnswer.Route)
        assertEquals(next, TailscaleSshAuth.pending.value.single { it.id == next.id })
        assertTrue(TailscaleSshAuth.pending.value.none { it.url == "https://login.example/late" })
        // That prompt can still be dismissed, which reaches this dial.
        TailscaleSshAuth.cancel(next.id)
        assertEquals(1, cancelled.get())
        assertEquals(1, dismissed.get())
        assertTrue(TailscaleSshAuth.pending.value.none { it.id == next.id })

        // A later hop of the same dial ends the prompt of its earlier hop.
        val jump = prompt(30u, "https://login.example/c")
        assertTrue(ask(HostRequest.Route(false, 30u), 33u) is HostAnswer.Route)
        assertTrue(TailscaleSshAuth.pending.value.none { it.id == jump.id })
        // A prompt whose answer the kernel did not take is closed by its own request.
        val late = prompt(40u, "https://login.example/d")
        attempt.withdraw(41u)
        assertTrue(TailscaleSshAuth.pending.value.any { it.id == late.id })
        attempt.withdraw(40u)
        assertTrue(TailscaleSshAuth.pending.value.none { it.id == late.id })

        // A dial passes its checks and stops just before its prompt is shown. It is abandoned, and the next dial
        // shows its prompt first; the late one may not replace it, and the kernel then refuses the late answer.
        fun authenticate(serial: ULong, waiter: TailscaleSshAuth.Owner) = async(Dispatchers.IO) {
            attempt.answer(HostWork(HostRequest.Authenticate(false), ULong.MAX_VALUE), waiter, serial) {}
        }
        val (paused, resume) = pausing(50u)
        val stale = TailscaleSshAuth.Owner()
        val abandoned = authenticate(50u, stale)
        assertTrue(paused.await(5, TimeUnit.SECONDS))
        stale.cancel()
        val current = prompt(60u, "https://login.example/e")
        resume.countDown()
        assertEquals(HostAnswer.Failed, abandoned.await())
        attempt.withdraw(50u)
        assertEquals(current, TailscaleSshAuth.pending.value.single { it.id == current.id })
        assertEquals(HostAnswer.Done, ask(HostRequest.Banner(false, "Again https://login.example/f", 60u), 61u))
        assertEquals("https://login.example/f", TailscaleSshAuth.pending.value.single { it.id == current.id }.url)
        TailscaleSshAuth.cancel(current.id)
        assertEquals(2, cancelled.get())
        assertEquals(2, dismissed.get())
        // Taking a prompt down keeps its number, so an older dial still may not show one afterwards.
        val (held, release) = pausing(55u)
        val older = authenticate(55u, TailscaleSshAuth.Owner())
        assertTrue(held.await(5, TimeUnit.SECONDS))
        val taken = prompt(65u, "https://login.example/g")
        attempt.withdraw(65u)
        assertTrue(TailscaleSshAuth.pending.value.none { it.id == taken.id })
        release.countDown()
        assertEquals(HostAnswer.Failed, older.await())
        // A prompt about to be shown when the attempt ends is not shown.
        val (stopping, proceed) = pausing(70u)
        val ending = authenticate(70u, TailscaleSshAuth.Owner())
        assertTrue(stopping.await(5, TimeUnit.SECONDS))
        attempt.cancel()
        proceed.countDown()
        assertEquals(HostAnswer.Failed, ending.await())
        attempt.beforePromptChangeForTest = null
    }
}
