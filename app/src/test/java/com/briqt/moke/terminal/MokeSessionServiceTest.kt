package com.briqt.moke.terminal

import android.app.Service
import android.content.Intent
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import com.briqt.moke.MokeApplication
import com.briqt.moke.data.Host
import com.briqt.moke.data.StoreResult.Saved
import com.briqt.moke.data.summary
import com.briqt.moke.ui.PreviewTestStorage
import com.briqt.moke.ui.finishTerminalApplication
import java.net.InetAddress
import java.net.ServerSocket
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ServiceController
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowPowerManager

/** What the session service holds, and for how long, with the application's own sessions. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = MokeApplication::class, shadows = [PreviewTestStorage::class])
class MokeSessionServiceTest {
    private val app = ApplicationProvider.getApplicationContext<MokeApplication>()
    /** Takes connections and never says a word, so that a session goes on connecting. */
    private val silent = ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))
    private val host = Host(host = "127.0.0.1", port = silent.localPort, username = "dev", password = "x")
    private var running: ServiceController<MokeSessionService>? = null

    @Before fun visible() {
        TerminalAlerts.resetVisibilityForTest()
        ShadowPowerManager.reset()
        // Another test may have asked for a service that never ran. Its request would still count as on its way.
        Robolectric.buildService(MokeSessionService::class.java).create().destroy()
        runBlocking { assertTrue(app.kernelStores.putHost(host, false) is Saved) }
        TerminalAlerts.onAppStarted()
    }

    @After fun finish() {
        silent.close()
        finishTerminalApplication()
        running?.destroy()
        TerminalAlerts.resetVisibilityForTest()
    }

    private fun idle() = shadowOf(Looper.getMainLooper()).idle()

    private fun until(label: String, condition: () -> Boolean) = runBlocking {
        val limit = System.nanoTime() + 20_000_000_000L
        while (!condition()) {
            check(System.nanoTime() < limit) { label }
            idle()
            yield()
        }
    }

    /** Starts the service if the application asked for it, as the system would. */
    private fun requested(): Boolean {
        idle()
        val intent: Intent = shadowOf(app).nextStartedService ?: return false
        assertEquals(MokeSessionService::class.java.name, intent.component?.className)
        running = Robolectric.buildService(MokeSessionService::class.java, intent).create().startCommand(0, 1)
        idle()
        return true
    }

    /** Whether the service runs in the foreground. One that stopped itself is destroyed, as the system would. */
    private fun serving(): Boolean {
        idle()
        val service: Service = running?.get() ?: return false
        if (!shadowOf(service).isStoppedBySelf) return true
        assertTrue("a stopped service leaves the foreground", shadowOf(service).isForegroundStopped)
        running?.destroy()
        running = null
        return false
    }

    private fun awake(): Boolean {
        idle()
        return ShadowPowerManager.getLatestWakeLock()?.isHeld == true
    }

    private fun open() = app.sessions.open(host.summary(), networkEpoch = 0)
    /** The first size of its page makes a session connect. */
    private fun show(session: TermSession) = session.session.updateSize(80, 24, 8, 16)

    @Test(timeout = 60_000)
    fun aSessionThatWasNeverShownIsNotKeptAliveInTheBackground() {
        val session = open()
        requested()
        TerminalAlerts.onAppStopped()
        assertFalse("nothing connects, so the processor may sleep", awake())
        assertFalse("nor is there anything to serve", serving())
        assertTrue("it still waits in the list", session.alive.value)

        // Back in the application, its page opens and it connects.
        TerminalAlerts.onAppStarted()
        MokeSessionService.ensureRunning(app)
        requested()
        show(session)
        requested()
        assertTrue(serving())
        assertFalse("not while the application is on the screen", awake())
        TerminalAlerts.onAppStopped()
        assertTrue("a session that connects is kept alive", serving() && awake())
        assertTrue(session.alive.value && !session.dataReady.value)

        app.sessions.close(session.id)
        assertFalse(serving())
        assertFalse(awake())
    }

    @Test(timeout = 60_000)
    fun aSessionThatNobodyShowedDoesNotOutliveOneThatEnds() {
        val shown = open()
        assertTrue(requested())
        show(shown)
        val never = open()
        TerminalAlerts.onAppStopped()
        assertTrue(serving() && awake())
        app.sessions.close(shown.id)
        assertFalse(awake())
        assertFalse(serving())
        assertTrue(never.alive.value)
    }

    @Test(timeout = 60_000)
    fun handingOverToASessionAboutToBeShownDoesNotRestartTheService() {
        val first = open()
        assertTrue(requested())
        show(first)
        // Choosing a multiplexer session or reconnecting closes the old one before the page of the new one opens.
        val second = open()
        app.sessions.close(first.id)
        assertTrue(serving())
        show(second)
        TerminalAlerts.onAppStopped()
        assertTrue(serving() && awake())
        assertNull("one service all along", shadowOf(app).nextStartedService)
    }

    @Test(timeout = 60_000)
    fun aSessionConnectsUnderAServiceEvenIfItWasNotRunning() {
        // Opened while the user was away, as when reading its route took long.
        TerminalAlerts.onAppStopped()
        val session = open()
        assertFalse(requested())
        TerminalAlerts.onAppStarted()
        show(session)
        assertTrue(requested())
        TerminalAlerts.onAppStopped()
        assertTrue(serving() && awake())
    }

    @Test(timeout = 60_000)
    fun aFailedConnectionLetsGo() {
        val session = open()
        assertTrue(requested())
        show(session)
        TerminalAlerts.onAppStopped()
        assertTrue(serving() && awake())
        until("admitted") { session.transport.admitted }
        silent.accept().close()
        until("the connection failed") { !session.alive.value }
        assertFalse(awake())
        assertFalse(serving())
        assertNotNull(app.sessions.get(session.id))
    }
}
