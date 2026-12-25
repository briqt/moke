package com.briqt.moke.ui

import android.content.Intent
import android.os.Looper
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import androidx.test.core.app.ApplicationProvider
import com.briqt.moke.MainActivity
import com.briqt.moke.MokeApplication
import com.briqt.moke.R
import com.briqt.moke.data.Host
import com.briqt.moke.data.summary
import com.briqt.moke.localized
import com.briqt.moke.terminal.TermSession
import com.briqt.moke.terminal.TerminalAlerts
import java.time.Duration
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowChoreographer

/** Which session the user is taken to look at once the application is in front again. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = MokeApplication::class, qualifiers = "w411dp-h891dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ComingBackTest {
    private val app = ApplicationProvider.getApplicationContext<MokeApplication>()

    /** The sessions that were on show, for as short as it may be. */
    private val looks = mutableListOf<String>()
    private val watch = Runnable { if (TerminalAlerts.appVisible) TerminalAlerts.visibleSessionId?.let(looks::add) }

    @Before fun watch() {
        TerminalAlerts.resetVisibilityForTest()
        TerminalAlerts.observeVisibility(watch, true)
    }
    @After fun finish() {
        TerminalAlerts.observeVisibility(watch, false)
        finishTerminalApplication(timeoutMs = 20_000L)
        TerminalAlerts.resetVisibilityForTest()
    }

    private fun session(name: String) = app.sessions.open(Host(label = name, host = "$name.example", username = "u").summary(),
        refusal = "unavailable", networkEpoch = 0)

    /** What a notification of the session [id] does when it is tapped. */
    private fun notified(id: String) = Intent(app, MainActivity::class.java)
        .setAction(MainActivity.ACTION_OPEN_SESSIONS).putExtra(MainActivity.EXTRA_SESSION_ID, id)

    private fun onActivity(intent: Intent, work: suspend ShownApplication.(ActivityController<MainActivity>) -> Unit): Unit = runBlocking {
        ShadowChoreographer.setPaused(true)
        ShadowChoreographer.setFrameDelay(Duration.ofMillis(16))
        val activity = Robolectric.buildActivity(MainActivity::class.java, intent)
        // By default it is made for the application of the first test that asked for one.
        val vm = ViewModelProvider(activity.get(), viewModelFactory { initializer { MokeViewModel(app) } })[MokeViewModel::class.java]
        try {
            activity.setup()
            ShownApplication(activity.get(), vm).work(activity)
        } finally {
            activity.pause().stop().destroy()
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(32))
        }
    }

    private fun comingBack() = onActivity(Intent(app, MainActivity::class.java)) { activity ->
        val left = session("left")
        val other = session("other")
        suspend fun inFront(ts: TermSession) = until { TerminalAlerts.visibleSessionId == ts.id && ts.attention.value == null }
        tap(app.localized(R.string.nav_sessions))
        tap("left")
        inFront(left)
        /** Both ask while the user is away. The system hands an intent over between the start and the resume. */
        fun away(intent: Intent?) {
            activity.pause().stop()
            for (ts in listOf(left, other)) ts.controller.onBell()
            looks.clear()
            activity.restart()
            // Something else may lie over it for long. The terminal is drawn all the same, though nobody looks at it.
            assertTrue(TerminalAlerts.appVisible)
            assertEquals(emptyList<String>(), looks)
            intent?.let(activity::newIntent)
            activity.resume()
        }

        away(notified(other.id))
        inFront(other)
        assertEquals("only the one that the user came for was on show", setOf(other.id), looks.toSet())
        assertNotNull(left.attention.value)

        // The one that is in front already, and the way back that leads nowhere in particular.
        for (intent in listOf(notified(other.id), null)) {
            away(intent)
            inFront(other)
            assertEquals(setOf(other.id), looks.toSet())
            assertNotNull(left.attention.value)
        }
    }

    @Test(timeout = 90_000)
    fun aNotificationLeadsToItsSessionAndTheOneThatWasLeftStaysUnseen() = comingBack()

    @Test(timeout = 90_000)
    @Config(qualifiers = "w1280dp-h800dp-land")
    fun aNotificationLeadsToItsSessionAlsoBesideTheList() = comingBack()

    @Test(timeout = 90_000)
    fun aNotificationThatOutlivedItsProcessLeadsToTheSessions() = onActivity(notified("gone")) {
        see(app.localized(R.string.empty_sessions_title))
        assertEquals(HomeTab.Sessions, vm.navigator.workspace.tab)
        assertNull(TerminalAlerts.visibleSessionId)
    }
}
