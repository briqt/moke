package com.briqt.moke.ui

import android.graphics.Typeface
import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.compose.runtime.BroadcastFrameClock
import androidx.compose.runtime.Recomposer
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.node.RootForTest
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.core.view.allViews
import androidx.test.core.app.ApplicationProvider
import com.briqt.moke.MokeApplication
import com.briqt.moke.R
import com.briqt.moke.data.Host
import com.briqt.moke.data.KeyboardMode
import com.briqt.moke.data.NetworkEntry
import com.briqt.moke.data.StoreResult.Saved
import com.briqt.moke.data.summary
import com.briqt.moke.net.NetworkRecovery
import com.briqt.moke.net.RecoveryKind
import com.briqt.moke.terminal.TermSession
import com.briqt.moke.ui.theme.MokeTheme
import java.time.Duration
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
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
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(
    sdk = [36],
    application = MokeApplication::class,
    shadows = [PreviewTestStorage::class, PreviewTestShell::class],
    qualifiers = "w411dp-h914dp",
)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class TerminalConnectRecoveryTest {

    private val app = ApplicationProvider.getApplicationContext<MokeApplication>()
    private val host = Host(label = "Lab", host = "server.example", username = "u", port = 2222)
    private val network = NetworkEntry(id = "net-1", name = "Corp").summary()
    private lateinit var ts: TermSession

    @Before fun open(): Unit = runBlocking {
        app.maintenance?.join()
        assertTrue(app.kernelStores.putHost(host, false) is Saved)
        ts = app.sessions.open(host.summary(), networkEpoch = 0)
    }

    @After fun finish() = finishTerminalApplication(timeoutMs = 20_000L)

    private fun renderTerminal(
        onRecover: (NetworkRecovery) -> Unit = {},
        check: (List<SemanticsNode>) -> Unit,
    ) {
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        val activity = controller.get()
        val frameClock = BroadcastFrameClock()
        val recomposerScope = CoroutineScope(Dispatchers.Main.immediate + frameClock)
        val recomposer = Recomposer(recomposerScope.coroutineContext)
        var frameNanos = 1_000_000L
        try {
            recomposerScope.launch { recomposer.runRecomposeAndApplyChanges() }
            val composeView = ComposeView(activity).apply {
                setParentCompositionContext(recomposer)
                setContent {
                    MokeTheme {
                        TerminalScreen(
                            ts = ts,
                            primaryFontId = "",
                            fallbackFontId = "",
                            fontSizeSp = 14f,
                            lineSpacing = 1f,
                            letterSpacing = 0f,
                            cursorStyle = 0,
                            cursorBlink = false,
                            schemeId = "",
                            extraKeysVisible = false,
                            extraKeysLayout = "",
                            keyboardMode = KeyboardMode.entries.first(),
                            confirmClose = false,
                            keepScreenOn = false,
                            resolveTypeface = { _, _ -> Typeface.MONOSPACE },
                            onBack = {},
                            onReconnect = {},
                            onClose = {},
                            onEditHost = {},
                            onFontSize = {},
                            onKeyboardMode = {},
                            onToggleExtraKeys = {},
                            onOpenPanel = {},
                            onOpenRemote = {},
                            onTmuxRefresh = {},
                            onTmuxNew = { false },
                            canPreviewPath = false,
                            onPreviewPath = { _, _, _ -> },
                            attachmentUploads = app.sessions.attachmentUploads,
                            onPickAttachments = {},
                            onRecover = onRecover,
                        )
                    }
                }
            }
            activity.setContentView(composeView)
            repeat(8) {
                Snapshot.sendApplyNotifications()
                frameNanos += 16_000_000L
                frameClock.sendFrame(frameNanos)
                shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(16))
                activity.window.decorView.allViews.filterIsInstance<RootForTest>().singleOrNull()?.measureAndLayoutForTest()
            }
            val root = activity.window.decorView.allViews.filterIsInstance<RootForTest>().single()
            root.measureAndLayoutForTest()
            root.updateSemanticsForTest()
            fun collect(node: SemanticsNode): List<SemanticsNode> = listOf(node) + node.children.flatMap(::collect)
            check(collect(root.semanticsOwner.rootSemanticsNode))
        } finally {
            recomposer.cancel()
            recomposerScope.cancel()
            controller.pause().stop().destroy()
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(100))
        }
    }

    private fun clickableWithText(nodes: List<SemanticsNode>, text: String): SemanticsNode? {
        fun hasText(node: SemanticsNode): Boolean =
            node.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == text } ||
                node.children.any(::hasText)
        return nodes.lastOrNull { SemanticsActions.OnClick in it.config && hasText(it) }
    }

    @Test fun retryConnectFailureFallsBackToEditHostOrLoginNetwork() {
        ts.recovery.value = NetworkRecovery(RecoveryKind.RETRY)
        ts.loginNetwork.value = null
        ts.session.onProjectedEnd(-1)

        var recovered: NetworkRecovery? = null
        renderTerminal(onRecover = { recovered = it }) { nodes ->
            assertNull("must not duplicate Retry next to Reconnect", clickableWithText(nodes, app.getString(R.string.action_retry)))
            assertNotNull(clickableWithText(nodes, app.getString(R.string.reconnect)))
            val editBtn = clickableWithText(nodes, app.getString(R.string.action_edit_host))
            assertNotNull("connect failure with generic RETRY must offer Edit host", editBtn)
            assertEquals(true, editBtn!!.config[SemanticsActions.OnClick].action?.invoke())
            assertEquals(NetworkRecovery(RecoveryKind.EDIT_HOST), recovered)
        }

        ts.loginNetwork.value = network
        recovered = null
        renderTerminal(onRecover = { recovered = it }) { nodes ->
            val loginBtn = clickableWithText(nodes, app.getString(R.string.action_login))
            assertNotNull("loginNetwork must take precedence over Edit host when recovery is RETRY", loginBtn)
            assertNull(clickableWithText(nodes, app.getString(R.string.action_edit_host)))
            assertEquals(true, loginBtn!!.config[SemanticsActions.OnClick].action?.invoke())
            assertEquals(NetworkRecovery(RecoveryKind.LOGIN_NETWORK, network), recovered)
        }
    }

    @Test fun specificConnectFailureRecoveriesStayAheadOfEditHost() {
        ts.session.onProjectedEnd(-1)
        ts.loginNetwork.value = null

        val cases = listOf(
            NetworkRecovery(RecoveryKind.LOGIN_NETWORK, network) to R.string.action_login,
            NetworkRecovery(RecoveryKind.VIEW_NETWORK, network) to R.string.action_view_network,
            NetworkRecovery(RecoveryKind.EDIT_NETWORK, network) to R.string.action_edit_network,
            NetworkRecovery(RecoveryKind.EDIT_HOST, targetHostId = "jump-1") to R.string.action_edit_jump_host,
            NetworkRecovery(RecoveryKind.USE_SSH) to R.string.action_use_ssh,
        )
        for ((recovery, expectedLabelRes) in cases) {
            ts.recovery.value = recovery
            var recovered: NetworkRecovery? = null
            renderTerminal(onRecover = { recovered = it }) { nodes ->
                val btn = clickableWithText(nodes, app.getString(expectedLabelRes))
                assertNotNull("expected ${app.getString(expectedLabelRes)} for $recovery", btn)
                assertNull("must not replace $recovery with generic Edit host", clickableWithText(nodes, app.getString(R.string.action_edit_host)))
                assertEquals(true, btn!!.config[SemanticsActions.OnClick].action?.invoke())
                assertEquals(recovery, recovered)
            }
        }
    }

    @Test fun disconnectedSessionDoesNotOfferEditHost() {
        ts.session.onProjectedEnd(1)
        ts.loginNetwork.value = null

        for (recovery in listOf(null, NetworkRecovery(RecoveryKind.RETRY))) {
            ts.recovery.value = recovery
            renderTerminal { nodes ->
                assertNull(
                    "disconnected session ($recovery) must not offer Edit host",
                    clickableWithText(nodes, app.getString(R.string.action_edit_host)),
                )
                assertNotNull(clickableWithText(nodes, app.getString(R.string.reconnect)))
            }
        }
    }
}
