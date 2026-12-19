package com.briqt.moke.terminal

import androidx.test.core.app.ApplicationProvider
import com.briqt.moke.MokeApplication
import com.briqt.moke.core.uniffi.HostAnswer
import com.briqt.moke.core.uniffi.HostRequest
import com.briqt.moke.core.uniffi.HostWork
import com.briqt.moke.data.AuthType
import com.briqt.moke.data.Host
import com.briqt.moke.data.Route
import com.briqt.moke.data.summary
import com.briqt.moke.net.UdpRelay
import com.briqt.moke.ui.PreviewTestStorage
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = MokeApplication::class, shadows = [PreviewTestStorage::class])
class HostAttemptTest {
    @Test
    fun aLateEndOfOneDialLeavesThePromptOfTheNextDial(): Unit = runBlocking {
        val app = ApplicationProvider.getApplicationContext<MokeApplication>()
        val host = Host(host = "approval.example", username = "u", authType = AuthType.TAILSCALE_SSH)
        assertTrue(app.hostStore.save(listOf(host)))
        val access = app.connectionAccess
        val cancelled = AtomicInteger()
        val attempt = HostAttempt(app, access, access.bind(Route.Ok(host.summary(), null, null))) { cancelled.incrementAndGet() }
        val relays = object : RelayBook {
            override fun keep(relay: UdpRelay) = error("no relay")
            override fun find(resource: ULong): UdpRelay? = null
        }
        val dismissed = AtomicInteger()
        fun ask(request: HostRequest, serial: ULong) = attempt.answer(
            HostWork(request, ULong.MAX_VALUE), TailscaleSshAuth.Owner(), serial, {}, relays) { dismissed.incrementAndGet() }
        fun prompt(serial: ULong, url: String): TailscaleSshAuth.Request {
            assertEquals(HostAnswer.Approval, ask(HostRequest.Authenticate(false), serial))
            assertEquals(HostAnswer.Done, ask(HostRequest.Banner(false, "Approve $url"), serial + 1u))
            return TailscaleSshAuth.pending.value.single { it.url == url }
        }

        // The first dial's own end is held while its abandonment takes the prompt back.
        val first = prompt(10u, "https://login.example/a")
        assertEquals(HostAnswer.Done, ask(HostRequest.Authenticated(10u), 13u))
        assertTrue(TailscaleSshAuth.pending.value.none { it.id == first.id })
        // The next dial shows its prompt, then the held end arrives.
        val next = prompt(20u, "https://login.example/b")
        assertEquals(HostAnswer.Done, ask(HostRequest.Authenticated(10u), 12u))
        assertEquals(HostAnswer.Done, ask(HostRequest.Authenticated(null), 14u))
        assertTrue(TailscaleSshAuth.pending.value.any { it.id == next.id })
        // That prompt can still be dismissed, which reaches this dial.
        TailscaleSshAuth.cancel(next.id)
        assertEquals(1, cancelled.get())
        assertEquals(1, dismissed.get())
        assertTrue(TailscaleSshAuth.pending.value.none { it.id == next.id })
        attempt.cancel()
    }
}
