package com.briqt.moke.ui

import android.app.Application
import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.node.RootForTest
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import com.briqt.moke.R
import com.briqt.moke.data.Host
import com.briqt.moke.data.HostProtocol
import com.briqt.moke.data.ListState
import com.briqt.moke.data.SessionPersistence
import com.briqt.moke.data.summary
import com.briqt.moke.net.NetworkRecovery
import com.briqt.moke.net.RecoveryKind
import com.briqt.moke.terminal.BackgroundKeepalive
import com.briqt.moke.ui.theme.MokeTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class, qualifiers = "w360dp-h640dp")
class RestraintNoteTest {
    private val app = ApplicationProvider.getApplicationContext<Application>()

    @Composable private fun Note() = OneTimeNoteText(R.string.session_restrained, rememberOneTimeShowing(RestraintSlot))

    private fun render(content: @Composable () -> Unit, check: (List<SemanticsNode>) -> Unit) {
        val window = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        try {
            lateinit var root: RootForTest
            window.get().setContent {
                root = LocalView.current as RootForTest
                MokeTheme { content() }
            }
            shadowOf(Looper.getMainLooper()).idle()
            fun all(node: SemanticsNode): List<SemanticsNode> = listOf(node) + node.children.flatMap(::all)
            check(all(root.semanticsOwner.rootSemanticsNode))
        } finally {
            window.pause().stop().destroy()
        }
    }

    private fun nodesWithText(nodes: List<SemanticsNode>, text: String): List<SemanticsNode> =
        nodes.filter { node ->
            node.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == text }
        }

    /** How many notes [content] has, and whether that used up the one time it is said. */
    private fun shown(content: @Composable () -> Unit): Pair<Int, Boolean> {
        var result = 0 to false
        render(content) { nodes ->
            val notes = nodesWithText(nodes, app.getString(R.string.session_restrained)).size
            result = notes to BackgroundKeepalive.wasRestraintExplained(app)
        }
        return result
    }

    @Test fun itIsSaidUntilItWasSeenOnce() {
        assertEquals("outside the window", 1 to false, shown { Box(Modifier.offset(y = 5_000.dp)) { Note() } })
        assertEquals("two at a time", 1 to true, shown { Column { Note(); Note() } })
        assertEquals("seen before", 0 to true, shown { Note() })
    }

    @Test fun hostEligibilityFollowsCurrentSavedHost() {
        val plainSsh = Host(id = "h1", host = "10.0.0.1", persistence = SessionPersistence.NONE).summary()
        val withTmux = Host(id = "h1", host = "10.0.0.1", persistence = SessionPersistence.TMUX).summary()
        val telnet = Host(id = "h1", host = "10.0.0.1", hostProtocol = HostProtocol.TELNET, persistence = SessionPersistence.NONE).summary()
        val other = Host(id = "h2", host = "10.0.0.2", persistence = SessionPersistence.NONE).summary()

        assertTrue(hostEligibleForTmuxHint(ListState.Ready(listOf(plainSsh)), "h1"))
        assertFalse(hostEligibleForTmuxHint(ListState.Ready(listOf(withTmux)), "h1"))
        assertFalse(hostEligibleForTmuxHint(ListState.Ready(listOf(telnet)), "h1"))
        assertFalse(hostEligibleForTmuxHint(ListState.Ready(listOf(other)), "h1"))
        assertFalse(hostEligibleForTmuxHint(ListState.Loading, "h1"))
        assertFalse(hostEligibleForTmuxHint(ListState.Unreadable, "h1"))
    }

    @Test fun tmuxHintRequiresDisconnectedInBackgroundOnEligibleHost() {
        assertTrue(shouldOfferTmuxHint(TerminalEndNotice.DISCONNECTED, endedInBackground = true, hostEligible = true))
        assertFalse(shouldOfferTmuxHint(TerminalEndNotice.CONNECTION_FAILED, endedInBackground = true, hostEligible = true))
        assertFalse(shouldOfferTmuxHint(TerminalEndNotice.CONNECTION_ENDED, endedInBackground = true, hostEligible = true))
        assertFalse(shouldOfferTmuxHint(TerminalEndNotice.REMOTE_ENDED, endedInBackground = true, hostEligible = true))
        assertFalse(shouldOfferTmuxHint(TerminalEndNotice.TARGET_CHANGED, endedInBackground = true, hostEligible = true))
        assertFalse(shouldOfferTmuxHint(TerminalEndNotice.LEFT_TMUX, endedInBackground = true, hostEligible = true))
        assertFalse(shouldOfferTmuxHint(TerminalEndNotice.DISCONNECTED, endedInBackground = false, hostEligible = true))
        assertFalse(shouldOfferTmuxHint(TerminalEndNotice.DISCONNECTED, endedInBackground = true, hostEligible = false))
    }

    @Test fun tmuxHintShownOnceWhenSeenAndEditsWithoutClosingSession() {
        val tmuxHintText = app.getString(R.string.session_tmux_hint)
        val editLabel = app.getString(R.string.action_edit_host)
        var closeCalls = 0
        var editClosingCalls = 0
        var editKeepingCalls = 0

        @Composable
        fun bar(
            notice: TerminalEndNotice = TerminalEndNotice.DISCONNECTED,
            connectFailed: Boolean = false,
            endedInBackground: Boolean = true,
            endedByRestraint: Boolean = false,
            ignoringBattery: Boolean = true,
            hostEligible: Boolean = true,
            recovery: NetworkRecovery? = null,
        ) {
            TerminalEndBar(
                sessionKey = "s1",
                endNotice = notice,
                ground = Color.Black,
                horizontalCutout = WindowInsets(0, 0, 0, 0),
                connectFailed = connectFailed,
                endedInBackground = endedInBackground,
                endedByRestraint = endedByRestraint,
                ignoringBatteryOptimizations = ignoringBattery,
                hostEligibleForTmuxHint = hostEligible,
                recoveryAction = recovery,
                recoveryHostId = "h1",
                canCreateTmux = false,
                onClose = { closeCalls++ },
                onEditHost = { editClosingCalls++ },
                onEditHostKeepingSession = { editKeepingCalls++ },
                onOpenTmux = {},
                onNewTmux = {},
                onRecover = {},
                onAllowBackground = {},
                onReconnect = {},
            )
        }

        // Connect failure and normal exit never show the tmux hint or consume the one-time slot.
        render({ bar(notice = TerminalEndNotice.CONNECTION_FAILED, connectFailed = true, endedInBackground = false, recovery = NetworkRecovery(RecoveryKind.EDIT_HOST)) }) { nodes ->
            assertEquals(0, nodesWithText(nodes, tmuxHintText).size)
            assertFalse(BackgroundKeepalive.wasTmuxHintExplained(app))
        }
        render({ bar(notice = TerminalEndNotice.CONNECTION_ENDED, endedInBackground = false) }) { nodes ->
            assertEquals(0, nodesWithText(nodes, tmuxHintText).size)
            assertEquals(0, nodesWithText(nodes, editLabel).size)
            assertFalse(BackgroundKeepalive.wasTmuxHintExplained(app))
        }

        // Offscreen does not count as seen.
        render({ Box(Modifier.offset(y = 5_000.dp)) { bar() } }) { nodes ->
            assertEquals(1, nodesWithText(nodes, tmuxHintText).size)
            assertFalse(BackgroundKeepalive.wasTmuxHintExplained(app))
        }

        // Visible: shows hint + Edit host, records seen, and Edit host uses the non-closing callback.
        render({ bar() }) { nodes ->
            assertEquals(1, nodesWithText(nodes, tmuxHintText).size)
            assertTrue(BackgroundKeepalive.wasTmuxHintExplained(app))
            val editButton = nodes.firstOrNull { node ->
                node.config.getOrNull(SemanticsActions.OnClick) != null &&
                    node.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == editLabel }
            }
            assertNotNull("expected clickable Edit host button", editButton)
            assertEquals(true, editButton!!.config[SemanticsActions.OnClick].action?.invoke())
            assertEquals(1, editKeepingCalls)
            assertEquals(0, editClosingCalls)
            assertEquals(0, closeCalls)
        }

        // Second time: neither hint text nor Edit host button appears.
        render({ bar() }) { nodes ->
            assertEquals(0, nodesWithText(nodes, tmuxHintText).size)
            assertEquals(0, nodesWithText(nodes, editLabel).size)
        }
    }

    @Test fun restraintAndTmuxHintAppearTogetherInOrderAndWrapActionsRightAligned() {
        val restraintText = app.getString(R.string.session_restrained)
        val tmuxHintText = app.getString(R.string.session_tmux_hint)
        val closeLabel = app.getString(R.string.action_close)
        val batteryLabel = app.getString(R.string.action_allow_background)
        val editLabel = app.getString(R.string.action_edit_host)
        val reconnectLabel = app.getString(R.string.reconnect)

        render({
            Box(Modifier.width(260.dp)) {
                TerminalEndBar(
                    sessionKey = "s-both",
                    endNotice = TerminalEndNotice.DISCONNECTED,
                    ground = Color.Black,
                    horizontalCutout = WindowInsets(0, 0, 0, 0),
                    connectFailed = false,
                    endedInBackground = true,
                    endedByRestraint = true,
                    ignoringBatteryOptimizations = false,
                    hostEligibleForTmuxHint = true,
                    recoveryAction = null,
                    recoveryHostId = "h1",
                    canCreateTmux = false,
                    onClose = {},
                    onEditHost = {},
                    onEditHostKeepingSession = {},
                    onOpenTmux = {},
                    onNewTmux = {},
                    onRecover = {},
                    onAllowBackground = {},
                    onReconnect = {},
                )
            }
        }) { nodes ->
            val restraintNode = nodesWithText(nodes, restraintText).single()
            val tmuxNode = nodesWithText(nodes, tmuxHintText).single()
            assertTrue("restraint note must precede tmux hint", restraintNode.boundsInRoot.top < tmuxNode.boundsInRoot.top)

            val closeNode = nodesWithText(nodes, closeLabel).single()
            val batteryNode = nodesWithText(nodes, batteryLabel).single()
            val editNode = nodesWithText(nodes, editLabel).single()
            val reconnectNode = nodesWithText(nodes, reconnectLabel).single()

            // Four buttons on a 260dp container wrap onto multiple rows without overlapping, and stay right-aligned.
            val buttonNodes = listOf(closeNode, batteryNode, editNode, reconnectNode)
            val rows = buttonNodes.groupBy { Math.round(it.boundsInRoot.top) }
            assertTrue("expected buttons to wrap onto at least 2 rows at 260dp", rows.size >= 2)
            val containerRight = buttonNodes.maxOf { it.boundsInRoot.right }
            rows.values.forEach { row ->
                val rowRight = row.maxOf { it.boundsInRoot.right }
                assertTrue("wrapped button row must align to end (rowRight=$rowRight, containerRight=$containerRight)", containerRight - rowRight <= 24f)
            }
        }
    }
}
