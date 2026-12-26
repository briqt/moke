package com.briqt.moke.ui

import android.app.Application
import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.compose.runtime.BroadcastFrameClock
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Recomposer
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.node.RootForTest
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.unit.Density
import androidx.core.view.allViews
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import androidx.test.core.app.ApplicationProvider
import java.time.Duration
import org.robolectric.shadows.ShadowDialog
import com.briqt.moke.R
import com.briqt.moke.core.uniffi.SessionCloseAction
import com.briqt.moke.data.KeyboardMode
import com.briqt.moke.data.RemoteCloseAction
import com.briqt.moke.data.SettingsStore
import com.briqt.moke.sync.PrefValue
import com.briqt.moke.terminal.TmuxBinding
import com.briqt.moke.terminal.TmuxClient
import com.briqt.moke.terminal.TmuxClientId
import com.briqt.moke.terminal.TmuxObservation
import com.briqt.moke.terminal.TmuxOwnerProof
import com.briqt.moke.terminal.TmuxPhase
import com.briqt.moke.terminal.TmuxPresence
import com.briqt.moke.terminal.TmuxProbeKind
import com.briqt.moke.terminal.TmuxScope
import com.briqt.moke.terminal.TmuxServerId
import com.briqt.moke.terminal.TmuxSession
import com.briqt.moke.terminal.TmuxSnapshot
import com.briqt.moke.terminal.TmuxUiState
import com.briqt.moke.terminal.ref
import com.briqt.moke.ui.theme.MokeTheme
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class, qualifiers = "w360dp-h640dp")
class RemoteCloseChoiceTest {
    @get:Rule val tmp = TemporaryFolder()
    private val app = ApplicationProvider.getApplicationContext<Application>()

    private val scope = TmuxScope("ssh:h1", "conn-1")
    private val owner = TmuxOwnerProof("nonce-1", 10L, 1000L, 100L, "/dev/pts/1")
    private val server = TmuxServerId(20L, 200L, "/tmp/tmux-1000/default", "boot-1", 200L, 1L, 2L)
    private val soloSession = TmuxSession("$1", "work", 1, 1, 1000L)
    private val client = TmuxClientId(30L, 300L, "/dev/pts/2")
    private val binding = TmuxBinding(scope, owner, client, soloSession.ref(server))

    private fun readyWithClients(clients: Int = 1, generation: Long = 1L): TmuxUiState {
        val session = soloSession.copy(clients = clients)
        val obs = TmuxObservation(
            TmuxProbeKind.READY,
            owner,
            server,
            listOf(session),
            listOf(TmuxClient(client, session.id, session.created)),
            "tmux-256color",
        )
        return TmuxUiState(
            phase = TmuxPhase.READY,
            sessions = listOf(session),
            snapshot = TmuxSnapshot(scope, generation, obs, verified = true),
            canManage = true,
            canCreate = true,
            presence = TmuxPresence.Attached(binding),
            lastBinding = binding,
        )
    }

    private fun readyAlone(): TmuxUiState = readyWithClients(clients = 1, generation = 1L)

    private fun withUi(content: @Composable () -> Unit, block: (pump: () -> List<SemanticsNode>) -> Unit) {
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
                setContent(content)
            }
            activity.setContentView(composeView)
            fun pump(): List<SemanticsNode> {
                repeat(8) {
                    Snapshot.sendApplyNotifications()
                    frameNanos += 16_000_000L
                    frameClock.sendFrame(frameNanos)
                    shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(16))
                    val w = ShadowDialog.getLatestDialog()?.takeIf { it.isShowing }?.window ?: activity.window
                    w.decorView.allViews.filterIsInstance<RootForTest>().singleOrNull()?.measureAndLayoutForTest()
                }
                val window = ShadowDialog.getLatestDialog()?.takeIf { it.isShowing }?.window ?: activity.window
                val root = window.decorView.allViews.filterIsInstance<RootForTest>().single()
                root.measureAndLayoutForTest()
                root.updateSemanticsForTest()
                fun collect(node: SemanticsNode): List<SemanticsNode> = listOf(node) + node.children.flatMap(::collect)
                return collect(root.semanticsOwner.rootSemanticsNode)
            }
            pump()
            block(::pump)
        } finally {
            recomposer.cancel()
            recomposerScope.cancel()
            controller.pause().stop().destroy()
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(100))
        }
    }

    private fun nodesWithText(nodes: List<SemanticsNode>, text: String): List<SemanticsNode> =
        nodes.filter { node ->
            node.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == text }
        }

    private fun inMemoryStore(): DataStore<Preferences> = object : DataStore<Preferences> {
        override val data = MutableStateFlow(emptyPreferences())
        override suspend fun updateData(transform: suspend (t: Preferences) -> Preferences): Preferences {
            val next = transform(data.value)
            data.value = next
            return next
        }
    }

    @Test fun autoEndEntersWorkingStateOnceAndClosesOnSuccess() {
        val state = readyAlone()
        val target = freezeSessionCloseTarget(state, "work", "SSH · dev@host", observeCurrent = true, autoEnd = true)
        val gate = CompletableDeferred<Boolean>()
        var endCalls = 0
        var lastOnlyIfAlone: Boolean? = null
        var disconnected = 0
        var dismissed = 0

        try {
            withUi({
                MokeTheme {
                    SessionCloseDialog(
                        target = target,
                        state = state,
                        onDisconnect = { disconnected++ },
                        onEnd = { _, onlyIfAlone ->
                            endCalls++
                            lastOnlyIfAlone = onlyIfAlone
                            gate.await()
                        },
                        onDismiss = { dismissed++ },
                    )
                }
            }) { pump ->
                val workingNodes = pump()

                // Immediately in working state while remote call is in flight.
                assertEquals(1, endCalls)
                assertEquals(true, lastOnlyIfAlone)
                assertEquals(0, disconnected)
                val workingBtn = nodesWithText(workingNodes, app.getString(R.string.action_working)).singleOrNull()
                assertNotNull("expected Working… button while ending", workingBtn)
                assertTrue(workingBtn!!.config.contains(SemanticsProperties.Disabled))
                val cancelBtn = nodesWithText(workingNodes, app.getString(R.string.action_cancel)).single()
                assertTrue(cancelBtn.config.contains(SemanticsProperties.Disabled))

                // Attempting to click the working button a second time does not start a second remote end.
                val clicked = workingBtn.config.getOrNull(SemanticsActions.OnClick)?.action?.invoke()
                pump()
                assertEquals(1, endCalls)
                assertTrue(clicked != null || workingBtn.config.contains(SemanticsProperties.Disabled))

                // Remote ACK arrives -> local session closes.
                gate.complete(true)
                pump()
                assertEquals(1, endCalls)
                assertEquals(1, disconnected)
                assertEquals(0, dismissed)
            }
        } finally {
            gate.cancel()
        }
    }

    @Test fun autoEndFailureStaysInDialogWithMessageAndDoesNotSilentlyDisconnect() {
        val state = readyAlone()
        val target = freezeSessionCloseTarget(state, "work", "SSH · dev@host", observeCurrent = true, autoEnd = true)
        val gate = CompletableDeferred<Boolean>()
        var endCalls = 0
        var disconnected = 0
        var dismissed = 0

        try {
            withUi({
                MokeTheme {
                    SessionCloseDialog(
                        target = target,
                        state = state,
                        onDisconnect = { disconnected++ },
                        onEnd = { _, onlyIfAlone ->
                            assertTrue(onlyIfAlone)
                            endCalls++
                            gate.await()
                        },
                        onDismiss = { dismissed++ },
                    )
                }
            }) { pump ->
                pump()
                assertEquals(1, endCalls)

                // Remote end fails -> dialog stays open with failure message, no auto-retry, no silent disconnect.
                gate.complete(false)
                val nodes = pump()

                assertEquals(1, endCalls)
                assertEquals(0, disconnected)
                assertEquals(0, dismissed)

                assertEquals(1, nodesWithText(nodes, app.getString(R.string.tmux_action_failed)).size)
                val cancelBtn = nodesWithText(nodes, app.getString(R.string.action_cancel)).single()
                assertFalse("Cancel should be re-enabled after failure", cancelBtn.config.contains(SemanticsProperties.Disabled))
                val disconnectBtn = nodesWithText(nodes, app.getString(R.string.session_disconnect)).single()
                assertFalse("Disconnect should be available after failure", disconnectBtn.config.contains(SemanticsProperties.Disabled))
            }
        } finally {
            gate.cancel()
        }
    }

    @Test fun doubleTapOnSlowNetworkStartsRemoteEndOnlyOnce() {
        val state = readyAlone()
        val gate = CompletableDeferred<Boolean>()
        var endCalls = 0
        var closeTarget by mutableStateOf<SessionCloseTarget?>(null)
        fun requestClose() {
            if (closeTarget != null) return
            when (sessionCloseAction(state, confirmClose = true, remoteClose = RemoteCloseAction.END, observeCurrent = true, alive = true)) {
                SessionCloseAction.END_REMOTE ->
                    closeTarget = freezeSessionCloseTarget(state, "work", "SSH · dev@host", observeCurrent = true, autoEnd = true)
                else -> error("expected END_REMOTE")
            }
        }

        try {
            withUi({
                MokeTheme {
                    closeTarget?.let { target ->
                        SessionCloseDialog(
                            target = target,
                            state = state,
                            onDisconnect = { closeTarget = null },
                            onEnd = { _, _ ->
                                endCalls++
                                gate.await()
                            },
                            onDismiss = { closeTarget = null },
                        )
                    }
                }
            }) { pump ->
                // Rapid double invocation before and after composition settles.
                requestClose()
                requestClose()
                pump()
                requestClose()
                pump()

                assertEquals(1, endCalls)
                gate.complete(true)
                pump()
                assertEquals(1, endCalls)
                assertEquals(null, closeTarget)
            }
        } finally {
            gate.cancel()
        }
    }

    @Test fun settingsRowStacksValueAndCarmineWarningWithoutOverlapAtMaxFontScale() {
        withUi({
            val current = LocalDensity.current
            CompositionLocalProvider(LocalDensity provides Density(current.density, fontScale = 2.0f)) {
                MokeTheme {
                    TerminalSettingsScreen(
                        keyboardMode = KeyboardMode.SECURE,
                        tmuxScrollSetup = true,
                        keepScreenOn = true,
                        backgroundWakeLock = true,
                        confirmClose = true,
                        remoteCloseAction = RemoteCloseAction.END,
                        autoTrustNewHostKey = false,
                        terminalAlerts = true,
                        extraKeysLayout = "",
                        onOpenExtraKeys = {},
                        onTerminalAlerts = {},
                        onKeyboardMode = {},
                        onTmuxScrollSetup = {},
                        onKeepScreenOn = {},
                        onBackgroundWakeLock = {},
                        onConfirmClose = {},
                        onRemoteCloseAction = {},
                        onAutoTrustNewHostKey = {},
                        onBack = {},
                    )
                }
            }
        }) { pump ->
            val nodes = pump()
            val titleNode = nodesWithText(nodes, app.getString(R.string.menu_remote_close_action)).single()
            val valueNode = nodesWithText(nodes, app.getString(R.string.remote_close_end)).single()
            val warnNode = nodesWithText(nodes, app.getString(R.string.remote_close_end_warning)).single()

            assertTrue(
                "value should sit below title at large font scale (title=${titleNode.boundsInRoot}, value=${valueNode.boundsInRoot})",
                titleNode.boundsInRoot.bottom <= valueNode.boundsInRoot.top + 1f,
            )
            assertTrue(
                "warning should sit below value at large font scale (value=${valueNode.boundsInRoot}, warn=${warnNode.boundsInRoot})",
                valueNode.boundsInRoot.bottom <= warnNode.boundsInRoot.top + 1f,
            )
        }
    }

    @Test fun settingsBackupRoundTripAndCompatibilityWithOlderBackups(): Unit = runBlocking {
        withTimeout(5000) {
            val store = SettingsStore(tmp.root, inMemoryStore())
            assertEquals(RemoteCloseAction.ASK, store.remoteCloseAction.first())

            store.setRemoteCloseAction(RemoteCloseAction.END)
            assertEquals(RemoteCloseAction.END, store.remoteCloseAction.first())
            val exported = store.exportSyncable()
            assertEquals(PrefValue.S("END"), exported["remote_close_action"])

            // Restoring into a fresh store preserves the setting.
            val fresh = SettingsStore(tmp.root, inMemoryStore())
            fresh.importSyncable(exported)
            assertEquals(RemoteCloseAction.END, fresh.remoteCloseAction.first())

            // Restoring an older backup without the key resets to default ASK.
            fresh.importSyncable(emptyMap())
            assertEquals(RemoteCloseAction.ASK, fresh.remoteCloseAction.first())

            // Restoring a backup with an unknown extra key (as older app sees new keys) or bad value never fails.
            fresh.importSyncable(mapOf(
                "remote_close_action" to PrefValue.S("FUTURE_MODE"),
                "unknown_newer_setting" to PrefValue.S("abc"),
            ))
            assertEquals(RemoteCloseAction.ASK, fresh.remoteCloseAction.first())

            // Wrong type is ignored without throwing.
            fresh.importSyncable(mapOf("remote_close_action" to PrefValue.B(true)))
            assertEquals(RemoteCloseAction.ASK, fresh.remoteCloseAction.first())
        }
    }

    @Test fun manualEndButtonDoubleTapStartsRemoteEndOnlyOnce() {
        val state = readyAlone()
        val target = freezeSessionCloseTarget(state, "work", "SSH · dev@host", observeCurrent = true, autoEnd = false)
        val gate = CompletableDeferred<Boolean>()
        var endCalls = 0
        val onlyIfAloneArgs = mutableListOf<Boolean>()
        var disconnected = 0

        try {
            withUi({
                MokeTheme {
                    SessionCloseDialog(
                        target = target,
                        state = state,
                        onDisconnect = { disconnected++ },
                        onEnd = { _, onlyIfAlone ->
                            endCalls++
                            onlyIfAloneArgs.add(onlyIfAlone)
                            gate.await()
                        },
                        onDismiss = {},
                    )
                }
            }) { pump ->
                val nodes = pump()
                val endBtn = nodesWithText(nodes, app.getString(R.string.tmux_kill)).single()
                assertEquals(true, endBtn.config[SemanticsActions.OnClick].action?.invoke())
                // Invoke the same action again before composition even ticks.
                assertEquals(true, endBtn.config[SemanticsActions.OnClick].action?.invoke())
                pump()

                assertEquals(1, endCalls)
                assertEquals(listOf(false), onlyIfAloneArgs)
                assertEquals(0, disconnected)
                gate.complete(true)
                pump()
                assertEquals(1, endCalls)
                assertEquals(1, disconnected)
            }
        } finally {
            gate.cancel()
        }
    }

    @Test fun autoEndBlockedByAnotherClientTurnsIntoAskDialogAndTracksLiveClientCount() {
        val initial = readyWithClients(clients = 1, generation = 1L)
        var liveState by mutableStateOf(initial)
        val target = freezeSessionCloseTarget(initial, "work", "SSH · dev@host", observeCurrent = true, autoEnd = true)
        val autoGate = CompletableDeferred<Boolean>()
        val manualGate = CompletableDeferred<Boolean>()
        val calls = mutableListOf<Pair<String, Boolean>>()
        var disconnected = 0

        try {
            withUi({
                MokeTheme {
                    SessionCloseDialog(
                        target = target,
                        state = liveState,
                        onDisconnect = { disconnected++ },
                        onEnd = { selection, onlyIfAlone ->
                            calls.add(selection.session.id to onlyIfAlone)
                            if (onlyIfAlone) autoGate.await() else manualGate.await()
                        },
                        onDismiss = {},
                    )
                }
            }) { pump ->
                pump()
                assertEquals(listOf("$1" to true), calls)

                // Kernel delivered fresh observation showing a second client before declining auto-end.
                liveState = readyWithClients(clients = 2, generation = 2L)
                autoGate.complete(false)
                val askNodes = pump()

                assertEquals(0, disconnected)
                assertEquals(
                    "Should show other-client warning without an error note",
                    1,
                    nodesWithText(askNodes, app.resources.getQuantityString(R.plurals.tmux_close_other_clients, 1, 1)).size,
                )
                assertEquals(
                    "Should not show action failure when blocked by another client",
                    0,
                    nodesWithText(askNodes, app.getString(R.string.tmux_action_failed)).size,
                )
                val cancelBtn = nodesWithText(askNodes, app.getString(R.string.action_cancel)).single()
                assertFalse(cancelBtn.config.contains(SemanticsProperties.Disabled))
                val disconnectBtn = nodesWithText(askNodes, app.getString(R.string.session_disconnect)).single()
                assertFalse(disconnectBtn.config.contains(SemanticsProperties.Disabled))
                val endBtn = nodesWithText(askNodes, app.getString(R.string.tmux_kill)).single()
                assertFalse(endBtn.config.contains(SemanticsProperties.Disabled))

                // While dialog stays open, a third client attaches -> live count updates from 1 to 2.
                liveState = readyWithClients(clients = 3, generation = 3L)
                val updatedNodes = pump()
                assertEquals(
                    1,
                    nodesWithText(updatedNodes, app.resources.getQuantityString(R.plurals.tmux_close_other_clients, 2, 2)).size,
                )
                assertEquals(0, nodesWithText(updatedNodes, app.getString(R.string.tmux_action_failed)).size)

                // Other clients later detach -> warning clears without raising a spurious failure banner.
                liveState = readyWithClients(clients = 1, generation = 4L)
                val aloneAgainNodes = pump()
                assertEquals(0, nodesWithText(aloneAgainNodes, app.getString(R.string.tmux_action_failed)).size)

                // User explicitly confirms ending the original frozen session.
                val endBtnAfter = nodesWithText(aloneAgainNodes, app.getString(R.string.tmux_kill)).single()
                assertEquals(true, endBtnAfter.config[SemanticsActions.OnClick].action?.invoke())
                pump()
                assertEquals(listOf("$1" to true, "$1" to false), calls)

                manualGate.complete(true)
                pump()
                assertEquals(1, disconnected)
            }
        } finally {
            autoGate.cancel()
            manualGate.cancel()
        }
    }

    @Test fun switchingSessionOnSameConnectionKeepsOriginalFrozenTarget() {
        val initial = readyWithClients(clients = 1, generation = 1L)
        val otherSession = TmuxSession("$2", "deploy", 1, 3, 2000L)
        val switchedBinding = TmuxBinding(scope, owner, client, otherSession.ref(server))
        val originalWithAnotherClient = soloSession.copy(clients = 2)
        val switchedState = TmuxUiState(
            phase = TmuxPhase.READY,
            sessions = listOf(originalWithAnotherClient, otherSession),
            snapshot = TmuxSnapshot(
                scope,
                2L,
                TmuxObservation(
                    TmuxProbeKind.READY,
                    owner,
                    server,
                    listOf(originalWithAnotherClient, otherSession),
                    listOf(TmuxClient(client, otherSession.id, otherSession.created)),
                    "tmux-256color",
                ),
                verified = true,
            ),
            canManage = true,
            canCreate = true,
            presence = TmuxPresence.Attached(switchedBinding),
            lastBinding = switchedBinding,
        )

        var liveState by mutableStateOf(initial)
        val target = freezeSessionCloseTarget(initial, "work", "SSH · dev@host", observeCurrent = true, autoEnd = true)
        val autoGate = CompletableDeferred<Boolean>()
        val manualGate = CompletableDeferred<Boolean>()
        val endedTargets = mutableListOf<Pair<String, Boolean>>()

        try {
            withUi({
                MokeTheme {
                    SessionCloseDialog(
                        target = target,
                        state = liveState,
                        onDisconnect = {},
                        onEnd = { selection, onlyIfAlone ->
                            endedTargets.add("${selection.session.id}:${selection.session.name}" to onlyIfAlone)
                            if (onlyIfAlone) autoGate.await() else manualGate.await()
                        },
                        onDismiss = {},
                    )
                }
            }) { pump ->
                pump()
                assertEquals(listOf("$1:work" to true), endedTargets)

                // Connection switches to "$2" ("deploy") before auto-end finishes.
                liveState = switchedState
                autoGate.complete(false)
                val nodes = pump()

                // Dialog must keep displaying original frozen session "work", never "deploy",
                // and read otherClients from "$1"'s row (1 other client, not "$2"'s 2).
                assertEquals(1, nodesWithText(nodes, "work").size)
                assertEquals(0, nodesWithText(nodes, "deploy").size)
                assertEquals(
                    1,
                    nodesWithText(nodes, app.resources.getQuantityString(R.plurals.tmux_close_other_clients, 1, 1)).size,
                )

                // Manual End still submits the original frozen "$1:work" selection.
                val endBtn = nodesWithText(nodes, app.getString(R.string.tmux_kill)).single()
                assertEquals(true, endBtn.config[SemanticsActions.OnClick].action?.invoke())
                pump()
                assertEquals(listOf("$1:work" to true, "$1:work" to false), endedTargets)
                manualGate.complete(false)
                pump()
            }
        } finally {
            autoGate.cancel()
            manualGate.cancel()
        }
    }

    @Test fun selectionDialogOffersRefreshWhenProbeUnavailableAndRecoversAfterRefresh() {
        val initial = readyAlone()
        val offlineMessage = app.getString(R.string.tmux_control_unavailable)
        val offlineState = initial.copy(
            phase = TmuxPhase.ERROR,
            canManage = false,
            message = offlineMessage,
            snapshot = initial.snapshot?.copy(verified = false),
        )
        var liveState by mutableStateOf(offlineState)
        val target = freezeSessionCloseTarget(initial, "work", "mosh · dev@host", observeCurrent = true, autoEnd = false)
        var refreshes = 0

        withUi({
            MokeTheme {
                SessionCloseDialog(
                    target = target,
                    state = liveState,
                    onDisconnect = {},
                    onEnd = { _, _ -> false },
                    onDismiss = {},
                    onRefresh = {
                        refreshes++
                        liveState = liveState.copy(refreshing = true)
                    },
                )
            }
        }) { pump ->
            val offlineNodes = pump()
            assertEquals(1, nodesWithText(offlineNodes, offlineMessage).size)
            val endBtn = nodesWithText(offlineNodes, app.getString(R.string.tmux_kill)).single()
            assertTrue("End remote session must stay disabled when canManage is false", endBtn.config.contains(SemanticsProperties.Disabled))
            val refreshBtn = nodesWithText(offlineNodes, app.getString(R.string.action_refresh)).singleOrNull()
            assertNotNull("expected Refresh button when probe failed with a known selection", refreshBtn)
            assertFalse("Refresh should be enabled when idle", refreshBtn!!.config.contains(SemanticsProperties.Disabled))

            // Tapping Refresh invokes onRefresh and disables Refresh while refreshing.
            assertEquals(true, refreshBtn.config[SemanticsActions.OnClick].action?.invoke())
            val refreshingNodes = pump()
            assertEquals(1, refreshes)
            val refreshingBtn = nodesWithText(refreshingNodes, app.getString(R.string.action_refresh)).single()
            assertTrue("Refresh should be disabled while refreshing", refreshingBtn.config.contains(SemanticsProperties.Disabled))

            // Once refresh succeeds, Refresh hides and End remote session re-enables.
            liveState = readyAlone()
            val recoveredNodes = pump()
            assertEquals(0, nodesWithText(recoveredNodes, app.getString(R.string.action_refresh)).size)
            val endRecovered = nodesWithText(recoveredNodes, app.getString(R.string.tmux_kill)).single()
            assertFalse("End remote session should re-enable once canManage is true", endRecovered.config.contains(SemanticsProperties.Disabled))
        }
    }

    @Test fun autoEndOfflineFailureOffersRefreshAndClearsStaleFailureAfterRecovery() {
        val initial = readyAlone()
        val offlineMessage = app.getString(R.string.tmux_control_unavailable)
        var liveState by mutableStateOf(initial)
        val target = freezeSessionCloseTarget(initial, "work", "mosh · dev@host", observeCurrent = true, autoEnd = true)
        val gate = CompletableDeferred<Boolean>()
        var refreshes = 0

        try {
            withUi({
                MokeTheme {
                    SessionCloseDialog(
                        target = target,
                        state = liveState,
                        onDisconnect = {},
                        onEnd = { _, _ -> gate.await() },
                        onDismiss = {},
                        onRefresh = {
                            refreshes++
                            liveState = readyAlone()
                        },
                    )
                }
            }) { pump ->
                // While submitting, Refresh is not shown even if kernel sets busy/!canManage.
                liveState = initial.copy(busy = true, canManage = false)
                val workingNodes = pump()
                assertEquals(0, nodesWithText(workingNodes, app.getString(R.string.action_refresh)).size)

                // Auto-end fails because the device went offline.
                liveState = initial.copy(phase = TmuxPhase.ERROR, busy = false, canManage = false, message = offlineMessage)
                gate.complete(false)
                val failedNodes = pump()
                val refreshBtn = nodesWithText(failedNodes, app.getString(R.string.action_refresh)).singleOrNull()
                assertNotNull("expected Refresh after offline auto-end failure", refreshBtn)
                assertTrue(nodesWithText(failedNodes, app.getString(R.string.tmux_kill)).single().config.contains(SemanticsProperties.Disabled))

                // Refresh recovers -> error banner clears instead of falling back to generic failure.
                assertEquals(true, refreshBtn!!.config[SemanticsActions.OnClick].action?.invoke())
                val recoveredNodes = pump()
                assertEquals(1, refreshes)
                assertEquals(0, nodesWithText(recoveredNodes, offlineMessage).size)
                assertEquals(0, nodesWithText(recoveredNodes, app.getString(R.string.tmux_action_failed)).size)
                assertEquals(0, nodesWithText(recoveredNodes, app.getString(R.string.action_refresh)).size)
                assertFalse(nodesWithText(recoveredNodes, app.getString(R.string.tmux_kill)).single().config.contains(SemanticsProperties.Disabled))
            }
        } finally {
            gate.cancel()
        }
    }

    @Test fun plainSessionAndHealthySelectionDoNotShowRefreshWhileUnknownDoes() {
        val healthy = readyAlone()
        val healthyTarget = freezeSessionCloseTarget(healthy, "work", "SSH · dev@host", observeCurrent = true)
        withUi({
            MokeTheme {
                SessionCloseDialog(healthyTarget, healthy, onDisconnect = {}, onEnd = { _, _ -> false }, onDismiss = {}, onRefresh = {})
            }
        }) { pump ->
            assertEquals(0, nodesWithText(pump(), app.getString(R.string.action_refresh)).size)
        }

        val plainTarget = SessionCloseTarget("host", "SSH · dev@host", selection = null, otherClients = 0, unknown = false)
        withUi({
            MokeTheme {
                SessionCloseDialog(plainTarget, TmuxUiState(), onDisconnect = {}, onEnd = { _, _ -> false }, onDismiss = {}, onRefresh = {})
            }
        }) { pump ->
            assertEquals(0, nodesWithText(pump(), app.getString(R.string.action_refresh)).size)
        }

        val unknownTarget = SessionCloseTarget("host", "mosh · dev@host", selection = null, otherClients = 0, unknown = true)
        var unknownRefreshes = 0
        withUi({
            MokeTheme {
                SessionCloseDialog(
                    unknownTarget,
                    TmuxUiState(phase = TmuxPhase.ERROR, message = app.getString(R.string.tmux_control_unavailable)),
                    onDisconnect = {},
                    onEnd = { _, _ -> false },
                    onDismiss = {},
                    onRefresh = { unknownRefreshes++ },
                )
            }
        }) { pump ->
            val refreshBtn = nodesWithText(pump(), app.getString(R.string.action_refresh)).single()
            assertEquals(true, refreshBtn.config[SemanticsActions.OnClick].action?.invoke())
            assertEquals(1, unknownRefreshes)
        }
    }
}
