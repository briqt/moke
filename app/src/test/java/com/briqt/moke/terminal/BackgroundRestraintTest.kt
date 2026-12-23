package com.briqt.moke.terminal

import android.app.Application
import android.net.ConnectivityManager
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import java.time.Duration
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowNetwork

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class BackgroundRestraintTest {
    private val app = ApplicationProvider.getApplicationContext<Application>()
    private val scope = MainScope()

    @After fun close() {
        scope.cancel()
        TerminalAlerts.resetVisibilityForTest()
    }

    @Test fun onlyABlockOfTheOneNetworkOfAStayCounts() {
        fun stay(what: BackgroundStay.() -> Unit) = BackgroundStay().apply { available("wifi"); what() }.restrained
        assertTrue(stay { blocked("wifi") })
        assertTrue(stay { available("wifi"); blocked("wifi") })
        assertFalse(stay {})
        assertFalse(stay { blocked("cell") })
        // After a change of the network, connections end anyway, also if it comes back.
        assertFalse(stay { blocked("wifi"); available("cell") })
        assertFalse(stay { available("cell"); available("wifi"); blocked("wifi") })
        assertFalse(stay { blocked("wifi"); lost() })
    }

    @Test fun aSessionThatEndsOnceItsNetworkIsBlockedWasRestrained() {
        val connectivity = shadowOf(app.getSystemService(ConnectivityManager::class.java))
        val network = ShadowNetwork.newInstance(7)
        val connected = MutableStateFlow(false)
        val restraint = BackgroundRestraint(app, scope, connected)
        val found = mutableListOf<String>()
        fun idle(ms: Long = 0) = shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(ms))
        fun callbacks() = connectivity.networkCallbacks.toList()
        fun leave() {
            TerminalAlerts.onAppStopped(1); idle()
            callbacks().single().onAvailable(network)
        }
        fun block() { callbacks().single().onBlockedStatusChanged(network, true); idle() }
        fun ended(name: String) { restraint.ended { found += name }; idle(1_000) }
        TerminalAlerts.onAppStarted(1); idle()

        TerminalAlerts.onAppStopped(1); idle(5_000)
        assertTrue("nothing is watched without a connection", callbacks().isEmpty())
        TerminalAlerts.onAppStarted(1); idle()

        connected.value = true
        leave()
        ended("before the block")
        block()
        ended("after it")
        idle(10_000)
        assertEquals(listOf("after it"), found)

        // One that is found to have ended as the user returns still counts, and later ones do not.
        TerminalAlerts.onAppStarted(1); idle()
        ended("on return")
        idle(BackgroundKeepalive.RESUME_THAW_GRACE_MS)
        assertTrue(callbacks().isEmpty())
        ended("in the foreground")
        assertEquals(listOf("after it", "on return"), found)

        // Every stay stands for itself, and nothing is watched on after the last connection.
        leave()
        ended("in another stay")
        connected.value = false
        idle(BackgroundKeepalive.RESUME_THAW_GRACE_MS)
        assertTrue(callbacks().isEmpty())
        assertEquals(listOf("after it", "on return"), found)
    }
}
