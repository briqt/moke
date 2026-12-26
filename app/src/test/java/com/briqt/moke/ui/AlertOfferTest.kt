package com.briqt.moke.ui

import android.Manifest
import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.BroadcastFrameClock
import androidx.compose.runtime.Recomposer
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.node.RootForTest
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.test.core.app.ApplicationProvider
import com.briqt.moke.MokeApplication
import com.briqt.moke.R
import com.briqt.moke.data.Host
import com.briqt.moke.data.summary
import com.briqt.moke.terminal.BackgroundKeepalive
import com.briqt.moke.terminal.TermSession
import com.briqt.moke.terminal.TerminalAlerts
import java.time.Duration
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config

/** When notifications are offered over a terminal. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = MokeApplication::class, qualifiers = "w360dp-h640dp")
class AlertOfferTest {
    private val app = ApplicationProvider.getApplicationContext<MokeApplication>()
    private val answers = mutableListOf<Boolean>()
    private var clear by mutableStateOf(true)
    private lateinit var root: RootForTest
    private lateinit var ts: TermSession
    private val pages = mutableListOf<ActivityController<ComponentActivity>>()
    // A recomposer of its own: what the one of the process still does depends on the tests that ran before.
    private val frames = BroadcastFrameClock()
    private val scope = CoroutineScope(Dispatchers.Main.immediate + frames)
    private val recomposer = Recomposer(scope.coroutineContext)
    private var time = 0L

    @Before fun open() {
        TerminalAlerts.resetVisibilityForTest()
        TerminalAlerts.enabled = true
        scope.launch { recomposer.runRecomposeAndApplyChanges() }
        ts = app.sessions.open(Host(label = "Box", host = "box.example", username = "u").summary(), refusal = "unavailable", networkEpoch = 0, ephemeral = true)
    }

    @After fun finish() {
        recomposer.cancel()
        scope.cancel()
        pages.forEach { it.pause().stop().destroy() }
        finishTerminalApplication()
    }

    private fun visit(): ComponentActivity {
        val page = Robolectric.buildActivity(ComponentActivity::class.java).setup().also { pages += it }
        page.get().setContentView(ComposeView(page.get()).apply {
            setParentCompositionContext(recomposer)
            setContent { root = LocalView.current as RootForTest; AlertOffer(ts, clear, { answers += it }) }
        })
        return page.get()
    }

    private fun button(text: Int): SemanticsNode? {
        repeat(4) {
            Snapshot.sendApplyNotifications()
            time += 16_000_000L
            frames.sendFrame(time)
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(16))
        }
        root.measureAndLayoutForTest()
        root.updateSemanticsForTest()
        fun all(node: SemanticsNode): List<SemanticsNode> = listOf(node) + node.children.flatMap(::all)
        return all(root.semanticsOwner.rootSemanticsNode).firstOrNull { node ->
            node.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == app.getString(text) } && SemanticsActions.OnClick in node.config
        }
    }

    private fun press(text: Int) = checkNotNull(button(text)).config[SemanticsActions.OnClick].action!!.invoke()

    @Test fun itIsOfferedOnceToASessionThatWasNotHeard() {
        visit()
        assertEquals("before it asked", null, button(R.string.action_allow))
        clear = false
        ts.controller.onBell()
        assertEquals("while something is in the way", null, button(R.string.action_allow))
        assertFalse(BackgroundKeepalive.wereAlertsOffered(app))
        clear = true
        assertTrue(button(R.string.action_allow) != null)
        press(R.string.action_not_again)
        assertEquals(null, button(R.string.action_allow))
        assertEquals("the switch stays", emptyList<Boolean>(), answers)
        visit()
        assertEquals("another visit", null, button(R.string.action_allow))
    }

    @Test fun allowingAsksTheSystem() {
        val page = visit()
        ts.controller.onBell()
        assertTrue(button(R.string.action_allow) != null)
        press(R.string.action_allow)
        assertEquals(null, button(R.string.action_allow))
        assertEquals(listOf(Manifest.permission.POST_NOTIFICATIONS), shadowOf(page).lastRequestedPermission.requestedPermissions.toList())
    }

    @Test fun nothingIsOfferedToSomeoneWhoWasHeardOrTurnedItOff() {
        visit()
        TerminalAlerts.enabled = false
        ts.controller.onBell()
        assertEquals("turned off", null, button(R.string.action_allow))
        TerminalAlerts.enabled = true
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        ts.controller.onBell()
        assertEquals("allowed", null, button(R.string.action_allow))
        assertFalse(ts.unheard.value)
    }
}
