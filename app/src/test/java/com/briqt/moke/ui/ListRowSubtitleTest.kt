package com.briqt.moke.ui

import android.app.Application
import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.BroadcastFrameClock
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Recomposer
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Modifier
import androidx.compose.ui.node.RootForTest
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.core.view.allViews
import com.briqt.moke.ui.theme.MokeTheme
import java.time.Duration
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class, qualifiers = "w411dp-h914dp")
class ListRowSubtitleTest {

    // Horizontal chrome around ListRow's text Column when trailing is empty:
    // RowPad (14dp) + RowIcon (20dp) + RowIconTextGap (14dp) + Column end (4dp) + Row end (2dp) = 54dp.
    private val rowChrome = 54.dp

    private fun render(
        fontScale: Float = 1f,
        content: @Composable () -> Unit,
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
                    val base = LocalDensity.current
                    CompositionLocalProvider(LocalDensity provides Density(base.density, fontScale = fontScale)) {
                        MokeTheme { content() }
                    }
                }
            }
            activity.setContentView(composeView)
            repeat(6) {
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
            check(collect(root.semanticsOwner.unmergedRootSemanticsNode))
        } finally {
            recomposer.cancel()
            recomposerScope.cancel()
            controller.pause().stop().destroy()
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(100))
        }
    }

    private fun textNodes(nodes: List<SemanticsNode>): List<Pair<String, SemanticsNode>> =
        nodes.flatMap { node ->
            node.config.getOrNull(SemanticsProperties.Text).orEmpty().map { it.text to node }
        }

    private fun layoutOf(node: SemanticsNode): TextLayoutResult {
        val results = mutableListOf<TextLayoutResult>()
        val ok = node.config.getOrNull(SemanticsActions.GetTextLayoutResult)?.action?.invoke(results)
        assertEquals("expected text layout result", true, ok)
        return results.single()
    }

    @Composable
    private fun RowWithColumnPx(columnPx: Int, subtitle: String?, kept: String?) {
        val colDp = with(LocalDensity.current) { columnPx.toDp() }
        Box(Modifier.fillMaxSize()) {
            Box(Modifier.width(rowChrome + colDp)) {
                ListRow(
                    title = "work",
                    subtitle = subtitle,
                    kept = kept,
                    mark = {},
                    onClick = {},
                )
            }
        }
    }

    @Test fun normalWidthMatchesOriginalAndNarrowWidthEllipsizesKept() {
        var fullSubW = 0
        var fullSufW = 0
        render(content = {
            val measurer = rememberTextMeasurer()
            val style = MaterialTheme.typography.bodyMedium
            fullSubW = measurer.measure("/home/dev/project", style, maxLines = 1, softWrap = false).size.width
            fullSufW = measurer.measure(" · 2 windows", style, maxLines = 1, softWrap = false).size.width
            RowWithColumnPx(fullSubW + fullSufW + 40, subtitle = "/home/dev/project", kept = "2 windows")
        }) { nodes ->
            val texts = textNodes(nodes)
            val sub = texts.single { it.first == "/home/dev/project" }.second
            val kept = texts.single { it.first == " · 2 windows" }.second
            assertTrue("subtitle fits whole at normal width", sub.boundsInRoot.width >= fullSubW.toFloat())
            assertTrue("kept suffix fits whole at normal width", kept.boundsInRoot.width >= fullSufW.toFloat())
            assertFalse(layoutOf(sub).isLineEllipsized(0))
            assertFalse(layoutOf(kept).isLineEllipsized(0))
        }

        val longKept = "Подключена в другом месте"
        var fullLongSufW = 0
        render(fontScale = 1.3f, content = {
            val measurer = rememberTextMeasurer()
            val style = MaterialTheme.typography.bodyMedium
            fullLongSufW = measurer.measure(" · $longKept", style, maxLines = 1, softWrap = false).size.width
            RowWithColumnPx((fullLongSufW - 6).coerceAtLeast(4), subtitle = "/home/dev", kept = longKept)
        }) { nodes ->
            val keptNode = textNodes(nodes).single { it.first == " · $longKept" }.second
            val keptLayout = layoutOf(keptNode)
            assertFalse("kept must not soft-wrap onto a clipped second line", keptLayout.layoutInput.softWrap)
            assertEquals("narrow kept must ellipsize instead of clipping", TextOverflow.Ellipsis, keptLayout.layoutInput.overflow)
            assertTrue("narrow kept must stay within the constrained row width", keptNode.boundsInRoot.width < fullLongSufW.toFloat())
        }
    }
}
