package com.briqt.moke.ui

import android.app.Application
import android.content.Intent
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

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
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
        assertEquals(R.string.link_cut_hint, cutHostState.hintRes)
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
}
