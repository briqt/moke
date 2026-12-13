package com.briqt.moke.ui

import android.app.Application
import android.content.Intent
import com.briqt.moke.core.uniffi.ForwardEndpoint
import com.briqt.moke.core.uniffi.GridSpan
import com.briqt.moke.core.uniffi.LinkCandidate
import com.briqt.moke.core.uniffi.PathTarget
import com.briqt.moke.core.uniffi.SelectionStamp
import com.briqt.moke.core.uniffi.TextAction
import com.briqt.moke.core.uniffi.TextEntity
import com.briqt.moke.core.uniffi.TextHit
import org.junit.Assert.assertEquals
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

    private fun link(url: String, forward: ForwardEndpoint? = null, actions: List<TextAction> = linkActions, first: LinkCandidate? = null) =
        TextHit(stamp, span, url, TextEntity.URL, null, url, forward, actions, first != null, first, first?.url?.length?.toUInt())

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

    @Test fun linkMenuShowsTheChosenAddressAndItsActions() {
        val whole = "https://example.org/a/very/long/address"
        val first = LinkCandidate("https://example.org/a", null, span, linkActions)
        val hit = link(whole, first = first)
        assertEquals(whole, entityMenuTitle(hit, 0))
        assertEquals(first.url, entityMenuTitle(hit, 1))
        assertEquals(listOf(TextAction.OPEN, TextAction.COPY_LINK, TextAction.SHARE), entityMenuActions(hit, 0, alive = true))
        assertEquals(listOf(TextAction.OPEN, TextAction.COPY_LINK, TextAction.SHARE), entityMenuActions(hit, 1, alive = true))

        val local = link(
            "http://localhost:5173/", ForwardEndpoint("localhost", 5173u),
            listOf(TextAction.FORWARD_OPEN, TextAction.COPY_LINK, TextAction.SHARE, TextAction.PASTE),
        )
        assertEquals(listOf(TextAction.FORWARD_OPEN, TextAction.COPY_LINK, TextAction.SHARE), entityMenuActions(local, 0, alive = true))
        assertEquals(listOf(TextAction.COPY_LINK, TextAction.SHARE), entityMenuActions(local, 0, alive = false))
    }

    @Test fun pathMenuShowsTheResolvedFile() {
        val relative = TextHit(
            stamp, span, "src/main.rs:12", TextEntity.RELATIVE_PATH,
            PathTarget("src/main.rs", 12u, null, "/work/demo/src/main.rs"), null, null,
            listOf(TextAction.PREVIEW, TextAction.COPY, TextAction.PASTE), false, null, null,
        )
        assertEquals("/work/demo/src/main.rs", entityMenuTitle(relative, 0))
        assertEquals(listOf(TextAction.PREVIEW, TextAction.COPY), entityMenuActions(relative, 0, alive = true))
        val unknown = relative.copy(path = relative.path!!.copy(resolved = null), actions = listOf(TextAction.COPY, TextAction.PASTE))
        assertEquals("src/main.rs:12", entityMenuTitle(unknown, 0))
        assertEquals(listOf(TextAction.COPY), entityMenuActions(unknown, 0, alive = true))
    }

    @Test fun anInferredJoinIsShownWithItsJoinAndNothingChosen() {
        val whole = "https://example.org/a/very/long/address"
        val first = LinkCandidate("https://example.org/a", null, span, linkActions)
        val hit = link(whole, first = first)
        assertEquals(-1, entityMenuInitialChoice(hit))
        val marked = androidx.compose.ui.text.SpanStyle(background = androidx.compose.ui.graphics.Color.Yellow)
        val text = entityMenuText(hit, -1, marked)
        assertEquals(whole, text.text)
        assertEquals(listOf(first.url.length to whole.length), text.spanStyles.map { it.start to it.end })
        assertTrue(entityMenuText(hit, 1, marked).spanStyles.isEmpty())
        assertEquals(0, entityMenuInitialChoice(link(whole)))
    }
}
