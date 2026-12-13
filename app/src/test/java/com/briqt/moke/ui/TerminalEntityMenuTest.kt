package com.briqt.moke.ui

import android.content.res.Configuration
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.height
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.node.RootForTest
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.unit.IntSize
import java.time.Duration
import java.util.Locale
import android.app.Application
import android.content.Intent
import android.os.Looper
import android.os.SystemClock
import android.view.InputDevice
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.BroadcastFrameClock
import androidx.compose.runtime.Recomposer
import androidx.compose.runtime.snapshots.Snapshot
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.unit.dp
import com.briqt.moke.ui.theme.MokeTheme
import org.robolectric.Robolectric
import org.robolectric.Shadows
import com.briqt.moke.R
import com.briqt.moke.core.uniffi.ForwardEndpoint
import com.briqt.moke.core.uniffi.GridSpan
import com.briqt.moke.core.uniffi.LinkCandidate
import com.briqt.moke.core.uniffi.PathTarget
import com.briqt.moke.core.uniffi.SelectionStamp
import com.briqt.moke.core.uniffi.TextAction
import com.briqt.moke.core.uniffi.TextEntity
import com.briqt.moke.core.uniffi.TextHit
import com.briqt.moke.terminal.linkChoices
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class TerminalEntityMenuTest {
    private val stamp = SelectionStamp("s", 1, false, 0, 1, 0, 1)
    private val span = listOf(GridSpan(0, 0, 10))
    private val linkActions = listOf(TextAction.OPEN, TextAction.COPY_LINK, TextAction.SHARE, TextAction.PASTE)

    private fun link(
        url: String,
        forward: ForwardEndpoint? = null,
        actions: List<TextAction> = linkActions,
        candidates: List<LinkCandidate> = emptyList(),
        joins: List<UInt> = candidates.map { it.url.length.toUInt() },
        mayBeCut: Boolean = false,
        needsConfirm: Boolean = false,
        spans: List<GridSpan> = span,
    ) = TextHit(
        stamp,
        spans,
        url,
        TextEntity.URL,
        null,
        url,
        forward,
        actions,
        joins.isNotEmpty(),
        candidates,
        joins,
        mayBeCut,
        needsConfirm,
    )

    @Test fun linksOpenInTheSystemBrowserOnly() {
        val intent = checkNotNull(browserIntent("https://example.org/a?b=c#d"))
        assertEquals(Intent.ACTION_VIEW, intent.action)
        assertTrue(intent.hasCategory(Intent.CATEGORY_BROWSABLE))
        assertEquals("https://example.org/a?b=c#d", intent.dataString)
        assertNull(intent.`package`)
        assertNull(intent.component)
        assertTrue(browserIntent("HTTP://EXAMPLE.ORG/") != null)
        for (bad in listOf("ftp://example.org/", "javascript:alert(1)", "file:///etc/hosts", "https://", "intent://x#Intent;end")) {
            assertNull(bad, browserIntent(bad))
        }
    }

    @Test fun shareSendsThePlainText() {
        val chooser = shareTextIntent("https://example.org/")
        assertEquals(Intent.ACTION_CHOOSER, chooser.action)
        @Suppress("DEPRECATION")
        val send = chooser.getParcelableExtra<Intent>(Intent.EXTRA_INTENT)!!
        assertEquals(Intent.ACTION_SEND, send.action)
        assertEquals("text/plain", send.type)
        assertEquals("https://example.org/", send.getStringExtra(Intent.EXTRA_TEXT))
    }

    @Test fun linkMenuShowsTheChosenAddressSpansAndActions() {
        val wholeSpans = listOf(GridSpan(1, 10, 53), GridSpan(2, 0, 4))
        val firstSpans = listOf(GridSpan(1, 10, 53))
        val whole = "https://docs.example.org/guides/getting-started"
        val first = LinkCandidate("https://docs.example.org/guides/getting-sta", null, firstSpans, linkActions)
        val hit = link(whole, candidates = listOf(first), spans = wholeSpans)
        assertEquals(whole, entityMenuTitle(hit, 0))
        assertEquals(first.url, entityMenuTitle(hit, 1))
        assertEquals(wholeSpans, hit.linkChoices[0].spans)
        assertEquals(firstSpans, hit.linkChoices[1].spans)
        assertEquals(listOf(TextAction.OPEN, TextAction.COPY_LINK, TextAction.SHARE), entityMenuActions(hit, 0, alive = true))
        assertEquals(listOf(TextAction.OPEN, TextAction.COPY_LINK, TextAction.SHARE), entityMenuActions(hit, 1, alive = true))

        // Certain single-candidate homepage URL: no segmented selector, no hint, immediate 1-tap actions.
        val homepage = link("https://docs.example.org")
        assertEquals(0, entityMenuInitialChoice(homepage))
        val homeState = entityMenuPresentation(homepage, choice = 0, confirmed = false, alive = true)
        assertFalse(homeState.showSegmentedChoices)
        assertNull(homeState.hintRes)
        assertFalse(homeState.showConfirmToOpen)
        assertEquals(listOf(TextAction.COPY_LINK, TextAction.SHARE, TextAction.OPEN), homeState.visibleActions)

        val local = link(
            "http://localhost:5173/",
            ForwardEndpoint("localhost", 5173u),
            listOf(TextAction.FORWARD_OPEN, TextAction.COPY_LINK, TextAction.SHARE, TextAction.PASTE),
        )
        assertEquals(listOf(TextAction.FORWARD_OPEN, TextAction.COPY_LINK, TextAction.SHARE), entityMenuActions(local, 0, alive = true))
        assertEquals(listOf(TextAction.COPY_LINK), entityMenuActions(local, 0, alive = false))
    }

    @Test fun copyOnlyLinksEnableOneTapCopyWithoutFakeChipsOrShare() {
        val copyOnly = listOf(TextAction.COPY_LINK, TextAction.PASTE)
        val cutHost = link("https://docs.example.org", actions = copyOnly, mayBeCut = true)
        assertEquals(0, entityMenuInitialChoice(cutHost))
        assertEquals(listOf(TextAction.COPY_LINK), entityMenuActions(cutHost, 0, alive = true))
        val cutHostState = entityMenuPresentation(cutHost, choice = 0, confirmed = false, alive = true)
        assertFalse(cutHostState.showSegmentedChoices)
        assertEquals(R.string.link_incomplete_copy_hint, cutHostState.hintRes)
        assertFalse(cutHostState.showConfirmToOpen)
        assertEquals(listOf(TextAction.COPY_LINK), cutHostState.visibleActions)
        assertEquals(0, cutHostState.actionChoiceIndex)

        val unforwardable = link("http://127.0.0.1:8080/", ForwardEndpoint("127.0.0.1", 8080u), actions = copyOnly)
        assertEquals(0, entityMenuInitialChoice(unforwardable))
        val unforwardableState = entityMenuPresentation(unforwardable, choice = 0, confirmed = false, alive = true)
        assertNull(unforwardableState.hintRes)
        assertEquals(listOf(TextAction.COPY_LINK), unforwardableState.visibleActions)

        val copyCandidate = LinkCandidate("http://127.0.0.1:8080", ForwardEndpoint("127.0.0.1", 8080u), span, copyOnly)
        val joined = link("http://127.0.0.1:8080/app", ForwardEndpoint("127.0.0.1", 8080u), actions = copyOnly, candidates = listOf(copyCandidate))
        assertEquals(listOf(TextAction.COPY_LINK), entityMenuActions(joined, 0, alive = true))
        assertEquals(listOf(TextAction.COPY_LINK), entityMenuActions(joined, 1, alive = true))
    }

    @Test fun pathMenuShowsTheResolvedFile() {
        val relative = TextHit(
            stamp,
            span,
            "src/main.rs:12",
            TextEntity.RELATIVE_PATH,
            PathTarget("src/main.rs", 12u, null, "/work/demo/src/main.rs"),
            null,
            null,
            listOf(TextAction.PREVIEW, TextAction.COPY, TextAction.PASTE),
            false,
            emptyList(),
            emptyList(),
            false,
            false,
        )
        assertEquals("/work/demo/src/main.rs", entityMenuTitle(relative, 0))
        assertEquals(listOf(TextAction.PREVIEW, TextAction.COPY), entityMenuActions(relative, 0, alive = true))
        val state = entityMenuPresentation(relative, choice = 0, confirmed = false, alive = true)
        assertFalse(state.showSegmentedChoices)
        assertEquals(listOf(TextAction.COPY, TextAction.PREVIEW), state.visibleActions)

        val unknown = relative.copy(path = relative.path!!.copy(resolved = null), actions = listOf(TextAction.COPY, TextAction.PASTE))
        assertEquals("src/main.rs:12", entityMenuTitle(unknown, 0))
        assertEquals(listOf(TextAction.COPY), entityMenuActions(unknown, 0, alive = true))
    }

    @Test fun multiCandidateInferredJoinHidesEntityButtonsUntilACandidateIsChosen() {
        val whole = "https://example.org/a/very/long/address"
        val first = LinkCandidate("https://example.org/a", null, span, linkActions)
        val second = LinkCandidate("https://example.org/a/very/lo", null, span + GridSpan(1, 0, 10), linkActions)
        val hit = link(whole, candidates = listOf(first, second))
        assertEquals(-1, entityMenuInitialChoice(hit))
        assertEquals(listOf(whole, first.url, second.url), hit.linkChoices.map { it.url })

        // Unselected initial state: segmented selector shown, zero disabled entity buttons.
        val unselected = entityMenuPresentation(hit, choice = -1, confirmed = false, alive = true)
        assertTrue(unselected.showSegmentedChoices)
        assertEquals(R.string.link_join_hint, unselected.hintRes)
        assertTrue(unselected.visibleActions.isEmpty())
        assertFalse(unselected.showConfirmToOpen)

        // Picking a candidate reveals its enabled actions.
        val picked = entityMenuPresentation(hit, choice = 1, confirmed = false, alive = true)
        assertEquals(listOf(TextAction.COPY_LINK, TextAction.SHARE, TextAction.OPEN), picked.visibleActions)
        assertEquals(1, picked.actionChoiceIndex)

        val marked = androidx.compose.ui.text.SpanStyle(background = androidx.compose.ui.graphics.Color.Gray)
        val text = entityMenuText(hit, -1, marked)
        assertEquals(whole, text.text)
        assertEquals(listOf(first.url.length to second.url.length), text.spanStyles.map { it.start to it.end })
        assertTrue(entityMenuText(hit, 1, marked).spanStyles.isEmpty())
        assertEquals(second.url, entityMenuText(hit, 2, marked).text)
    }

    @Test fun singleCutOrAmbiguousAddressEnablesImmediateCopyAndTwoStepConfirmForOpen() {
        val cutPath = link("https://example.org/a/very/lo", mayBeCut = true)
        assertEquals(0, entityMenuInitialChoice(cutPath))
        val beforeCutConfirm = entityMenuPresentation(cutPath, choice = 0, confirmed = false, alive = true)
        assertFalse(beforeCutConfirm.showSegmentedChoices)
        assertEquals(R.string.link_cut_hint, beforeCutConfirm.hintRes)
        assertTrue(beforeCutConfirm.showConfirmToOpen)
        assertEquals(listOf(TextAction.COPY_LINK), beforeCutConfirm.visibleActions)

        val afterCutConfirm = entityMenuPresentation(cutPath, choice = 0, confirmed = true, alive = true)
        assertFalse(afterCutConfirm.showConfirmToOpen)
        assertEquals(listOf(TextAction.COPY_LINK, TextAction.SHARE, TextAction.OPEN), afterCutConfirm.visibleActions)

        val ambiguous = link("https://a.test/r?list=https://b.test/b+https://c.test/c", needsConfirm = true)
        val beforeAmbiguous = entityMenuPresentation(ambiguous, choice = 0, confirmed = false, alive = true)
        assertFalse(beforeAmbiguous.showSegmentedChoices)
        assertEquals(R.string.link_ambiguous_hint, beforeAmbiguous.hintRes)
        assertTrue(beforeAmbiguous.showConfirmToOpen)
        assertEquals(listOf(TextAction.COPY_LINK), beforeAmbiguous.visibleActions)
    }

    @Test fun menuAvoidsCoveringSelectionsInLowerViewport() {
        // Upper half of 24-row viewport -> anchor at bottom (`false`).
        assertFalse(entityMenuAnchorsTop(listOf(GridSpan(3, 0, 20)), topRow = 0, visibleRows = 24))
        assertFalse(entityMenuAnchorsTop(listOf(GridSpan(12, 0, 20)), topRow = 0, visibleRows = 24))

        // Lower portion of viewport (row >= 13 of 24) -> anchor at top (`true`) to avoid handles.
        assertTrue(entityMenuAnchorsTop(listOf(GridSpan(14, 10, 53), GridSpan(15, 0, 4)), topRow = 0, visibleRows = 24))
        assertTrue(entityMenuAnchorsTop(listOf(GridSpan(-2, 0, 20)), topRow = -20, visibleRows = 24))

        // Long link starting at row 0 with more room below than above stays at bottom.
        assertFalse(entityMenuAnchorsTop(listOf(GridSpan(0, 0, 40), GridSpan(14, 0, 10)), topRow = 0, visibleRows = 24))
    }

    @Test fun entityMenuSessionPreservesChoiceAndConfirmationAcrossScrollAndResetsOnNewInstance() {
        val wholeSpans = listOf(GridSpan(1, 10, 53), GridSpan(2, 0, 4))
        val firstSpans = listOf(GridSpan(1, 10, 53))
        val wholeUrl = "https://docs.example.org/guides/getting-started"
        val firstUrl = "https://docs.example.org/guides/getting-sta"
        val hitInitial = link(
            wholeUrl,
            candidates = listOf(LinkCandidate(firstUrl, null, firstSpans, linkActions)),
            spans = wholeSpans,
        )

        // Pick "First line only" (choice = 1), then scroll by 1 row (rows 1,2 -> 0,1; shift 0 -> 1).
        val session1 = EntityMenuSession(hitInitial)
        assertEquals(-1, session1.choice)
        assertEquals(wholeSpans, session1.activeSpans)
        session1.selectChoice(1)
        assertEquals(1, session1.choice)
        assertEquals(firstSpans, session1.activeSpans)

        val shiftedWholeSpans = listOf(GridSpan(0, 10, 53), GridSpan(1, 0, 4))
        val shiftedFirstSpans = listOf(GridSpan(0, 10, 53))
        val hitScrolled = hitInitial.copy(
            stamp = stamp.copy(shift = 1, version = 2),
            spans = shiftedWholeSpans,
            candidates = listOf(LinkCandidate(firstUrl, null, shiftedFirstSpans, linkActions)),
        )
        session1.syncHit(hitScrolled)
        assertEquals(1, session1.choice)
        assertEquals(shiftedFirstSpans, session1.activeSpans)
        assertEquals(firstUrl, entityMenuTitle(session1.hit, session1.choice))

        // Re-selecting the exact same stationary address creates a fresh session that does NOT inherit choice = 1.
        val session2 = EntityMenuSession(hitScrolled)
        assertEquals(-1, session2.choice)
        assertEquals(shiftedWholeSpans, session2.activeSpans)

        // Single needsConfirm address preserves confirmed = true across scroll, but resets on a fresh session
        // or when capability changes alter the offered action set.
        val ambiguous = link("a=b=https://docs.example.org", needsConfirm = true)
        val confirmSession1 = EntityMenuSession(ambiguous)
        assertFalse(confirmSession1.confirmed)
        confirmSession1.confirmAddress()
        assertTrue(confirmSession1.confirmed)
        confirmSession1.syncHit(ambiguous.copy(stamp = stamp.copy(shift = 2), spans = listOf(GridSpan(-2, 0, 10))))
        assertTrue(confirmSession1.confirmed)
        assertFalse(EntityMenuSession(ambiguous).confirmed)

        val downgraded = ambiguous.copy(actions = listOf(TextAction.COPY_LINK, TextAction.PASTE))
        confirmSession1.syncHit(downgraded)
        assertFalse(confirmSession1.confirmed)
    }

    private fun collectTaggedNodes(node: SemanticsNode, out: MutableMap<String, SemanticsNode>) {
        node.config.getOrNull(SemanticsProperties.TestTag)?.let { out[it] = node }
        for (child in node.children) {
            collectTaggedNodes(child, out)
        }
    }

    @Test fun compactViewportsIncluding140DpBoundaryKeepTitleCloseSegmentedAndActionButtonsNonZero() {
        val cases = listOf(
            Triple(135, 300, 1.0f),
            Triple(139, 300, 1.0f),
            Triple(140, 300, 1.0f),
            Triple(140, 300, 1.35f),
            Triple(141, 300, 1.0f),
            Triple(160, 320, 1.0f),
            Triple(200, 360, 1.0f),
        )
        for ((cardMaxDp, widthDp, fontScale) in cases) {
            val controller = Robolectric.buildActivity(ComponentActivity::class.java)
            val baseCtx = controller.get()
            baseCtx.resources.configuration.apply {
                setLocale(Locale.ENGLISH)
                this.fontScale = fontScale
            }
            val activity = controller.setup().get()
            val density = activity.resources.displayMetrics.density
            val widthPx = (widthDp * density).toInt()
            val heightPx = (cardMaxDp * density).toInt()

            val veryLongUrl = "https://docs.example.org/guides/" + "segment-with-long-query-value/".repeat(16)
            val firstRow = LinkCandidate("https://docs.example.org/guides/segment", null, span, linkActions)
            val multiHit = link(veryLongUrl, candidates = listOf(firstRow), spans = span + GridSpan(1, 0, 20))
            val session = EntityMenuSession(multiHit).apply { selectChoice(0) }
            var cardSize = IntSize.Zero
            var dismissed = 0
            val actionsTriggered = mutableListOf<Pair<TextAction, Int>>()

            val composeView = ComposeView(activity).apply {
                setContent {
                    MokeTheme(darkTheme = true) {
                        Box(modifier = Modifier.fillMaxSize()) {
                            EntityActionMenu(
                                session = session,
                                alive = true,
                                directoryUnknown = false,
                                canPaste = true,
                                announcesUpload = true,
                                onAction = { action, idx -> actionsTriggered += action to idx },
                                onDismiss = { dismissed++ },
                                modifier = Modifier
                                    .align(Alignment.TopCenter)
                                    .height(cardMaxDp.dp)
                                    .onSizeChanged { cardSize = it },
                            )
                        }
                    }
                }
            }
            activity.setContentView(composeView, FrameLayout.LayoutParams(widthPx, heightPx))
            composeView.measure(
                View.MeasureSpec.makeMeasureSpec(widthPx, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(heightPx, View.MeasureSpec.EXACTLY),
            )
            composeView.layout(0, 0, widthPx, heightPx)

            val label = "cardMaxDp=$cardMaxDp widthDp=$widthDp fontScale=$fontScale"
            assertTrue("$label cardSize=$cardSize", cardSize.width > 0 && cardSize.height in 1..heightPx)

            val root = composeView.getChildAt(0) as RootForTest
            val tagged = mutableMapOf<String, SemanticsNode>()
            collectTaggedNodes(root.semanticsOwner.unmergedRootSemanticsNode, tagged)

            val requiredTags = listOf(
                "entity_menu_title",
                "entity_menu_close",
                "entity_menu_choice_0",
                "entity_menu_choice_1",
                "entity_menu_paste",
                "entity_menu_action_COPY_LINK",
                "entity_menu_action_SHARE",
                "entity_menu_action_OPEN",
            )
            val minControlPx = (20 * density).toInt()
            for (tag in requiredTags) {
                val node = checkNotNull(tagged[tag]) { "$label missing tag $tag (found=${tagged.keys})" }
                assertTrue(
                    "$label tag=$tag size=${node.size}",
                    node.size.width > 0 && node.size.height >= minControlPx,
                )
            }

            // Close and Open semantic actions remain directly invocable.
            assertTrue(tagged.getValue("entity_menu_close").config[SemanticsActions.OnClick].action!!.invoke())
            assertEquals(label, 1, dismissed)
            assertTrue(tagged.getValue("entity_menu_action_OPEN").config[SemanticsActions.OnClick].action!!.invoke())
            assertEquals(label, listOf(TextAction.OPEN to 0), actionsTriggered)
            controller.pause().stop().destroy()
            Shadows.shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(50))
        }
    }

    @Test fun ultraShort96DpViewportWith68DpSearchBarKeepsPositiveCardBoundsAndScrollsToTouchClick() {
        assertEquals(10.dp, entityMenuSearchClearance(searchOpen = false, searchBarHeight = 68.dp, viewportHeight = 96.dp))
        assertEquals(88.dp, entityMenuSearchClearance(searchOpen = true, searchBarHeight = 68.dp, viewportHeight = 320.dp))
        assertEquals(10.dp, entityMenuSearchClearance(searchOpen = true, searchBarHeight = 68.dp, viewportHeight = 96.dp))

        for (anchorTop in listOf(true, false)) {
            val controller = Robolectric.buildActivity(ComponentActivity::class.java)
            controller.get().setTheme(android.R.style.Theme_DeviceDefault_NoActionBar)
            controller.get().resources.configuration.setLocale(Locale.ENGLISH)
            val activity = controller.setup().get()
            val density = activity.resources.displayMetrics.density
            val widthPx = (320 * density).toInt()
            val heightPx = (96 * density).toInt()

            val veryLongUrl = "https://docs.example.org/guides/" + "segment-with-long-query-value/".repeat(10)
            val firstRow = LinkCandidate("https://docs.example.org/guides/segment", null, span, linkActions)
            val multiHit = link(veryLongUrl, candidates = listOf(firstRow), spans = span + GridSpan(1, 0, 20))
            val session = EntityMenuSession(multiHit).apply { selectChoice(0) }
            var cardSize = IntSize.Zero
            val actionsTriggered = mutableListOf<Pair<TextAction, Int>>()
            val clearance = entityMenuSearchClearance(searchOpen = true, searchBarHeight = 68.dp, viewportHeight = 96.dp)

            val frameClock = BroadcastFrameClock()
            val recomposerScope = CoroutineScope(Dispatchers.Main.immediate + frameClock)
            val recomposer = Recomposer(recomposerScope.coroutineContext)
            recomposerScope.launch { recomposer.runRecomposeAndApplyChanges() }
            var frameNanos = 1_000_000L

            val composeView = ComposeView(activity).apply {
                setParentCompositionContext(recomposer)
                setContent {
                    MokeTheme(darkTheme = true) {
                        Box(modifier = Modifier.fillMaxSize()) {
                            // Simulated 68.dp search bar anchored at top (identical padding to TerminalScreen).
                            Box(
                                modifier = Modifier
                                    .align(Alignment.TopCenter)
                                    .padding(horizontal = 12.dp, vertical = 8.dp)
                                    .fillMaxWidth()
                                    .height(68.dp),
                            )
                            EntityActionMenu(
                                session = session,
                                alive = true,
                                directoryUnknown = false,
                                canPaste = true,
                                announcesUpload = true,
                                onAction = { action, idx -> actionsTriggered += action to idx },
                                onDismiss = {},
                                modifier = Modifier
                                    .align(if (anchorTop) Alignment.TopCenter else Alignment.BottomCenter)
                                    .padding(
                                        start = 12.dp,
                                        end = 12.dp,
                                        top = clearance,
                                        bottom = if (anchorTop) 8.dp else 12.dp,
                                    )
                                    .onSizeChanged { cardSize = it },
                            )
                        }
                    }
                }
            }
            activity.setContentView(composeView, FrameLayout.LayoutParams(widthPx, heightPx))
            val decor = activity.window.decorView
            fun advanceFrames(count: Int = 4) {
                repeat(count) {
                    Snapshot.sendApplyNotifications()
                    frameNanos += 16_000_000L
                    frameClock.sendFrame(frameNanos)
                    Shadows.shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(16))
                }
            }
            fun layoutPass() {
                advanceFrames(2)
                decor.measure(
                    View.MeasureSpec.makeMeasureSpec(widthPx, View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(heightPx + 200, View.MeasureSpec.EXACTLY),
                )
                decor.layout(0, 0, widthPx, heightPx + 200)
                advanceFrames(2)
            }
            layoutPass()

            // Clamped search clearance preserves ~74-78.dp of net card height inside the 96.dp viewport.
            assertTrue("anchorTop=$anchorTop cardSize=$cardSize", cardSize.height >= (70 * density).toInt())

            val root = composeView.getChildAt(0) as RootForTest
            fun taggedNodes(): Map<String, SemanticsNode> {
                val map = mutableMapOf<String, SemanticsNode>()
                collectTaggedNodes(root.semanticsOwner.unmergedRootSemanticsNode, map)
                return map
            }

            // Initially, header title and close button have positive clipped visible rectangles inside [0, heightPx].
            val initial = taggedNodes()
            val closeRect = initial.getValue("entity_menu_close").boundsInRoot
            val titleRect = initial.getValue("entity_menu_title").boundsInRoot
            assertTrue("anchorTop=$anchorTop closeRect=$closeRect", closeRect.height > 10f && closeRect.bottom <= heightPx + 1f)
            assertTrue("anchorTop=$anchorTop titleRect=$titleRect", titleRect.height > 10f && titleRect.bottom <= heightPx + 1f)

            val rootView = root as View
            fun touchEvent(downTime: Long, eventTime: Long, action: Int, localX: Float, localY: Float) {
                val loc = IntArray(2)
                rootView.getLocationOnScreen(loc)
                val props = arrayOf(MotionEvent.PointerProperties().apply {
                    id = 0
                    toolType = MotionEvent.TOOL_TYPE_FINGER
                })
                val coords = arrayOf(MotionEvent.PointerCoords().apply {
                    this.x = localX + loc[0]
                    this.y = localY + loc[1]
                    pressure = 1f
                    size = 1f
                })
                val ev = MotionEvent.obtain(
                    downTime,
                    eventTime,
                    action,
                    1,
                    props,
                    coords,
                    0,
                    0,
                    1f,
                    1f,
                    0,
                    0,
                    InputDevice.SOURCE_TOUCHSCREEN,
                    0,
                )
                decor.dispatchTouchEvent(ev)
                ev.recycle()
                Shadows.shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(16))
            }

            // Dispatch real touch drag-up gestures starting below the inner URL box (`localY = 76dp`)
            // so `cardFallbackScroll` scrolls directly to the bottom action row inside the 96.dp viewport.
            val dragX = widthPx * 0.5f
            val startY = heightPx * 0.80f
            val endY = heightPx * 0.14f
            repeat(10) {
                val downTime = SystemClock.uptimeMillis()
                touchEvent(downTime, downTime, MotionEvent.ACTION_DOWN, dragX, startY)
                for (m in 1..6) {
                    val y = startY + (endY - startY) * (m / 6f)
                    touchEvent(downTime, SystemClock.uptimeMillis(), MotionEvent.ACTION_MOVE, dragX, y)
                }
                touchEvent(downTime, SystemClock.uptimeMillis(), MotionEvent.ACTION_UP, dragX, endY)
                advanceFrames(15)
                layoutPass()
            }

            // After finger scroll, OPEN has a positive clipped visible rectangle inside the 96.dp viewport and responds to a real touch tap.
            val scrolled = taggedNodes()
            val openNode = scrolled.getValue("entity_menu_action_OPEN")
            val openRect = openNode.boundsInRoot
            assertTrue(
                "anchorTop=$anchorTop openRect=$openRect pos=${openNode.positionInRoot} heightPx=$heightPx",
                openRect.width > 10f && openRect.height > 10f && openRect.top >= 0f && openRect.bottom <= heightPx + 1f,
            )
            val tapDownTime = SystemClock.uptimeMillis()
            val tapX = openRect.center.x
            val tapY = openRect.center.y
            touchEvent(tapDownTime, tapDownTime, MotionEvent.ACTION_DOWN, tapX, tapY)
            touchEvent(tapDownTime, SystemClock.uptimeMillis(), MotionEvent.ACTION_UP, tapX, tapY)
            advanceFrames(4)
            layoutPass()

            assertEquals("anchorTop=$anchorTop", listOf(TextAction.OPEN to 0), actionsTriggered)
            recomposer.cancel()
            recomposerScope.cancel()
            controller.pause().stop().destroy()
            Shadows.shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(50))
        }
    }
}
