package com.briqt.moke.terminal

import android.Manifest
import android.app.NotificationManager
import androidx.test.core.app.ApplicationProvider
import com.briqt.moke.MokeApplication
import com.briqt.moke.data.Host
import com.briqt.moke.data.summary
import com.briqt.moke.ui.finishTerminalApplication
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** Which sessions ask for the user, and until when. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = MokeApplication::class)
class SessionAttentionTest {
    private val app = ApplicationProvider.getApplicationContext<MokeApplication>()
    private val notifications get() = app.getSystemService(NotificationManager::class.java).activeNotifications.size
    private fun open() = app.sessions.open(Host(label = "Box", host = "box.example", username = "u").summary(),
        refusal = "unavailable", networkEpoch = 0, ephemeral = true)

    @Before fun inFront() {
        TerminalAlerts.resetVisibilityForTest()
        TerminalAlerts.onAppStarted()
    }

    @After fun finish() {
        TerminalAlerts.enabled = false
        TerminalAlerts.visibleSessionId = null
        TerminalAlerts.resetVisibilityForTest()
        finishTerminalApplication()
    }

    @Test fun onlyASessionNobodyLooksAtAsksForTheUserAlsoWithoutNotifications() {
        val shown = open()
        val other = open()
        TerminalAlerts.visibleSessionId = shown.id
        for (ts in listOf(shown, other)) ts.controller.onBell()
        assertNull(shown.attention.value)
        assertEquals(Attention(null), other.attention.value)
        assertEquals(0, notifications)
        other.controller.onNotification("Build", "Waiting for approval")
        assertEquals(Attention("Waiting for approval"), other.attention.value)
        other.controller.onNotification("Build", "")
        assertEquals(Attention("Build"), other.attention.value)

        TerminalAlerts.onAppStopped()
        shown.controller.onBell()
        assertEquals("in the background", Attention(null), shown.attention.value)
    }

    @Test fun lookingAtASessionClearsItsMarkAndItsNotificationAndNoOther() {
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        val first = open()
        val second = open()
        // The application sets the switch from the settings whenever it has read them.
        runBlocking { withTimeout(20_000) { while (notifications < 2) {
            TerminalAlerts.enabled = true
            for (ts in listOf(first, second)) ts.controller.onBell()
            yield()
        } } }
        app.sessions.seen(first.id)
        assertNull(first.attention.value)
        assertEquals(Attention(null), second.attention.value)
        assertEquals(1, notifications)
    }

    @Test fun theEndTellsALostConnectionFromAnExitAndLeavesNothingToAnswer() {
        // The code a session ends with, whether it was lost and whether it never came up.
        for ((code, lost, failed) in listOf(Triple(0, false, false), Triple(1, true, false), Triple(-1, false, true))) {
            val ts = open()
            ts.controller.onBell()
            ts.controller.onSessionFinished(code)
            assertEquals("$code", listOf(false, lost, failed), listOf(ts.alive.value, ts.disconnected.value, ts.connectFailed.value))
            assertNull("$code", ts.attention.value)
        }
    }
}
