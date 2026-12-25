package com.briqt.moke.terminal

import android.Manifest
import android.app.Notification
import android.app.NotificationManager
import android.os.Build
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import com.briqt.moke.MokeApplication
import com.briqt.moke.R
import com.briqt.moke.core.uniffi.ProgramNeed
import com.briqt.moke.core.uniffi.ProgramState
import com.briqt.moke.core.uniffi.ProgramStatus
import com.briqt.moke.core.uniffi.Stage
import com.briqt.moke.core.uniffi.TerminalProjection
import com.briqt.moke.core.uniffi.VtEngineUpdate
import com.briqt.moke.data.Host
import com.briqt.moke.data.summary
import com.briqt.moke.ui.finishTerminalApplication
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.util.ReflectionHelpers

/** Which sessions ask for the user, and until when. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = MokeApplication::class)
class SessionAttentionTest {
    private val app = ApplicationProvider.getApplicationContext<MokeApplication>()
    private val shownNotifications get() = app.getSystemService(NotificationManager::class.java).activeNotifications.map { it.notification }
    private val notifications get() = shownNotifications.size
    private fun open() = app.sessions.open(Host(label = "Box", host = "box.example", username = "u").summary(),
        refusal = "unavailable", networkEpoch = 0, ephemeral = true)

    @Before fun inFront() {
        TerminalAlerts.resetVisibilityForTest()
        TerminalAlerts.onAppStarted()
    }

    @After fun finish() {
        TerminalAlerts.enabled = true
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

    /** Rings until it shows: the application sets the switch from the settings whenever it has read them. */
    private fun ring(ts: TermSession): Notification = runBlocking { withTimeout(20_000) {
        while (true) {
            TerminalAlerts.enabled = true
            ts.controller.onBell()
            shownNotifications.singleOrNull()?.let { return@withTimeout it }
            yield()
        }
        error("unreachable")
    } }

    /** Whether it only goes to the list of notifications, without a banner, a sound or a vibration. */
    private val Notification.silent get() = groupAlertBehavior == Notification.GROUP_ALERT_SUMMARY && flags and Notification.FLAG_GROUP_SUMMARY == 0

    @Test fun aNotificationIsSilentWhileTheAppIsInFrontAndHeardOnceTheUserIsAway() {
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        val looked = open()
        val other = open()
        TerminalAlerts.visibleSessionId = looked.id
        assertTrue("another session", ring(other).silent)
        looked.controller.onBell()
        assertEquals("the one looked at", 1, notifications)

        // At once, although the silent one was just now.
        TerminalAlerts.onAppStopped()
        TerminalAlerts.enabled = true
        other.controller.onNotification(null, "Waiting for approval")
        val heard = shownNotifications.single()
        assertFalse("in the background", heard.silent)
        assertEquals("Waiting for approval", heard.extras.getCharSequence(Notification.EXTRA_TEXT).toString())
    }

    /** The kernel says that the programs in [this] session are in [state], or that none reports. */
    private fun TermSession.report(state: ProgramState?, need: ProgramNeed? = null, message: String = "", since: ULong = 1u, title: String = "") {
        val update = VtEngineUpdate(id, 1, 1, 1, 1, 1, 1, false, 1, 0, 0, 0, null, emptyList(), false, false, 0u, 0u, false)
        transport.project(TerminalProjection(emptyList(), true, 1u, false, "", update, Stage.READY, null, 0, null, null, "", null,
            program = state?.let { ProgramStatus(it, need, "tool", title, message, since) }))
        shadowOf(Looper.getMainLooper()).idle()
    }
    private val told get() = shownNotifications.map { it.extras.getCharSequence(Notification.EXTRA_TEXT).toString() }

    @Test fun aProgramThatReportsIsTheOnlyOneListenedTo() {
        val ts = open()
        ts.controller.onBell()
        ts.report(ProgramState.WORKING)
        assertNull("a bell from before", ts.attention.value)
        ts.controller.onBell()
        assertNull("a bell meanwhile", ts.attention.value)
        ts.report(null)
        ts.controller.onBell()
        assertEquals("once it is gone", Attention(null), ts.attention.value)
    }

    @Test fun aReportIsToldOfUntilTheProgramSaysSomethingElse() {
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        TerminalAlerts.onAppStopped()
        val ts = open()
        ring(ts)
        ts.report(ProgramState.WORKING)
        assertEquals("work", emptyList<String>(), told)
        ts.report(ProgramState.BLOCKED, ProgramNeed.PERMISSION)
        assertEquals(listOf(app.getString(R.string.session_waits_permission)), told)
        ts.report(ProgramState.BLOCKED, ProgramNeed.PERMISSION, "npm test", since = 2u)
        assertEquals("the next question, right after the last", listOf("npm test"), told)
        ts.report(ProgramState.IDLE)
        assertEquals("answered elsewhere", emptyList<String>(), told)
        ts.report(ProgramState.DONE)
        assertEquals(listOf(app.getString(R.string.session_done)), told)
        ts.report(ProgramState.FAILED, message = "exit 1")
        assertEquals(listOf("exit 1"), told)
    }

    @Test fun aReportOfTheSessionOnScreenTellsNothingAndOneThatOnlyChangesItsTitleTellsOnce() {
        val ts = open()
        TerminalAlerts.visibleSessionId = ts.id
        ts.report(ProgramState.BLOCKED)
        assertFalse("nor is the permission missed", ts.unheard.value)
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        ts.report(ProgramState.BLOCKED, since = 2u)
        assertEquals(emptyList<String>(), told)
        TerminalAlerts.visibleSessionId = null
        ts.report(ProgramState.BLOCKED, since = 2u, title = "Another title")
        assertEquals(emptyList<String>(), told)
    }

    @Test fun notificationsAreOnForWhoeverNeverTouchedTheSwitch() {
        assertTrue(runBlocking { withTimeout(20_000) { app.settingsStore.terminalAlerts.first() } })
    }

    @Test fun beforeAndroid13NoPermissionIsMissing() {
        val now = Build.VERSION.SDK_INT
        ReflectionHelpers.setStaticField(Build.VERSION::class.java, "SDK_INT", Build.VERSION_CODES.S_V2)
        try {
            TerminalAlerts.onAppStopped()
            val ts = open()
            assertFalse(ring(ts).silent)
            assertFalse(ts.unheard.value)
        } finally {
            ReflectionHelpers.setStaticField(Build.VERSION::class.java, "SDK_INT", now)
        }
    }

    @Test fun aLockScreenThatHidesContentsLearnsOnlyThatSomethingWaits() {
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        val shown = ring(open())
        assertEquals(app.getString(R.string.session_bell), shown.extras.getCharSequence(Notification.EXTRA_TEXT).toString())
        assertEquals(Notification.VISIBILITY_PRIVATE, shown.visibility)
        val public = shown.publicVersion.extras
        assertEquals(app.getString(R.string.sessions_need_you), public.getCharSequence(Notification.EXTRA_TITLE).toString())
        for (more in listOf(Notification.EXTRA_TEXT, Notification.EXTRA_SUB_TEXT)) assertNull(more, public.getCharSequence(more))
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
