package com.briqt.moke.ui

import android.app.Application
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.PathParser
import androidx.compose.ui.graphics.vector.VectorGroup
import androidx.compose.ui.graphics.vector.VectorPath
import androidx.compose.ui.unit.dp
import com.briqt.moke.ui.theme.MokeIcons
import java.lang.reflect.Modifier
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class MokeIconsTest {
    private fun Rect.expandToInclude(other: Rect) =
        Rect(minOf(left, other.left), minOf(top, other.top), maxOf(right, other.right), maxOf(bottom, other.bottom))

    private fun collectPaths(group: VectorGroup): List<VectorPath> = buildList {
        for (node in group) {
            when (node) {
                is VectorPath -> add(node)
                is VectorGroup -> addAll(collectPaths(node))
            }
        }
    }

    @Test
    fun allIconsBuildWithNonEmptyPaths() {
        val getters = MokeIcons::class.java.declaredMethods
            .filter {
                Modifier.isPublic(it.modifiers) &&
                    it.name.startsWith("get") &&
                    it.parameterCount == 0 &&
                    it.returnType == ImageVector::class.java
            }
            .sortedBy { it.name }

        val lazyDelegates = MokeIcons::class.java.declaredFields.count { it.name.endsWith("\$delegate") }
        assertTrue("Expected MokeIcons to declare icons", getters.isNotEmpty())
        assertEquals("Every lazy icon property should have a getter", lazyDelegates, getters.size)

        val expectedAutoMirrored = setOf(
            "ArrowBack",
            "Backspace",
            "InsertDriveFile",
            "KeyboardArrowRight",
            "KeyboardReturn",
            "KeyboardTab",
            "LastPage",
            "Login",
            "NoteAdd",
            "OpenInNew",
            "Redo",
            "Send",
            "ShortText",
            "Sort",
            "Undo",
            "WrapText",
        )

        for (getter in getters) {
            val name = getter.name.removePrefix("get")
            val vector = getter.invoke(MokeIcons) as ImageVector
            assertEquals("$name defaultWidth", 24.dp, vector.defaultWidth)
            assertEquals("$name defaultHeight", 24.dp, vector.defaultHeight)
            // Nothing outside of this is drawn.
            for (path in collectPaths(vector.root)) {
                val drawn = PathParser().addPathNodes(path.pathData).toPath().getBounds().translate(vector.root.first().let { it as VectorGroup }.let { Offset(it.translationX, it.translationY) })
                val room = Rect(-4f, -4f, vector.viewportWidth + 4f, vector.viewportHeight + 4f)
                assertEquals("$name is cut off: $drawn", room, room.expandToInclude(drawn))
            }
            assertEquals("$name autoMirror", name in expectedAutoMirrored, vector.autoMirror)

            val paths = collectPaths(vector.root)
            assertTrue("$name should have at least one path", paths.isNotEmpty())
            assertTrue("$name paths should be non-empty", paths.all { it.pathData.isNotEmpty() })
        }
    }

    @Test
    fun everyExtraKeyIconResolvesToNonEmptyVector() {
        for (icon in ExtraKeyIcon.entries) {
            val paths = collectPaths(icon.imageVector().root)
            assertFalse("${icon.name} should have paths", paths.isEmpty())
            assertTrue("${icon.name} pathData should be non-empty", paths.all { it.pathData.isNotEmpty() })
        }
    }
}
