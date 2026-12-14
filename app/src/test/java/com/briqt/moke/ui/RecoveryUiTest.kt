// Copyright (C) 2026 Moke contributors
// SPDX-License-Identifier: GPL-3.0-or-later

package com.briqt.moke.ui

import android.app.Application
import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.Composable
import androidx.compose.ui.node.RootForTest
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.core.view.allViews
import androidx.test.core.app.ApplicationProvider
import com.briqt.moke.R
import com.briqt.moke.net.NetworkRecovery
import com.briqt.moke.net.RecoveryKind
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

    private fun screen(content: @Composable () -> Unit, check: (List<SemanticsNode>) -> Unit) {
        ShadowChoreographer.setPaused(true)
        ShadowChoreographer.setFrameDelay(Duration.ofMillis(16))
        val activity = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        try {
            activity.get().setContent(content = content)
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(500))
            val root = activity.get().window.decorView.allViews.filterIsInstance<RootForTest>().single()
            root.measureAndLayoutForTest()
            root.updateSemanticsForTest()
            check(nodes(root.semanticsOwner.unmergedRootSemanticsNode))
        } finally {
            activity.pause().stop().destroy()
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(50))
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

    @Test fun onlyAnotherHostIsLabeledAsAJumpHost() {
        val edit = NetworkRecovery(RecoveryKind.EDIT_HOST)
        assertEquals(R.string.action_edit_host, recoveryActionLabel(edit, "current"))
        assertEquals(R.string.action_edit_host, recoveryActionLabel(edit.copy(targetHostId = "current"), "current"))
        assertEquals(R.string.action_edit_jump_host, recoveryActionLabel(edit.copy(targetHostId = "jump"), "current"))
    }
}
