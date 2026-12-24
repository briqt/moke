package com.briqt.moke.ui

import android.app.Application
import android.content.Intent
import android.os.Looper
import android.os.SystemClock
import android.view.InputDevice
import android.view.MotionEvent
import android.view.View
import android.widget.FrameLayout
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.BroadcastFrameClock
import androidx.compose.runtime.Recomposer
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.node.RootForTest
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getAllSemanticsNodes
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import com.briqt.moke.R
import com.briqt.moke.core.uniffi.ForwardEndpoint
import com.briqt.moke.core.uniffi.GridSpan
import com.briqt.moke.core.uniffi.LinkCandidate
import com.briqt.moke.core.uniffi.PathTarget
import com.briqt.moke.core.uniffi.SelectionStamp
import com.briqt.moke.core.uniffi.TextAction
import com.briqt.moke.core.uniffi.TextEntity
import com.briqt.moke.core.uniffi.TextHit
import com.briqt.moke.ui.theme.MokeTheme
import java.time.Duration
import java.util.Locale
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class TerminalEntityMenuTest {
    private val stamp = SelectionStamp("s", 1, false, 0, 1, 0, 1)
    private val span = listOf(GridSpan(0, 0, 10))
    private val linkActions = listOf(TextAction.OPEN, TextAction.COPY_LINK)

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

    @Test fun crossLineInferredAndSingleLineUrlsShareUnifiedTwoRowPresentation() {
        val wholeSpans = listOf(GridSpan(1, 10, 53), GridSpan(2, 0, 4))
        val firstSpans = listOf(GridSpan(1, 10, 53))
        val whole = "https://docs.example.org/guides/getting-started"
        val first = LinkCandidate("https://docs.example.org/guides/getting-sta", null, firstSpans, linkActions)
        val crossLineHit = link(whole, candidates = listOf(first), spans = wholeSpans)

        assertEquals(whole, entityMenuTitle(crossLineHit))
        val crossLineSession = EntityMenuSession(crossLineHit)
        assertEquals(0, crossLineSession.choice)
        assertEquals(wholeSpans, crossLineSession.activeSpans)
        val crossLineState = entityMenuPresentation(crossLineHit, alive = true)
        assertNull(crossLineState.hintRes)
        assertEquals(listOf(TextAction.OPEN, TextAction.COPY_LINK), crossLineState.visibleActions)

        val singleLineHit = link("https://docs.example.org")
        assertEquals(0, EntityMenuSession(singleLineHit).choice)
        val singleLineState = entityMenuPresentation(singleLineHit, alive = true)
        assertEquals(crossLineState, singleLineState)

        val local = link(
            "http://localhost:5173/",
            ForwardEndpoint("localhost", 5173u),
            listOf(TextAction.FORWARD_OPEN, TextAction.COPY_LINK),
        )
        assertEquals(
            listOf(TextAction.FORWARD_OPEN, TextAction.COPY_LINK),
            entityMenuPresentation(local, alive = true).visibleActions,
        )
        assertEquals(listOf(TextAction.COPY_LINK), entityMenuPresentation(local, alive = false).visibleActions)
    }

    @Test fun truncationHintsDistinguishCompleteAuthorityIncompleteAuthorityLoopbackAndSpoofing() {
        val copyOnly = listOf(TextAction.COPY_LINK)

        // 1. Complete authority with right-edge path truncation: concise hint + immediate 1-tap Open/Share/Copy.
        val cutPath = link("https://example.org/a/very/lo", mayBeCut = true)
        val cutPathState = entityMenuPresentation(cutPath, alive = true)
        assertEquals(R.string.link_cut_hint, cutPathState.hintRes)
        assertEquals(listOf(TextAction.OPEN, TextAction.COPY_LINK), cutPathState.visibleActions)

        // 2. Incomplete bare host or cut loopback port: incomplete host/port hint + copy-only.
        val cutHost = link("https://docs.example.org", actions = copyOnly, mayBeCut = true)
        val cutHostState = entityMenuPresentation(cutHost, alive = true)
        assertEquals(R.string.link_incomplete_copy_hint, cutHostState.hintRes)
        assertEquals(listOf(TextAction.COPY_LINK), cutHostState.visibleActions)

        val cutLoopbackPort = link(
            "http://127.0.0.1:80",
            forward = ForwardEndpoint("127.0.0.1", 80u),
            actions = copyOnly,
            mayBeCut = true,
        )
        val cutLoopbackPortState = entityMenuPresentation(cutLoopbackPort, alive = true)
        assertEquals(R.string.link_incomplete_copy_hint, cutLoopbackPortState.hintRes)
        assertEquals(listOf(TextAction.COPY_LINK), cutLoopbackPortState.visibleActions)

        val separatedIpv6Port = link(
            "http://[::1]:8080",
            forward = ForwardEndpoint("::1", 8080u),
            actions = copyOnly,
            mayBeCut = false,
        )
        assertNull(entityMenuPresentation(separatedIpv6Port, alive = true).hintRes)
        assertEquals(listOf(TextAction.COPY_LINK), entityMenuPresentation(separatedIpv6Port, alive = true).visibleActions)

        val cutIpv6Port = separatedIpv6Port.copy(mayBeCut = true)
        assertEquals(R.string.link_incomplete_copy_hint, entityMenuPresentation(cutIpv6Port, alive = true).hintRes)
        assertEquals(listOf(TextAction.COPY_LINK), entityMenuPresentation(cutIpv6Port, alive = true).visibleActions)

        // 3. Loopback with complete authority (127.0.0.1:8080/...) where session cannot forward:
        // must show `link_cut_hint` rather than falsely claiming host/port is incomplete.
        val cutUnforwardableLoopback = link(
            "http://127.0.0.1:8080/long_path_at_right_edge",
            forward = ForwardEndpoint("127.0.0.1", 8080u),
            actions = copyOnly,
            mayBeCut = true,
        )
        val cutLoopbackState = entityMenuPresentation(cutUnforwardableLoopback, alive = true)
        assertEquals(R.string.link_cut_hint, cutLoopbackState.hintRes)
        assertEquals(listOf(TextAction.COPY_LINK), cutLoopbackState.visibleActions)

        // 4. Non-cut unforwardable loopback or spoofed/glued copy-only URL: no truncation hint at all.
        val unforwardable = link("http://127.0.0.1:8080/", ForwardEndpoint("127.0.0.1", 8080u), actions = copyOnly)
        assertNull(entityMenuPresentation(unforwardable, alive = true).hintRes)
        assertEquals(listOf(TextAction.COPY_LINK), entityMenuPresentation(unforwardable, alive = true).visibleActions)

        val spoofed = link("https://docs.example.org/abc", actions = copyOnly, mayBeCut = false)
        assertNull(entityMenuPresentation(spoofed, alive = true).hintRes)
        assertEquals(listOf(TextAction.COPY_LINK), entityMenuPresentation(spoofed, alive = true).visibleActions)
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
            listOf(TextAction.PREVIEW, TextAction.COPY),
            false,
            emptyList(),
            emptyList(),
            false,
            false,
        )
        assertEquals("/work/demo/src/main.rs", entityMenuTitle(relative))
        assertEquals(listOf(TextAction.PREVIEW, TextAction.COPY), entityMenuActions(relative, alive = true))
        val state = entityMenuPresentation(relative, alive = true)
        assertNull(state.hintRes)
        assertEquals(listOf(TextAction.PREVIEW, TextAction.COPY), state.visibleActions)

        val unknown = relative.copy(path = relative.path!!.copy(resolved = null), actions = listOf(TextAction.COPY))
        assertEquals("src/main.rs:12", entityMenuTitle(unknown))
        assertEquals(listOf(TextAction.COPY), entityMenuActions(unknown, alive = true))
        // What is missing is said: the folder, or files altogether where the session has none, as over Telnet.
        assertEquals(R.string.path_directory_unknown, entityMenuPresentation(unknown, alive = true).hintRes)
        for (path in listOf(unknown, unknown.copy(entity = TextEntity.ABSOLUTE_PATH, path = relative.path))) {
            val shown = entityMenuPresentation(path, alive = true, canPreview = false)
            assertEquals(R.string.terminal_preview_unavailable, shown.hintRes)
            assertEquals(listOf(TextAction.COPY), shown.visibleActions)
        }
        assertNull(entityMenuPresentation(link("https://docs.example.org"), alive = true, canPreview = false).hintRes)
    }

    @Test fun menuAvoidsCoveringSelectionsInLowerViewport() {
        assertFalse(entityMenuAnchorsTop(listOf(GridSpan(3, 0, 20)), topRow = 0, visibleRows = 24))
        assertFalse(entityMenuAnchorsTop(listOf(GridSpan(12, 0, 20)), topRow = 0, visibleRows = 24))
        assertTrue(entityMenuAnchorsTop(listOf(GridSpan(14, 10, 53), GridSpan(15, 0, 4)), topRow = 0, visibleRows = 24))
        assertTrue(entityMenuAnchorsTop(listOf(GridSpan(-2, 0, 20)), topRow = -20, visibleRows = 24))
        assertFalse(entityMenuAnchorsTop(listOf(GridSpan(0, 0, 40), GridSpan(14, 0, 10)), topRow = 0, visibleRows = 24))
    }

    @Test fun menuAccountsForSearchOverlayShift() {
        // 14-row canvas shifted down by 5 rows: link 6 rows below firstRow sits at visual row 11 (2 rows from bottom).
        assertTrue(entityMenuAnchorsTop(listOf(GridSpan(-194, 0, 20)), topRow = -200, visibleRows = 14, topShiftRows = 5f))
        // Link on the top shifted row itself (visual row 5) stays below the search bar, so the card anchors at bottom.
        assertFalse(entityMenuAnchorsTop(listOf(GridSpan(-200, 0, 20)), topRow = -200, visibleRows = 14, topShiftRows = 5f))
        // Link 3 rows below firstRow (visual row 8): 3 unobstructed rows above vs 5 rows below -> anchors at bottom.
        assertFalse(entityMenuAnchorsTop(listOf(GridSpan(-197, 0, 20)), topRow = -200, visibleRows = 14, topShiftRows = 5f))
    }

    @Test fun entityMenuSessionTracksFullMultiRowSpansAcrossScroll() {
        val wholeSpans = listOf(GridSpan(1, 10, 53), GridSpan(2, 0, 4))
        val firstSpans = listOf(GridSpan(1, 10, 53))
        val wholeUrl = "https://docs.example.org/guides/getting-started"
        val firstUrl = "https://docs.example.org/guides/getting-sta"
        val hitInitial = link(
            wholeUrl,
            candidates = listOf(LinkCandidate(firstUrl, null, firstSpans, linkActions)),
            spans = wholeSpans,
        )
        val session = EntityMenuSession(hitInitial)
        assertEquals(0, session.choice)
        assertEquals(wholeSpans, session.activeSpans)

        val shiftedWholeSpans = listOf(GridSpan(0, 10, 53), GridSpan(1, 0, 4))
        val shiftedFirstSpans = listOf(GridSpan(0, 10, 53))
        val hitScrolled = hitInitial.copy(
            stamp = stamp.copy(shift = 1, version = 2),
            spans = shiftedWholeSpans,
            candidates = listOf(LinkCandidate(firstUrl, null, shiftedFirstSpans, linkActions)),
        )
        session.syncHit(hitScrolled)
        assertEquals(0, session.choice)
        assertEquals(shiftedWholeSpans, session.activeSpans)
        assertEquals(wholeUrl, entityMenuTitle(session.hit, session.choice))
    }

    private fun collectTaggedNodes(node: SemanticsNode, out: MutableMap<String, SemanticsNode>) {
        node.config.getOrNull(SemanticsProperties.TestTag)?.let { out[it] = node }
        for (child in node.children) {
            collectTaggedNodes(child, out)
        }
    }

    private fun RootForTest.taggedNodes(): Map<String, SemanticsNode> =
        buildMap { collectTaggedNodes(semanticsOwner.unmergedRootSemanticsNode, this) }

    private fun longLinkSession(segments: Int): EntityMenuSession {
        val url = "https://docs.example.org/guides/" + "segment-with-long-query-value/".repeat(segments)
        val first = LinkCandidate("https://docs.example.org/guides/segment", null, span, linkActions)
        return EntityMenuSession(link(url, candidates = listOf(first), spans = span + GridSpan(1, 0, 20), mayBeCut = true))
    }

    @Test fun menuOpensTheWholeLinkAndWithholdsOpenForAnIncompleteHost() {
        val controller = Robolectric.buildActivity(ComponentActivity::class.java)
        val activity = controller.setup().get()
        val frameClock = BroadcastFrameClock()
        val recomposerScope = CoroutineScope(Dispatchers.Main.immediate + frameClock)
        val recomposer = Recomposer(recomposerScope.coroutineContext)
        try {
            recomposerScope.launch { recomposer.runRecomposeAndApplyChanges() }
            var frameNanos = 1_000_000L

            val density = activity.resources.displayMetrics.density
            val widthPx = (360 * density).toInt()
            val heightPx = (240 * density).toInt()

            val wholeSpans = listOf(GridSpan(1, 10, 53), GridSpan(2, 0, 4))
            val firstRow = LinkCandidate("https://docs.example.org/guides/getting-sta", null, listOf(GridSpan(1, 10, 53)), linkActions)
            val crossLineUrl = "https://docs.example.org/guides/getting-started"
            val crossLineHit = link(crossLineUrl, candidates = listOf(firstRow), spans = wholeSpans)

            var activeSession by mutableStateOf(EntityMenuSession(crossLineHit))
            var canPreview by mutableStateOf(true)
            val triggered = mutableListOf<Pair<TextAction, Int>>()

            val composeView = ComposeView(activity).apply {
                setParentCompositionContext(recomposer)
                setContent {
                    MokeTheme(darkTheme = true) {
                        Box(modifier = Modifier.fillMaxSize()) {
                            EntityActionMenu(
                                session = activeSession,
                                alive = true,
                                canPreview = canPreview,
                                onAction = { action, idx -> triggered += action to idx },
                                onDismiss = {},
                            )
                        }
                    }
                }
            }
            activity.setContentView(composeView, FrameLayout.LayoutParams(widthPx, heightPx))
            fun layoutNow() {
                repeat(2) {
                    Snapshot.sendApplyNotifications()
                    frameNanos += 16_000_000L
                    frameClock.sendFrame(frameNanos)
                    Shadows.shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(16))
                }
                composeView.measure(
                    View.MeasureSpec.makeMeasureSpec(widthPx, View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(heightPx, View.MeasureSpec.EXACTLY),
                )
                composeView.layout(0, 0, widthPx, heightPx)
            }
            layoutNow()

            val root = composeView.getChildAt(0) as RootForTest
            val open = root.taggedNodes().getValue("entity_menu_action_OPEN")
            assertTrue(open.config[SemanticsActions.OnClick].action!!.invoke())
            assertEquals(listOf(TextAction.OPEN to 0), triggered)

            activeSession = EntityMenuSession(
                link("https://docs.example.org", actions = listOf(TextAction.COPY_LINK), mayBeCut = true),
            )
            layoutNow()
            val copyOnly = root.taggedNodes()
            assertTrue("entity_menu_action_COPY_LINK" in copyOnly)
            assertFalse("entity_menu_action_OPEN" in copyOnly)
            assertFalse("entity_menu_action_SHARE" in copyOnly)

            // A path in a session that has no files says so, and can still be copied.
            canPreview = false
            activeSession = EntityMenuSession(link("/tmp/a.txt", actions = listOf(TextAction.COPY)).copy(
                entity = TextEntity.ABSOLUTE_PATH, url = null, path = PathTarget("/tmp/a.txt", null, null, "/tmp/a.txt"),
            ))
            layoutNow()
            val path = root.taggedNodes()
            assertTrue("entity_menu_action_COPY" in path)
            assertFalse("entity_menu_action_PREVIEW" in path)
            val said = root.semanticsOwner.getAllSemanticsNodes(mergingEnabled = false)
                .flatMap { it.config.getOrNull(SemanticsProperties.Text).orEmpty() }.map { it.text }
            assertTrue("$said", activity.getString(R.string.terminal_preview_unavailable) in said)
        } finally {
            recomposer.cancel()
            recomposerScope.cancel()
            controller.pause().stop().destroy()
            Shadows.shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(50))
        }
    }

    @Test fun compactViewportsIncluding140DpBoundaryKeepTitleCloseAndActionButtonsNonZero() {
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
            try {
                val density = activity.resources.displayMetrics.density
                val widthPx = (widthDp * density).toInt()
                val heightPx = (cardMaxDp * density).toInt()

                val session = longLinkSession(16)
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
                                    canPreview = true,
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
                val tagged = root.taggedNodes()

                val requiredTags = listOf(
                    "entity_menu_title",
                    "entity_menu_close",
                    "entity_menu_action_COPY_LINK",
                    "entity_menu_action_OPEN",
                )
                assertFalse("entity_menu_paste" in tagged)
                assertFalse("entity_menu_action_SHARE" in tagged)
                val minControlPx = (20 * density).toInt()
                for (tag in requiredTags) {
                    val node = checkNotNull(tagged[tag]) { "$label missing tag $tag (found=${tagged.keys})" }
                    assertTrue(
                        "$label tag=$tag size=${node.size}",
                        node.size.width > 0 && node.size.height >= minControlPx,
                    )
                }
                assertFalse(tagged.keys.any { it.startsWith("entity_menu_choice_") })
                assertFalse("entity_menu_confirm" in tagged)

                assertTrue(tagged.getValue("entity_menu_close").config[SemanticsActions.OnClick].action!!.invoke())
                assertEquals(label, 1, dismissed)
                assertTrue(tagged.getValue("entity_menu_action_OPEN").config[SemanticsActions.OnClick].action!!.invoke())
                assertEquals(label, listOf(TextAction.OPEN to 0), actionsTriggered)
            } finally {
                controller.pause().stop().destroy()
                Shadows.shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(50))
            }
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
            val frameClock = BroadcastFrameClock()
            val recomposerScope = CoroutineScope(Dispatchers.Main.immediate + frameClock)
            val recomposer = Recomposer(recomposerScope.coroutineContext)
            try {
                val density = activity.resources.displayMetrics.density
                val widthPx = (320 * density).toInt()
                val heightPx = (96 * density).toInt()

                val session = longLinkSession(10)
                var cardSize = IntSize.Zero
                val actionsTriggered = mutableListOf<Pair<TextAction, Int>>()
                val clearance = entityMenuSearchClearance(searchOpen = true, searchBarHeight = 68.dp, viewportHeight = 96.dp)

                recomposerScope.launch { recomposer.runRecomposeAndApplyChanges() }
                var frameNanos = 1_000_000L

                val composeView = ComposeView(activity).apply {
                    setParentCompositionContext(recomposer)
                    setContent {
                        MokeTheme(darkTheme = true) {
                            Box(modifier = Modifier.fillMaxSize()) {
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
                                    canPreview = true,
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

                assertTrue("anchorTop=$anchorTop cardSize=$cardSize", cardSize.height >= (70 * density).toInt())

                val root = composeView.getChildAt(0) as RootForTest
                val initial = root.taggedNodes()
                val titleRect = initial.getValue("entity_menu_title").boundsInRoot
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

                val scrolled = root.taggedNodes()
                val closeRect = scrolled.getValue("entity_menu_close").boundsInRoot
                assertTrue("anchorTop=$anchorTop closeRect=$closeRect", closeRect.height > 10f && closeRect.bottom <= heightPx + 1f)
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
            } finally {
                recomposer.cancel()
                recomposerScope.cancel()
                controller.pause().stop().destroy()
                Shadows.shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(50))
            }
        }
    }
}
