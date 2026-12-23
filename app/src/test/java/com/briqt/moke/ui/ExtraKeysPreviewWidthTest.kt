package com.briqt.moke.ui

import android.app.Application
import android.graphics.Insets
import android.os.Looper
import android.view.WindowInsets
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.systemBars
import androidx.compose.material3.Scaffold
import androidx.compose.runtime.Composable
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Modifier
import androidx.compose.ui.node.RootForTest
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import com.briqt.moke.terminal.Modifiers
import com.briqt.moke.ui.theme.MokeTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** The settings show the bar as it is in the terminal, also next to a cutout and in a short window. */
@RunWith(RobolectricTestRunner::class)
class ExtraKeysPreviewWidthTest {
    @Test @Config(sdk = [36], application = Application::class, qualifiers = "w640dp-h360dp-land-mdpi")
    fun shortWindow() = sameEdges()

    @Test @Config(sdk = [36], application = Application::class, qualifiers = "w700dp-h600dp-mdpi")
    fun windowThatPinsThePreview() = sameEdges()

    private fun sameEdges() {
        // As the terminal page has it.
        val terminal = edges("") {
            Scaffold(contentWindowInsets = androidx.compose.foundation.layout.WindowInsets.systemBars) { padding ->
                Column(Modifier.fillMaxSize().padding(padding).consumeWindowInsets(padding)) {
                    ExtraKeys(ExtraKeyLayout.rows(""), Modifiers(), onKey = {}, onToggleMod = {}, onHoldMod = {}, onAction = {})
                }
            }
        }
        assertEquals(3, terminal.size)
        assertTrue("$terminal", terminal.first().first >= CUTOUT)
        assertEquals(terminal, edges("Row 1, ") { ExtraKeysSettingsScreen(stored = "", onChange = {}, onBack = {}) })
    }

    /** The left and right edges of the first three keys, whose names start with [prefix]. */
    private fun edges(prefix: String, content: @Composable () -> Unit): List<Pair<Float, Float>> {
        val window = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        try {
            lateinit var root: RootForTest
            window.get().setContent {
                root = LocalView.current as RootForTest
                MokeTheme(content = content)
            }
            shadowOf(Looper.getMainLooper()).idle()
            window.get().window.decorView.dispatchApplyWindowInsets(WindowInsets.Builder()
                .setInsets(WindowInsets.Type.statusBars(), Insets.of(0, 24, 0, 0))
                .setInsets(WindowInsets.Type.displayCutout(), Insets.of(CUTOUT, 0, 0, 0))
                .build())
            Snapshot.sendApplyNotifications()
            shadowOf(Looper.getMainLooper()).idle()
            fun all(node: SemanticsNode): List<SemanticsNode> = listOf(node) + node.children.flatMap(::all)
            return all(root.semanticsOwner.rootSemanticsNode).mapNotNull { node ->
                val name = node.config.getOrNull(SemanticsProperties.ContentDescription)?.firstOrNull().orEmpty()
                val key = name.substringAfterLast(": ")
                if (name.startsWith(prefix) && key in setOf("ESC", "CTRL", "ALT")) node.boundsInRoot.run { left to right } else null
            }
        } finally {
            window.pause().stop().destroy()
        }
    }

    private companion object { const val CUTOUT = 48 }
}
