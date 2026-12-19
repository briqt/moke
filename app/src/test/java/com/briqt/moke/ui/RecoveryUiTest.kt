// Copyright (C) 2026 Moke contributors
// SPDX-License-Identifier: GPL-3.0-or-later

package com.briqt.moke.ui

import android.app.Application
import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.Composable
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Modifier
import androidx.compose.ui.node.RootForTest
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.core.view.allViews
import androidx.test.core.app.ApplicationProvider
import com.briqt.moke.R
import com.briqt.moke.data.AuthType
import com.briqt.moke.data.Host
import com.briqt.moke.data.KeyEntry
import com.briqt.moke.data.ListState
import com.briqt.moke.data.StoreFailure
import com.briqt.moke.data.StoreResult
import com.briqt.moke.data.summary
import com.briqt.moke.net.NetworkRecovery
import com.briqt.moke.net.RecoveryKind
import com.briqt.moke.terminal.PreviewTransport
import com.briqt.moke.terminal.TerminalController
import com.termux.terminal.TerminalSession
import com.termux.view.TerminalView
import java.time.Duration
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowChoreographer

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class RecoveryUiTest {
    private val app = ApplicationProvider.getApplicationContext<Application>()

    private fun nodes(node: SemanticsNode): List<SemanticsNode> = listOf(node) + node.children.flatMap(::nodes)
    private fun SemanticsNode.text() = config.getOrNull(SemanticsProperties.Text)?.firstOrNull()?.text

    private fun screen(
        content: @Composable () -> Unit,
        submit: Boolean = false,
        check: (List<SemanticsNode>) -> Unit,
    ) {
        ShadowChoreographer.setPaused(true)
        ShadowChoreographer.setFrameDelay(Duration.ofMillis(16))
        val activity = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        try {
            activity.get().setContent(content = content)
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(500))
            val root = activity.get().window.decorView.allViews.filterIsInstance<RootForTest>().single()
            fun rendered(): List<SemanticsNode> {
                // Allow asynchronous loads and the subsequent scaffold layout to complete.
                repeat(8) {
                    Snapshot.sendApplyNotifications()
                    shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(32))
                    root.measureAndLayoutForTest()
                }
                root.updateSemanticsForTest()
                return nodes(root.semanticsOwner.unmergedRootSemanticsNode)
            }
            if (submit) {
                val save = rendered().single { node ->
                    SemanticsActions.OnClick in node.config && nodes(node).any { it.text() == app.getString(R.string.action_save) }
                }
                assertTrue(save.config[SemanticsActions.OnClick].action!!.invoke())
            }
            check(rendered())
        } finally {
            activity.pause().stop().destroy()
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(50))
        }
    }

    @Test fun engineInitializationFailureRemainsVisibleWhenReturningToTheTerminal() {
        val controller = TerminalController(app)
        // A terminal that never started reports the failure the way a failed engine does.
        val preview = PreviewTransport(app)
        val session = TerminalSession(preview, 200, controller, preview)
        try {
            session.onEngineFailure()
            shadowOf(Looper.getMainLooper()).idle()
            val view = TerminalView(app, null)
            screen({ TerminalCanvas(view, controller, Modifier) }) { all ->
                val message = all.single { it.text() == app.getString(R.string.terminal_engine_error) }
                assertTrue(message.size.width > 0 && message.size.height > 0)
            }
        } finally {
            session.dispose()
        }
    }

    @Test fun viewerHasOneWorkingRetryAlongsideOnlyDistinctCorrections() {
        for (kind in listOf(null, RecoveryKind.RETRY, RecoveryKind.EDIT_HOST, RecoveryKind.LOGIN_NETWORK, RecoveryKind.EDIT_NETWORK)) {
            val recovery = kind?.let { NetworkRecovery(it) }
            var retries = 0
            var correction: NetworkRecovery? = null
            screen({
                ViewerErrorState("error", "current", recovery, { retries++ }, { correction = it })
            }) { all ->
                val buttons = all.filter { SemanticsActions.OnClick in it.config }
                val correcting = kind != null && kind != RecoveryKind.RETRY
                assertEquals(if (correcting) 2 else 1, buttons.size)
                val retry = buttons.single { button -> nodes(button).any { it.text() == app.getString(R.string.action_retry) } }
                assertTrue(retry.config[SemanticsActions.OnClick].action!!.invoke())
                assertEquals(1, retries)
                assertEquals(null, correction)
                if (correcting) {
                    assertTrue(buttons.single { it !== retry }.config[SemanticsActions.OnClick].action!!.invoke())
                    assertEquals(recovery, correction)
                }
            }
        }
    }

    @Test fun deletedRecordsOfferOnlyBackWhileStorageErrorsAllowRetry() {
        for (failure in listOf(StoreFailure.MISSING, StoreFailure.UNREADABLE, StoreFailure.IO)) {
            screen({
                EditorRecord<String>("record", R.string.host_edit_title, { StoreResult.Failed(failure) }, {}) {
                    error("Unavailable record")
                }
            }) { all ->
                assertTrue("$failure: " + all.mapNotNull { it.text() }, all.any { it.text() == app.getString(storeFailureMessage(failure)) })
                assertEquals(failure != StoreFailure.MISSING, all.any { it.text() == app.getString(R.string.action_retry) })
                assertTrue(all.any { it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains(app.getString(R.string.action_back)) == true })
            }
        }
    }

    @Test fun unavailableNetworkAndSharedKeyStoreEachHaveOneExplanation() {
        val jump = Host(authType = AuthType.KEY, keyId = "key", networkId = "network")
        for (jumpId in listOf("", jump.id)) {
            screen({
                HostEditScreen(
                    initial = Host(authType = AuthType.KEY, keyId = "key", networkId = "network", jumpHostId = jumpId),
                    allHosts = listOf(jump.summary()), onSave = { error("Unexpected save") }, onCancel = {},
                    keyState = ListState.Unreadable, networkState = ListState.Unreadable,
                )
            }) { all ->
                val labels = all.mapNotNull { it.text() }
                assertEquals(1, labels.count { it == app.getString(R.string.keys_unreadable) })
                assertEquals(1, labels.count { it == app.getString(R.string.networks_unreadable) })
            }
        }
    }

    @Test fun failedKeySaveShowsOneStorageDiagnostic() {
        screen({
            KeyEditScreen(
                initial = KeyEntry(name = "item", publicKey = "public"),
                createMode = KeyCreateMode.IMPORT,
                keys = emptyList(),
                onSave = { _, _ -> StoreResult.Failed(StoreFailure.IO) },
                onDelete = { error("Unexpected delete") },
                onClose = { error("Unexpected close") },
            )
        }, submit = true) { all ->
            val labels = all.mapNotNull { it.text() }
            assertEquals(1, labels.count { it == app.getString(R.string.store_failure_io) })
            assertTrue(labels.none { it.contains(app.getString(R.string.store_save_failed)) })
        }
    }

    @Test fun onlyAnotherHostIsLabeledAsAJumpHost() {
        val edit = NetworkRecovery(RecoveryKind.EDIT_HOST)
        assertEquals(R.string.action_edit_host, recoveryActionLabel(edit, "current"))
        assertEquals(R.string.action_edit_host, recoveryActionLabel(edit.copy(targetHostId = "current"), "current"))
        assertEquals(R.string.action_edit_jump_host, recoveryActionLabel(edit.copy(targetHostId = "jump"), "current"))
    }
}
