package com.briqt.moke.ui

import android.app.Application
import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.offset
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.node.RootForTest
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import com.briqt.moke.R
import com.briqt.moke.terminal.BackgroundKeepalive
import org.junit.Assert.assertEquals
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

    /** How many notes [content] has, and whether that used up the one time it is said. */
    private fun shown(content: @Composable () -> Unit): Pair<Int, Boolean> {
        val window = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        try {
            lateinit var root: RootForTest
            window.get().setContent {
                root = LocalView.current as RootForTest
                content()
            }
            shadowOf(Looper.getMainLooper()).idle()
            fun all(node: SemanticsNode): List<SemanticsNode> = listOf(node) + node.children.flatMap(::all)
            val notes = all(root.semanticsOwner.rootSemanticsNode).count { node ->
                node.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == app.getString(R.string.session_restrained) }
            }
            return notes to BackgroundKeepalive.wasRestraintExplained(app)
        } finally {
            window.pause().stop().destroy()
        }
    }

    @Test fun itIsSaidUntilItWasSeenOnce() {
        assertEquals("outside the window", 1 to false, shown { Box(Modifier.offset(y = 5_000.dp)) { RestraintNote() } })
        assertEquals("two at a time", 1 to true, shown { Column { RestraintNote(); RestraintNote() } })
        assertEquals("seen before", 0 to true, shown { RestraintNote() })
    }
}
