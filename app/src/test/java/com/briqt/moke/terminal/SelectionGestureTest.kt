package com.briqt.moke.terminal

import android.app.Activity
import android.app.Application
import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.pm.ProviderInfo
import android.net.Uri
import android.view.View
import androidx.activity.ComponentActivity
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.node.RootForTest
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import com.briqt.moke.ui.TerminalTopBarOverflowMenu
import com.briqt.moke.ui.EntityMenuSession
import com.briqt.moke.ui.theme.MokeTheme
import android.os.Looper
import android.os.SystemClock
import android.view.KeyEvent
import android.view.InputDevice
import android.view.MotionEvent
import android.view.ViewConfiguration
import android.widget.FrameLayout
import com.briqt.moke.core.uniffi.TextAction
import com.termux.terminal.TerminalSession
import com.termux.terminal.TerminalTransport
import com.termux.view.TerminalView
import com.termux.view.textselection.TextSelectionHandleView
import com.termux.view.textselection.TextSelectionCursorController
import java.io.ByteArrayOutputStream
import java.time.Duration
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class SelectionGestureTest {
    private lateinit var view: TerminalView
    private lateinit var controller: TerminalController
    private val output = ByteArrayOutputStream()
    private var keyboard = 0
    private val opened = mutableListOf<String>()
    private var down = 0L
    private val main = shadowOf(Looper.getMainLooper())

    @Before fun setup() {
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        controller = TerminalController(activity)
        view = TerminalView(activity, null)
        controller.view = view
        controller.onKeyboardRequest = { keyboard++; false }
        controller.onContentAction = { _, link, choice -> opened.add(choice?.url ?: link.hit.copyText) }
        view.setTerminalViewClient(controller)
        view.setTextSize(16)
        view.isFocusableInTouchMode = true
        activity.setContentView(view, FrameLayout.LayoutParams(600, 400))
        view.layout(0, 0, 600, 400)
        val transport = object : TerminalTransport {
            override fun start(session: TerminalSession, columns: Int, rows: Int, cellWidthPixels: Int, cellHeightPixels: Int) {}
            override fun write(data: ByteArray, offset: Int, count: Int) = output.write(data, offset, count)
            override fun updateSize(columns: Int, rows: Int, cellWidthPixels: Int, cellHeightPixels: Int) {}
            override fun close() {}
        }
        view.attachSession(TerminalSession(transport, 2000, controller, terminalEngineFactory))
        main.idle()
    }

    private fun feed(text: String) {
        text.toByteArray().let { view.mEmulator.append(it, it.size) }
        view.onScreenUpdated()
    }

    private fun event(action: Int, row: Int = 1) {
        val now = SystemClock.uptimeMillis()
        if (action == MotionEvent.ACTION_DOWN) down = now
        val x = view.mRenderer.fontWidth * 3.5f
        val y = view.getPointY(row) + view.mRenderer.fontLineSpacing / 2f
        val e = MotionEvent.obtain(down, now, action, x, y, 0)
        e.source = InputDevice.SOURCE_TOUCHSCREEN
        try { view.onTouchEvent(e) } finally { e.recycle() }
    }

    private fun press(long: Boolean, row: Int = 1) {
        event(MotionEvent.ACTION_DOWN, row)
        if (long) main.idleFor(Duration.ofMillis(ViewConfiguration.getLongPressTimeout() + 100L))
        event(MotionEvent.ACTION_UP, row)
        main.idleFor(Duration.ofMillis(ViewConfiguration.getDoubleTapTimeout() + 20L))
    }

    private fun cursors() = TerminalView::class.java.getDeclaredMethod("getTextSelectionCursorController")
        .apply { isAccessible = true }.invoke(view) as TextSelectionCursorController

    @Test fun trackedLongPressSelectsLocallyAndMenuOpensExactLink() {
        val url = "https://example.org/docs"
        feed("\r\n$url \u001b[?1000h\u001b[?1006h")
        press(true)
        assertTrue(view.isSelectingText)
        assertEquals(url, view.selectedText)
        assertEquals(0, output.size())
        assertEquals(0, keyboard)

        val mode = checkNotNull(cursors().actionMode)
        val menu = mode.menu
        assertNull(menu.findItem(TextAction.PASTE.ordinal + 1))
        assertNotNull(menu.findItem(TextAction.COPY_LINK.ordinal + 1))
        menu.performIdentifierAction(TextAction.OPEN.ordinal + 1, 0)
        assertEquals(listOf(url), opened)
        assertFalse(view.isSelectingText)
        assertEquals(0, output.size())

        // Plain-text long-press ActionMode offers Paste and tracks clipboard availability dynamically.
        feed("\r\nplainword ")
        press(true, row = 2)
        val plainMode = checkNotNull(cursors().actionMode)
        val paste = checkNotNull(plainMode.menu.findItem(TextAction.PASTE.ordinal + 1))
        assertFalse(paste.isEnabled)
        view.context.getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("", "text"))
        plainMode.invalidate()
        assertTrue(checkNotNull(plainMode.menu.findItem(TextAction.PASTE.ordinal + 1)).isEnabled)
        view.dismissTextSelectionMode()
    }

    @Test fun cancelledAndMovedTouchesCannotBecomeLongPresses() {
        feed("\r\nhttps://example.org/ \u001b[?1000h\u001b[?1006h")
        event(MotionEvent.ACTION_DOWN)
        event(MotionEvent.ACTION_CANCEL)
        main.idleFor(Duration.ofMillis(ViewConfiguration.getLongPressTimeout() + 100L))
        assertFalse(view.isSelectingText)
        event(MotionEvent.ACTION_DOWN)
        val moved = MotionEvent.obtain(down, SystemClock.uptimeMillis(), MotionEvent.ACTION_MOVE,
            view.width - 2f, view.getPointY(1) + view.mRenderer.fontLineSpacing / 2f, 0)
        moved.source = InputDevice.SOURCE_TOUCHSCREEN
        try { view.onTouchEvent(moved) } finally { moved.recycle() }
        main.idleFor(Duration.ofMillis(ViewConfiguration.getLongPressTimeout() + 100L))
        event(MotionEvent.ACTION_UP)
        assertFalse(view.isSelectingText)
        assertEquals(0, output.size())
        assertEquals(0, keyboard)
    }

    @Test fun movingAHandleConvertsLinkToLiveFreeSelection() {
        feed("\r\nsee https://example.org/file end ")
        val point = view.getPointX(8).toFloat()
        val press = MotionEvent.obtain(0, 1, MotionEvent.ACTION_DOWN, point, view.getPointY(1) + 1f, 0)
        try { view.startTextSelectionMode(press) } finally { press.recycle() }
        val cursors = cursors()
        val mode = checkNotNull(cursors.actionMode)
        val end = cursors.javaClass.getDeclaredField("mEndHandle").apply { isAccessible = true }
            .get(cursors) as TextSelectionHandleView
        cursors.updatePosition(end, view.getPointX(10), view.getPointY(1) + 1)
        mode.invalidate()
        assertNull(mode.menu.findItem(TextAction.OPEN.ordinal + 1))
        assertNull(mode.menu.findItem(TextAction.PASTE.ordinal + 1))
        assertNotNull(mode.menu.findItem(TextAction.COPY.ordinal + 1))
        feed("\u001b[2;5Hupdated ")
        assertTrue(view.isSelectingText)
        assertEquals("updated", view.selectedText)
        assertTrue(view.onKeyPreIme(KeyEvent.KEYCODE_BACK, KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_BACK)))
        assertTrue(view.onKeyPreIme(KeyEvent.KEYCODE_BACK, KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_BACK)))
        assertFalse(view.isSelectingText)
        assertEquals(0, output.size())
    }

    @Test fun relativePathCopiesItsVisibleSpellingAndLocation() {
        controller.canPreviewPath = { true }
        feed("\r\n(src/file.rs:12:5) ")
        press(true)
        val mode = checkNotNull(cursors().actionMode)
        assertEquals("src/file.rs:12:5", view.selectedText)
        assertNull(mode.menu.findItem(TextAction.PREVIEW.ordinal + 1))
        mode.menu.performIdentifierAction(TextAction.COPY.ordinal + 1, 0)
        val clip = view.context.getSystemService(ClipboardManager::class.java).primaryClip
        assertEquals("src/file.rs:12:5", clip?.getItemAt(0)?.text)
    }

    @Test fun pathPreviewIsLocalToTheMenuAndRequiresACurrentCapability() {
        var allowed = true
        controller.canPreviewPath = { allowed }
        val reads = mutableListOf<String>()
        controller.onContentAction = { action, selected, _ ->
            assertEquals(TextAction.PREVIEW, action)
            reads += checkNotNull(selected.hit.path?.resolved)
        }
        controller.onLinkTapped = { fail("A path cannot open the link bar") }
        feed("\r\n/work/src/file.rs:12:5 ")
        press(false)
        assertEquals(1, keyboard)
        press(true)
        assertEquals("/work/src/file.rs:12:5", view.selectedText)
        val menu = checkNotNull(cursors().actionMode).menu
        assertNotNull(menu.findItem(TextAction.PREVIEW.ordinal + 1))
        assertTrue(reads.isEmpty())
        allowed = false
        menu.performIdentifierAction(TextAction.PREVIEW.ordinal + 1, 0)
        assertTrue(reads.isEmpty())
        allowed = true
        press(true)
        checkNotNull(cursors().actionMode).menu.performIdentifierAction(TextAction.PREVIEW.ordinal + 1, 0)
        assertEquals(listOf("/work/src/file.rs"), reads)
        assertEquals(0, output.size())
    }

    @Test fun trackedTapSendsOneClickAndUntrackedTapUsesSameLink() {
        val url = "http://localhost:5173/view"
        var tapped: ContentSelection? = null
        controller.canForwardLink = { true }
        controller.onLinkTapped = { tapped = it }
        feed("\r\n$url \u001b[?1000h\u001b[?1006h")
        press(false)
        assertNull(tapped)
        assertEquals(1, keyboard)
        assertEquals("\u001b[<0;4;2M\u001b[<0;4;2m", output.toString("UTF-8"))
        feed("\u001b[?1000l")
        press(false)
        val link = checkNotNull(tapped)
        assertEquals(url, link.hit.url)
        assertTrue(TextAction.FORWARD_OPEN in link.hit.actions)
        controller.performContentAction(TextAction.FORWARD_OPEN, link)
        controller.performContentAction(TextAction.FORWARD_OPEN, link)
        assertEquals(listOf(url), opened)
        press(false)
        val stale = checkNotNull(tapped)
        feed("\u001b[2;1Hhttp://localhost:5174/view ")
        controller.performContentAction(TextAction.FORWARD_OPEN, stale)
        assertEquals(listOf(url), opened)
    }

    @Test fun tappingALinkNeverRaisesTheKeyboard() {
        feed("\r\nhttps://example.org/docs ")
        press(false)
        assertEquals(0, keyboard)
        controller.onLinkTapped = { }
        press(false)
        assertEquals(0, keyboard)
        feed("\u001b[2;1H\u001b[2Kplain words")
        press(false)
        assertEquals(1, keyboard)
    }

    @Test fun entityMenuSuppressesDuplicateActionModeUntilHandleIsDragged() {
        val url = "https://example.org/docs"
        var shown: ContentSelection? = null
        var released: ContentSelection? = null
        var releaseCount = 0
        controller.onEntitySelected = { shown = it }
        controller.onEntityReleased = { releaseCount++; released = it }
        feed("\r\n$url end")
        press(true)
        val selected = checkNotNull(shown)
        assertEquals(url, selected.hit.url)
        assertTrue(view.isSelectingText)
        val cursors = cursors()
        // No duplicate native ActionMode paste bubble while EntityActionMenu owns the selection.
        assertNull(cursors.actionMode)
        assertArrayEquals(intArrayOf(1, 0, url.length - 1), view.selectionSpans)

        // Integrated paste works directly through TerminalController without a native ActionMode
        // and exits selection mode on user input.
        assertFalse(controller.selectionPasteState().canPaste)
        val cm = view.context.getSystemService(ClipboardManager::class.java)
        cm.setPrimaryClip(ClipData.newPlainText("", "pasted-cmd"))
        assertTrue(controller.selectionPasteState().canPaste)
        controller.pasteFromMenu(view.currentSession, expectedUpload = false, token = null)
        assertEquals("pasted-cmd", output.toString("UTF-8"))
        assertFalse(view.isSelectingText)
        output.reset()

        // Re-select the link, open it, and verify handle drag releases EntityActionMenu ONCE & activates Copy-only ActionMode.
        shown = null
        press(true)
        val reselected = checkNotNull(shown)
        assertNull(cursors.actionMode)
        controller.performContentAction(TextAction.OPEN, reselected)
        assertEquals(listOf(url), opened)

        val end = cursors.javaClass.getDeclaredField("mEndHandle").apply { isAccessible = true }
            .get(cursors) as TextSelectionHandleView
        cursors.updatePosition(end, view.getPointX(10), view.getPointY(1) + 1)
        val mode = checkNotNull(cursors.actionMode)
        mode.invalidate()
        cursors.render()
        assertSame(reselected, released)
        assertEquals(1, releaseCount)
        assertNull(view.selectionSpans)
        assertNotNull(mode.menu.findItem(TextAction.COPY.ordinal + 1))
        assertNull(mode.menu.findItem(TextAction.PASTE.ordinal + 1))
        assertNull(mode.menu.findItem(TextAction.OPEN.ordinal + 1))
    }

    @Test fun copyOnlySpoofedAndLoopbackLinksWithholdExternalActionsWithAccurateHints() {
        var shown: ContentSelection? = null
        for ((text, touchCol, expectedHint) in listOf(
            Triple("http://127.0.0.1:8080/view end", 3, null),
            Triple("https://docs.example.org:80...  end", 3, com.briqt.moke.R.string.link_incomplete_copy_hint),
            Triple("官网：https://docs.example.org，访问\u202E end", 14, null),
            Triple("官网：https://docs.example.org/abc\uFE0Fdef end", 14, null),
            Triple("官网：https://docs.example.org/abc\u180Fdef end", 14, null),
            Triple("see https://a.test/r?list=https://b.test/b+https://c.test/c end", 10, null),
        )) {
            setup()
            shown = null
            opened.clear()
            controller.canForwardLink = { false }
            controller.onEntitySelected = { shown = it }
            feed("\r\n$text")
            val downEvent = MotionEvent.obtain(0, 1, MotionEvent.ACTION_DOWN, view.getPointX(touchCol).toFloat(), view.getPointY(1) + 2f, 0)
            try { view.startTextSelectionMode(downEvent) } finally { downEvent.recycle() }
            val selected = checkNotNull(shown) { "Expected hit for: $text" }
            assertEquals(text, listOf(TextAction.COPY_LINK), selected.hit.actions)
            assertEquals(text, listOf(TextAction.COPY_LINK), com.briqt.moke.ui.entityMenuActions(selected.hit, 0, alive = true))
            val presentation = com.briqt.moke.ui.entityMenuPresentation(selected.hit, alive = true)
            assertEquals(text, expectedHint, presentation.hintRes)
            assertNull(cursors().actionMode)
            controller.performContentAction(TextAction.OPEN, selected)
            assertTrue(opened.isEmpty())
            controller.performContentAction(TextAction.COPY_LINK, selected)
            val clip = view.context.getSystemService(ClipboardManager::class.java).primaryClip
            assertEquals(selected.hit.url, clip?.getItemAt(0)?.text)
            view.dismissTextSelectionMode()
        }

        // Loopback URL cut at the right screen edge when session cannot forward: shows link_cut_hint, NOT incomplete host/port.
        setup()
        shown = null
        controller.canForwardLink = { false }
        controller.onEntitySelected = { shown = it }
        view.mEmulator.resize(30, 6, 10, 20)
        feed("http://127.0.0.1:8080/longpath\r\n$ ")
        val downLoop = MotionEvent.obtain(0, 1, MotionEvent.ACTION_DOWN, view.getPointX(8).toFloat(), view.getPointY(0) + 2f, 0)
        try { view.startTextSelectionMode(downLoop) } finally { downLoop.recycle() }
        val cutLoop = checkNotNull(shown)
        assertTrue(cutLoop.hit.mayBeCut)
        assertEquals(listOf(TextAction.COPY_LINK), cutLoop.hit.actions)
        assertEquals(
            com.briqt.moke.R.string.link_cut_hint,
            com.briqt.moke.ui.entityMenuPresentation(cutLoop.hit, alive = true).hintRes,
        )
        view.dismissTextSelectionMode()
    }

    @Test fun crossLineInferredSelectionHighlightsAllRowsAndOpensFullUrlDirectly() {
        view.mEmulator.resize(56, 8, 10, 20)
        var shown: ContentSelection? = null
        controller.onEntitySelected = { shown = it }
        feed("官方文档：https://portal.example.org/docs/getting-sta   \r\nrted\r\n")
        val point = view.getPointX(15).toFloat()
        val downEvent = MotionEvent.obtain(0, 1, MotionEvent.ACTION_DOWN, point, view.getPointY(0) + 2f, 0)
        try { view.startTextSelectionMode(downEvent) } finally { downEvent.recycle() }

        val selected = checkNotNull(shown)
        assertTrue(selected.hit.inferred)
        assertEquals("https://portal.example.org/docs/getting-started", selected.hit.url)
        assertNull(cursors().actionMode)
        assertArrayEquals(intArrayOf(0, 10, 52, 1, 0, 3), view.selectionSpans)
        val sel = IntArray(4)
        cursors().getSelectors(sel)
        assertArrayEquals(intArrayOf(0, 1, 10, 3), sel)
        assertEquals("https://portal.example.org/docs/getting-started", view.selectedText)

        controller.performContentAction(TextAction.OPEN, selected)
        assertEquals(listOf("https://portal.example.org/docs/getting-started"), opened)
    }

    @Test fun rowsJoinedByInferenceOpenFullJoinedAddressDirectlyOnSingleTap() {
        val columns = view.mEmulator.columns
        val url = "https://example.org/sign-in?state=" + "a".repeat(columns * 2)
        val rows = url.chunked(columns)
        var tapped: ContentSelection? = null
        controller.onLinkTapped = { tapped = it }
        feed("\r\n" + rows.joinToString("\r\n") + "\r\n\r\ndone")
        press(false)
        val link = checkNotNull(tapped)
        assertEquals(url, link.hit.url)
        assertTrue(link.hit.inferred)
        controller.performContentAction(TextAction.OPEN, link)
        assertEquals(listOf(url), opened)
        assertEquals(0, keyboard)
    }

    @Test fun relativePathPreviewsOnlyOutputBetweenTwoReportsFromTheTarget() {
        val reads = mutableListOf<String?>()
        controller.canPreviewPath = { true }
        controller.onContentAction = { action, selected, _ ->
            assertEquals(TextAction.PREVIEW, action)
            reads += selected.hit.path?.resolved
        }
        var directory: TerminalDirectory? = null
        controller.directoryEvidence = { directory }
        controller.directoryReportFromTarget = { it.host == "box" }
        fun previewItem(row: Int): android.view.MenuItem? {
            press(true, row)
            return checkNotNull(cursors().actionMode).menu.findItem(TextAction.PREVIEW.ordinal + 1)
                .also { view.dismissTextSelectionMode() }
        }
        fun report(host: String, path: String) = "\u001b]7;file://$host$path\u0007"
        feed("\r\n(src/file.rs:12:5) ")
        assertNull(previewItem(1))
        directory = TerminalDirectory.reports("/work/demo")
        // Output after the latest report belongs to a command still running: copy only.
        feed("\r\n" + report("box", "/work/demo") + "$ make\r\n(src/file.rs:12:5) ")
        assertNull(previewItem(1))
        assertNull(previewItem(3))
        // The next prompt's report closes it.
        feed("\r\n" + report("box", "/work/demo") + "$ ")
        assertNull(previewItem(1))
        press(true, 3)
        checkNotNull(cursors().actionMode).menu.performIdentifierAction(TextAction.PREVIEW.ordinal + 1, 0)
        view.dismissTextSelectionMode()
        assertEquals(listOf<String?>("/work/demo/src/file.rs"), reads)
        // A login elsewhere: its own report names another machine, so its output vouches for nothing, even
        // once the session's shell reports again. Its banner, ended by that report, may come from there too.
        feed("ssh other\r\n(src/motd.rs:3:3) \r\n" + report("other", "/srv") + "other$ cat log\r\n" +
            "(src/file.rs:1:1) \r\n" + report("box", "/work/demo") + "$ ")
        assertNull(previewItem(5))
        assertNull(previewItem(7))
        // A login elsewhere that reports nothing: copy only while it runs.
        feed("ssh quiet\r\n(src/file.rs:2:2) ")
        assertNull(previewItem(9))
        // Without a usable source nothing resolves, even closed output.
        directory = null
        assertNull(previewItem(3))
    }

    private fun previewItem(row: Int): android.view.MenuItem? {
        press(true, row)
        return checkNotNull(cursors().actionMode).menu.findItem(TextAction.PREVIEW.ordinal + 1)
            .also { view.dismissTextSelectionMode() }
    }

    /** The file a long press at [row] previews, or null when it offers no preview. */
    private fun previewed(row: Int): String? {
        var file: String? = null
        controller.onContentAction = { _, selected, _ -> file = selected.hit.path?.resolved }
        press(true, row)
        val mode = checkNotNull(cursors().actionMode)
        if (mode.menu.findItem(TextAction.PREVIEW.ordinal + 1) != null) {
            mode.menu.performIdentifierAction(TextAction.PREVIEW.ordinal + 1, 0)
        }
        view.dismissTextSelectionMode()
        return file
    }

    private fun report(host: String, path: String) = "\u001b]7;file://$host$path\u0007"

    private fun reportsFrom(host: String) {
        controller.canPreviewPath = { true }
        controller.directoryEvidence = { TerminalDirectory.reports("/unused") }
        controller.directoryReportFromTarget = { it.host == host }
    }

    @Test fun reportsVouchOnlyBetweenTwoReportsOfTheSameDirectory() {
        reportsFrom("box")
        feed(report("box", "/work/a") + "$ make\r\n(src/a.rs:1:1) \r\n" +
            report("box", "/work/a") + "$ cd /work/b && make\r\n(src/b.rs:2:2) \r\n" + report("box", "/work/b") + "$ ")
        // Sealed by two reports of the same directory.
        assertEquals("/work/a/src/a.rs", previewed(1))
        // Between reports of two directories the output may belong to either: copy only.
        assertNull(previewed(3))
        // A later change of directory never reinterprets output already sealed.
        feed("cd /work/c\r\n" + report("box", "/work/c") + "$ ")
        assertEquals("/work/a/src/a.rs", previewed(1))
        assertNull(previewed(3))
    }

    @Test fun anotherMachinesReportBreaksTheIntervalButAnUnreportedLoginDoesNot() {
        reportsFrom("box")
        feed(report("box", "/w") + "$ cat x\r\n(src/c.rs:3:3) \r\n" + report("other", "/w") +
            "\r\n(src/d.rs:4:4) \r\n" + report("box", "/w") + "$ ssh quiet\r\n(src/e.rs:5:5) \r\nexit\r\n" +
            report("box", "/w") + "$ ")
        // Another machine's report is never skipped to pair the reports around it.
        assertNull(previewed(1))
        assertNull(previewed(3))
        // A login elsewhere that reports nothing, ended before the same directory is reported again, cannot
        // be told apart from local output: a known limitation.
        assertEquals("/w/src/e.rs", previewed(5))
    }

    @Test fun conflictingReportsOnTheSameRowOrAcrossCursorBackSealEarlierOutput() {
        val good = report("box", "/work/a")
        for (conflict in listOf(
            report("other", "/projects"),
            "\u001b]7;file://box/%FF\u0007",
            report("box", "/work/b"),
        )) {
            setup()
            reportsFrom("box")
            // Row 0 reports /work/a, row 2 prints a relative path, row 4 reports a conflict and then /work/a
            // without a newline: [0, 4) is conflicted, while output written after row 4 under /work/a resolves.
            feed("$good\$ \r\n\r\n(src/main.rs:8:1) \r\n\r\n$conflict$good\$ make\r\n(src/next.rs:9:1) \r\n$good\$ ")
            assertNull(conflict, previewed(2))
            assertEquals(conflict, "/work/a/src/next.rs", previewed(5))
        }

        // Duplicate identical reports on the same prompt row (for example two shell hooks) are not a conflict.
        setup()
        reportsFrom("box")
        feed("$good$good\$ \r\n(src/same.rs:3:1) \r\n$good$good\$ ")
        assertEquals("/work/a/src/same.rs", previewed(1))

        // If a row first seals [0, 4) with /work/a and then reports a conflict on that same row, [0, 4) is revoked.
        setup()
        reportsFrom("box")
        feed("$good\$ \r\n\r\n(src/revoked.rs:4:1) \r\n\r\n$good" + report("other", "/projects") + "$good\$ ")
        assertNull(previewed(2))

        // Cursor-back above an invalidation or conflict barrier never pairs the pre-barrier report with a later one.
        for (conflict in listOf(
            report("other", "/projects"),
            "\u001b]7;file://box/%FF\u0007",
            report("box", "/work/b"),
        )) {
            setup()
            reportsFrom("box")
            feed("$good\$ \r\n\r\n(src/back.rs:5:1) \r\n\r\n$conflict")
            // Move cursor up to row 3 (1-based row 4) and report /work/a again, leaving row 2 untouched.
            feed("\u001b[4;1H$good\$ \r\n(src/after.rs:6:1) \r\n$good\$ ")
            assertNull(conflict, previewed(2))
            assertEquals(conflict, "/work/a/src/after.rs", previewed(4))
        }
    }

    @Test fun paneDirectoryResolvesOnlyWhileObservationsVouchForIt() {
        controller.canPreviewPath = { true }
        // The seam for the pane's own lines is not supplied.
        assertNull(controller.paneLines())
        val key = "pane\u0000/work/pane"
        var directory = TerminalDirectory("/work/pane", pane = true, key = key, ready = false)
        controller.directoryEvidence = { directory }
        var gen = 0L
        fun observe(vouches: Boolean) {
            val currentGen = ++gen
            controller.notePanePublished(key.takeIf { vouches }, currentGen)
            directory = directory.copy(ready = vouches)
            controller.notePaneDirectory(key, vouches, currentGen)
        }
        // First seen while it cannot vouch (another pane in the window, a mode or another program): no anchor.
        observe(false)
        feed("\r\n(src/file.rs:12:5) \r\n$ ")
        assertNull(previewItem(1))
        // Seen alone in its window with its shell showing: output from the cursor on is under it.
        observe(true)
        feed("make\r\n(src/file.rs:12:5) ")
        assertNull(previewItem(1))
        checkNotNull(previewItem(3))
        // An observation that cannot vouch: copy only.
        observe(false)
        assertNull(previewItem(3))
        // Output while it could not vouch stays copy only once it can again.
        feed("\r\n(src/file.rs:4:4) \r\n$ ")
        observe(true)
        feed("ls\r\n(src/file.rs:5:5) ")
        assertNull(previewItem(3))
        assertNull(previewItem(4))
        checkNotNull(previewItem(6))
    }

    @Test fun aShortLivedObservationThatCannotVouchIsNeverLost() {
        controller.canPreviewPath = { true }
        val key = "pane\u0000/work/pane"
        controller.directoryEvidence = { TerminalDirectory("/work/pane", pane = true, key = key) }
        controller.notePanePublished(key, 1L)
        controller.notePaneDirectory(key, ready = true, generation = 1L)
        feed("make\r\n(src/file.rs:1:1) \r\n$ ")
        checkNotNull(previewItem(1))
        // Two observations published before the page sees either: a second pane opened, then closed again.
        controller.notePanePublished(null, 2L)
        controller.notePanePublished(key, 3L)
        assertNull(previewItem(1))
        // The page then sees only the latest, which looks as before: the old anchor never comes back.
        controller.notePaneDirectory(key, ready = true, generation = 3L)
        assertNull(previewItem(1))
        feed("ls\r\n(src/file.rs:2:2) ")
        checkNotNull(previewItem(3))
    }

    @Test fun aRebuiltScreenOrALeftPageNeedsANewObservation() {
        controller.canPreviewPath = { true }
        val key = "pane\u0000/work/pane"
        controller.directoryEvidence = { TerminalDirectory("/work/pane", pane = true, key = key) }
        controller.notePanePublished(key, 4L)
        controller.notePaneDirectory(key, ready = true, generation = 4L)
        feed("make\r\n(src/file.rs:1:1) \r\n$ ")
        checkNotNull(previewItem(1))
        // A resize rebuilds the history: the anchor is gone, and re-publishing generation 4 (refreshing=true
        // or a route refresh) is not enough to rebuild an anchor.
        val emulator = view.mEmulator
        emulator.resize(emulator.columns - 2, emulator.rows, 10, 20)
        view.onScreenUpdated()
        assertNull(previewItem(1))
        controller.notePanePublished(key, 4L)
        controller.notePaneDirectory(key, ready = true, generation = 4L)
        feed("ls\r\n(src/file.rs:2:2) \r\n$ ")
        assertNull(previewItem(3))
        // A strictly newer successful observation (generation 5) anchors again.
        controller.notePanePublished(key, 5L)
        controller.notePaneDirectory(key, ready = true, generation = 5L)
        feed("ls\r\n(src/file.rs:3:3) \r\n$ ")
        checkNotNull(previewItem(5))
        // Leaving the page drops it the same way: re-publishing generation 5 cannot rebuild it.
        controller.forgetPaneDirectory()
        controller.notePanePublished(key, 5L)
        controller.notePaneDirectory(key, ready = true, generation = 5L)
        feed("ls\r\n(src/file.rs:4:4) ")
        assertNull(previewItem(7))
        controller.notePanePublished(key, 6L)
        controller.notePaneDirectory(key, ready = true, generation = 6L)
        feed("\r\n(src/file.rs:5:5) ")
        checkNotNull(previewItem(8))
    }

    @Test fun coordinatorRefreshFlagAndRouteUpdatesCannotRebuildAnAnchorFromStaleGeneration() = runBlocking {
        controller.canPreviewPath = { true }
        val scope = TmuxScope("target-a", "conn-a", 1L)
        val boot = "0123abcd-0123-4567-89ab-0123456789ab"
        val nonce = "0123456789abcdef0123456789abcdef"
        val server = TmuxServerId(90, 1700000000, "/tmp/tmux-1000/default", boot, 700, 12, 34)
        val owner = TmuxOwnerProof(nonce, 70, 1000, 777, "/dev/pts/8")
        val session = TmuxSession("\$1", "main", 1, 1, 1700000001)
        val client = TmuxClientId(80, 1700000002, owner.tty)
        var pane = TmuxPane("%1", "t", "/work/pane", "bash", windowPanes = 1)
        fun currentObservation() = TmuxObservation(
            TmuxProbeKind.READY, owner, server, listOf(session),
            listOf(TmuxClient(client, session.id, session.created, pane)),
            peerBootId = boot, defaultSocketPath = server.socketPath,
        )
        val tmuxState = MutableStateFlow(TmuxUiState())
        fun noteState(s: TmuxUiState = tmuxState.value) {
            val observed = s.currentPane?.takeIf { it.binding.scope == scope }
            controller.notePanePublished(TerminalDirectory.usablePaneKey(observed), observed?.generation ?: 0L)
        }
        fun syncPage() {
            val dir = tmuxState.value.currentPane?.takeIf { it.binding.scope == scope }?.let(TerminalDirectory::pane)
            controller.directoryEvidence = { dir }
            controller.notePaneDirectory(dir?.key, dir?.ready == true, dir?.observed?.generation ?: 0L)
        }
        var gate: suspend () -> Unit = {}
        val coordinator = TmuxCoordinator(
            scope = scope,
            intent = TmuxIntent.None,
            scripts = TmuxScripts("obs", "probe"),
            bridge = object : TmuxCoordinator.Bridge {
                override suspend fun observe(command: String): String {
                    gate()
                    return "ok"
                }
                override suspend fun operation(command: String): String? = null
            },
            ownerNonce = { nonce },
            requireOwner = true,
            dataReady = { true },
            dataAlive = { true },
            state = tmuxState,
            message = { it.name },
            observationParser = { _, _ -> currentObservation() },
            onPublished = ::noteState,
        )

        // Advance coordinator to successful observation generation 4 and anchor on it.
        repeat(4) { coordinator.refresh() }
        assertEquals(4L, tmuxState.value.currentPane?.generation)
        syncPage()
        feed("make\r\n(src/gen4.rs:1:1) \r\n$ ")
        assertEquals("/work/pane/src/gen4.rs", previewed(1))

        // Resize clears the anchor.
        val emulator = view.mEmulator
        emulator.resize(emulator.columns - 2, emulator.rows, 10, 20)
        view.onScreenUpdated()
        assertNull(previewed(1))

        // Re-publishing the same generation=4 state via route update, and via coordinator's refreshing=true
        // while generation=5 is still in flight, must NOT rebuild the anchor.
        tmuxState.value = tmuxState.value.copy(canStartNewConnection = true)
        noteState()
        syncPage()
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        gate = { entered.complete(Unit); release.await() }
        val inFlight = async(start = CoroutineStart.UNDISPATCHED) {
            coordinator.refresh()
        }
        entered.await()
        assertTrue(tmuxState.value.refreshing)
        assertEquals(4L, tmuxState.value.currentPane?.generation)
        syncPage()
        feed("ls\r\n(src/while_refreshing.rs:2:2) \r\n$ ")
        assertNull(previewed(3))

        // Once generation=5 finishes, the anchor is rebuilt for subsequent output only.
        gate = {}
        release.complete(Unit)
        inFlight.await()
        assertEquals(5L, tmuxState.value.currentPane?.generation)
        syncPage()
        feed("ls\r\n(src/gen5.rs:3:3) \r\n$ ")
        assertNull(previewed(3))
        assertEquals("/work/pane/src/gen5.rs", previewed(5))

        // Leaving the page also requires a strictly newer coordinator observation generation (6 > 5).
        controller.forgetPaneDirectory()
        tmuxState.value = tmuxState.value.copy(canStartNewConnection = false)
        noteState()
        syncPage()
        feed("ls\r\n(src/after_leave.rs:4:4) \r\n$ ")
        assertNull(previewed(7))
        coordinator.refresh()
        assertEquals(6L, tmuxState.value.currentPane?.generation)
        syncPage()
        feed("ls\r\n(src/gen6.rs:5:5) \r\n$ ")
        assertNull(previewed(7))
        assertEquals("/work/pane/src/gen6.rs", previewed(9))

        // Any ineligible publication (for example multi-pane) immediately revokes the anchor.
        pane = pane.copy(windowPanes = 2)
        coordinator.refresh()
        assertNull(previewed(9))
    }

    private fun registerExternalGalleryProvider(): Pair<Uri, Uri> {
        val pm = shadowOf(view.context.applicationContext.packageManager)
        pm.addOrUpdateProvider(ProviderInfo().apply {
            authority = "com.example.gallery.provider"
            packageName = "com.example.gallery"
            name = "com.example.gallery.Provider"
        })
        return Uri.parse("content://com.example.gallery.provider/images/a.png") to
            Uri.parse("content://com.example.gallery.provider/images/b.png")
    }

    private fun imageClip(vararg uris: Uri): ClipData =
        ClipData(ClipDescription("photo", arrayOf("image/png")), ClipData.Item(uris.first())).also { c ->
            uris.drop(1).forEach { c.addItem(ClipData.Item(it)) }
        }

    @Test fun uploadPasteConsentBindsToExactClipboardGenerationAndOverflowFocusHandoff() {
        val (imageA, imageB) = registerExternalGalleryProvider()
        val uploads = mutableListOf<Pair<List<Uri>, Boolean>>()
        controller.canUploadAttachments = { true }
        controller.onAttachments = { uris, announced -> uploads += uris to announced }
        val cm = view.context.getSystemService(ClipboardManager::class.java)

        // 1. Direct generation-bound token checks across unchanged, same-MIME, multi-file, text->file, and file->text swaps.
        cm.setPrimaryClip(imageClip(imageA))
        val consentA = controller.selectionPasteState()
        assertTrue(consentA.canPaste && consentA.announcesUpload)
        assertNotNull(consentA.token)
        controller.pasteFromMenu(view.currentSession, expectedUpload = true, token = consentA.token)
        assertEquals(listOf(listOf(imageA) to true), uploads)
        uploads.clear()

        cm.setPrimaryClip(imageClip(imageA))
        val beforeSameMimeSwap = controller.selectionPasteState()
        cm.setPrimaryClip(imageClip(imageB))
        controller.pasteFromMenu(view.currentSession, expectedUpload = true, token = beforeSameMimeSwap.token)
        assertEquals(listOf(listOf(imageB) to false), uploads)
        uploads.clear()

        cm.setPrimaryClip(imageClip(imageA))
        val beforeMultiSwap = controller.selectionPasteState()
        cm.setPrimaryClip(imageClip(imageA, imageB))
        controller.pasteFromMenu(view.currentSession, expectedUpload = true, token = beforeMultiSwap.token)
        assertEquals(listOf(listOf(imageA, imageB) to false), uploads)
        uploads.clear()

        cm.setPrimaryClip(ClipData.newPlainText("note", "echo ok"))
        val beforeTextToFileSwap = controller.selectionPasteState()
        assertFalse(beforeTextToFileSwap.announcesUpload)
        assertNull(beforeTextToFileSwap.token)
        cm.setPrimaryClip(imageClip(imageB))
        controller.pasteFromMenu(view.currentSession, expectedUpload = false, token = beforeTextToFileSwap.token)
        assertEquals(listOf(listOf(imageB) to false), uploads)
        uploads.clear()

        cm.setPrimaryClip(imageClip(imageA))
        val beforeFileToTextSwap = controller.selectionPasteState()
        output.reset()
        cm.setPrimaryClip(ClipData.newPlainText("osc52", "rm -rf /\n"))
        controller.pasteFromMenu(view.currentSession, expectedUpload = true, token = beforeFileToTextSwap.token)
        assertEquals(0, output.size())
        assertTrue(uploads.isEmpty())

        // 2. Real TerminalTopBarOverflowMenu focus handoff, pre-popup host focus bounce (SF-R2-1),
        // external popup focus loss, unfocused open, same-MIME swap, lifecycle pause, and disabled states.
        val compController = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        val compActivity = compController.get()
        val frameClock = androidx.compose.runtime.BroadcastFrameClock()
        val recomposerScope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Main.immediate + frameClock)
        val recomposer = androidx.compose.runtime.Recomposer(recomposerScope.coroutineContext)
        recomposerScope.launch { recomposer.runRecomposeAndApplyChanges() }
        var frameNanos = 1_000_000L
        try {
            var sessionKey by mutableStateOf("s1")
            var canSendPaste by mutableStateOf(true)
            val composeView = ComposeView(compActivity).apply {
                setParentCompositionContext(recomposer)
                setContent {
                    MokeTheme(darkTheme = true) {
                        TerminalTopBarOverflowMenu(
                            sessionKey = sessionKey,
                            controller = controller,
                            canSendPaste = canSendPaste,
                            isTelnet = false,
                            fontSizeSp = 14f,
                            extraKeysVisible = true,
                            onPaste = { expectedUpload, token ->
                                if (canSendPaste) {
                                    controller.pasteFromMenu(view.currentSession, expectedUpload, token)
                                }
                            },
                        )
                    }
                }
            }
            compActivity.setContentView(composeView, FrameLayout.LayoutParams(800, 500))
            compController.windowFocusChanged(true)
            assertTrue(composeView.hasWindowFocus())

            fun collectRoots(v: View, out: MutableList<RootForTest>) {
                if (v is RootForTest) out += v
                if (v is android.view.ViewGroup) {
                    for (i in 0 until v.childCount) collectRoots(v.getChildAt(i), out)
                }
            }
            fun searchTag(node: SemanticsNode, target: String): SemanticsNode? {
                if (node.config.getOrNull(SemanticsProperties.TestTag) == target) return node
                for (child in node.children) searchTag(child, target)?.let { return it }
                return null
            }
            fun findPopupDecor(): View =
                android.view.inspector.WindowInspector.getGlobalWindowViews().first { candidate ->
                    if (candidate === compActivity.window.decorView || candidate === view.rootView) return@first false
                    val roots = mutableListOf<RootForTest>()
                    collectRoots(candidate, roots)
                    roots.any { searchTag(it.semanticsOwner.unmergedRootSemanticsNode, "menu_paste") != null }
                }
            fun setPopupWindowFocus(focused: Boolean) {
                val popup = findPopupDecor()
                val viewRoot = checkNotNull(popup.parent)
                val wf = viewRoot.javaClass.methods.first { it.name == "windowFocusChanged" }
                when (wf.parameterCount) {
                    1 -> wf.invoke(viewRoot, focused)
                    2 -> wf.invoke(viewRoot, focused, true)
                    else -> error("Unexpected windowFocusChanged signature: $wf")
                }
                main.idleFor(Duration.ofMillis(16))
                assertEquals(focused, popup.hasWindowFocus())
            }
            fun measureCompose() {
                repeat(3) {
                    androidx.compose.runtime.snapshots.Snapshot.sendApplyNotifications()
                    frameNanos += 16_000_000L
                    frameClock.sendFrame(frameNanos)
                    main.idleFor(Duration.ofMillis(16))
                }
                composeView.measure(
                    View.MeasureSpec.makeMeasureSpec(800, View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(500, View.MeasureSpec.EXACTLY),
                )
                composeView.layout(0, 0, 800, 500)
                for (popup in android.view.inspector.WindowInspector.getGlobalWindowViews()) {
                    if (popup !== compActivity.window.decorView && popup !== view.rootView) {
                        popup.measure(
                            View.MeasureSpec.makeMeasureSpec(800, View.MeasureSpec.AT_MOST),
                            View.MeasureSpec.makeMeasureSpec(500, View.MeasureSpec.AT_MOST),
                        )
                        popup.layout(0, 0, popup.measuredWidth.coerceAtLeast(1), popup.measuredHeight.coerceAtLeast(1))
                    }
                }
                repeat(3) {
                    androidx.compose.runtime.snapshots.Snapshot.sendApplyNotifications()
                    frameNanos += 16_000_000L
                    frameClock.sendFrame(frameNanos)
                    main.idleFor(Duration.ofMillis(16))
                }
            }
            fun findTagAcrossRoots(target: String): SemanticsNode? {
                val roots = mutableListOf<RootForTest>()
                collectRoots(composeView, roots)
                for (popup in android.view.inspector.WindowInspector.getGlobalWindowViews()) {
                    if (popup !== view.rootView) collectRoots(popup, roots)
                }
                for (r in roots) searchTag(r.semanticsOwner.unmergedRootSemanticsNode, target)?.let { return it }
                return null
            }
            measureCompose()

            // Empty clipboard disables menu_paste.
            cm.clearPrimaryClip()
            assertTrue(checkNotNull(findTagAcrossRoots("top_bar_overflow")).config[SemanticsActions.OnClick].action!!.invoke())
            measureCompose()
            assertNotNull(checkNotNull(findTagAcrossRoots("menu_paste")).config.getOrNull(SemanticsProperties.Disabled))

            // Plain text clip pastes normally.
            sessionKey = "s_text"
            output.reset()
            cm.setPrimaryClip(ClipData.newPlainText("cmd", "echo menu"))
            measureCompose()
            assertTrue(checkNotNull(findTagAcrossRoots("top_bar_overflow")).config[SemanticsActions.OnClick].action!!.invoke())
            measureCompose()
            assertTrue(checkNotNull(findTagAcrossRoots("menu_paste")).config[SemanticsActions.OnClick].action!!.invoke())
            measureCompose()
            assertEquals("echo menu", output.toString(Charsets.UTF_8))
            output.reset()

            // M5: Focused file clip with Activity (true -> false) -> Popup (false -> true) handoff grants consent.
            sessionKey = "s2"
            compController.windowFocusChanged(true)
            cm.setPrimaryClip(imageClip(imageA))
            measureCompose()
            assertTrue(checkNotNull(findTagAcrossRoots("top_bar_overflow")).config[SemanticsActions.OnClick].action!!.invoke())
            measureCompose()
            compController.windowFocusChanged(false)
            setPopupWindowFocus(true)
            measureCompose()
            assertTrue(checkNotNull(findTagAcrossRoots("menu_paste")).config[SemanticsActions.OnClick].action!!.invoke())
            measureCompose()
            compController.windowFocusChanged(true)
            assertEquals(listOf(listOf(imageA) to true), uploads)
            uploads.clear()

            // SF-R2-1: Pre-registered host focus listener catches host false -> true bounce BEFORE Popup composes!
            cm.setPrimaryClip(imageClip(imageA))
            assertTrue(checkNotNull(findTagAcrossRoots("top_bar_overflow")).config[SemanticsActions.OnClick].action!!.invoke())
            // Note: BEFORE measureCompose() composes the Popup content, host loses and regains focus:
            compController.windowFocusChanged(false)
            compController.windowFocusChanged(true)
            measureCompose()
            compController.windowFocusChanged(false)
            setPopupWindowFocus(true)
            measureCompose()
            assertTrue(checkNotNull(findTagAcrossRoots("menu_paste")).config[SemanticsActions.OnClick].action!!.invoke())
            measureCompose()
            compController.windowFocusChanged(true)
            assertEquals(listOf(listOf(imageA) to false), uploads)
            uploads.clear()

            // M5: External popup focus loss (true -> false -> true) permanently revokes upload consent.
            cm.setPrimaryClip(imageClip(imageA))
            assertTrue(checkNotNull(findTagAcrossRoots("top_bar_overflow")).config[SemanticsActions.OnClick].action!!.invoke())
            measureCompose()
            compController.windowFocusChanged(false)
            setPopupWindowFocus(true)
            setPopupWindowFocus(false)
            setPopupWindowFocus(true)
            measureCompose()
            assertTrue(checkNotNull(findTagAcrossRoots("menu_paste")).config[SemanticsActions.OnClick].action!!.invoke())
            measureCompose()
            compController.windowFocusChanged(true)
            assertEquals(listOf(listOf(imageA) to false), uploads)
            uploads.clear()

            // Unfocused host open never mints upload consent when popup later focuses.
            compController.windowFocusChanged(false)
            cm.setPrimaryClip(imageClip(imageA))
            assertTrue(checkNotNull(findTagAcrossRoots("top_bar_overflow")).config[SemanticsActions.OnClick].action!!.invoke())
            measureCompose()
            setPopupWindowFocus(true)
            measureCompose()
            assertTrue(checkNotNull(findTagAcrossRoots("menu_paste")).config[SemanticsActions.OnClick].action!!.invoke())
            measureCompose()
            compController.windowFocusChanged(true)
            assertEquals(listOf(listOf(imageA) to false), uploads)
            uploads.clear()

            // Same-MIME swap while open downgrades consent; file -> text swap without recomposing aborts completely.
            cm.setPrimaryClip(imageClip(imageA))
            assertTrue(checkNotNull(findTagAcrossRoots("top_bar_overflow")).config[SemanticsActions.OnClick].action!!.invoke())
            measureCompose()
            compController.windowFocusChanged(false)
            setPopupWindowFocus(true)
            cm.setPrimaryClip(imageClip(imageB))
            measureCompose()
            assertTrue(checkNotNull(findTagAcrossRoots("menu_paste")).config[SemanticsActions.OnClick].action!!.invoke())
            measureCompose()
            compController.windowFocusChanged(true)
            assertEquals(listOf(listOf(imageB) to false), uploads)
            uploads.clear()

            output.reset()
            cm.setPrimaryClip(imageClip(imageA))
            assertTrue(checkNotNull(findTagAcrossRoots("top_bar_overflow")).config[SemanticsActions.OnClick].action!!.invoke())
            measureCompose()
            compController.windowFocusChanged(false)
            setPopupWindowFocus(true)
            measureCompose()
            val staleUploadNode = checkNotNull(findTagAcrossRoots("menu_paste"))
            cm.setPrimaryClip(ClipData.newPlainText("osc52", "rm -rf /\n"))
            assertTrue(staleUploadNode.config[SemanticsActions.OnClick].action!!.invoke())
            measureCompose()
            compController.windowFocusChanged(true)
            assertEquals(0, output.size())
            assertTrue(uploads.isEmpty())

            // Lifecycle pause revokes consent; canSendPaste = false disables menu_paste.
            cm.setPrimaryClip(imageClip(imageA))
            assertTrue(checkNotNull(findTagAcrossRoots("top_bar_overflow")).config[SemanticsActions.OnClick].action!!.invoke())
            measureCompose()
            compController.pause()
            compController.resume()
            measureCompose()
            assertTrue(checkNotNull(findTagAcrossRoots("menu_paste")).config[SemanticsActions.OnClick].action!!.invoke())
            measureCompose()
            assertEquals(listOf(listOf(imageA) to false), uploads)
            uploads.clear()

            canSendPaste = false
            measureCompose()
            assertTrue(checkNotNull(findTagAcrossRoots("top_bar_overflow")).config[SemanticsActions.OnClick].action!!.invoke())
            measureCompose()
            assertNotNull(checkNotNull(findTagAcrossRoots("menu_paste")).config.getOrNull(SemanticsProperties.Disabled))
            sessionKey = "closed"
            measureCompose()
        } finally {
            recomposer.cancel()
            recomposerScope.cancel()
            compController.pause().stop().destroy()
            main.idleFor(java.time.Duration.ofMillis(50))
        }
    }

    @Test fun overflowMenuTouchPressFileToTextSwapCancelsInFlightClickWithPositiveControl() {
        val (imageA, _) = registerExternalGalleryProvider()
        val uploads = mutableListOf<Pair<List<Uri>, Boolean>>()
        controller.canUploadAttachments = { true }
        controller.onAttachments = { uris, announced -> uploads += uris to announced }
        val cm = view.context.getSystemService(ClipboardManager::class.java)

        val compController = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        val compActivity = compController.get()
        val frameClock = androidx.compose.runtime.BroadcastFrameClock()
        val recomposerScope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Main.immediate + frameClock)
        val recomposer = androidx.compose.runtime.Recomposer(recomposerScope.coroutineContext)
        recomposerScope.launch { recomposer.runRecomposeAndApplyChanges() }
        var frameNanos = 1_000_000L
        try {
            val composeView = ComposeView(compActivity).apply {
                setParentCompositionContext(recomposer)
                setContent {
                    MokeTheme(darkTheme = true) {
                        TerminalTopBarOverflowMenu(
                            sessionKey = "touch-s1",
                            controller = controller,
                            canSendPaste = true,
                            isTelnet = false,
                            fontSizeSp = 14f,
                            extraKeysVisible = true,
                            onPaste = { expectedUpload, token ->
                                controller.pasteFromMenu(view.currentSession, expectedUpload, token)
                            },
                        )
                    }
                }
            }
            compActivity.setContentView(composeView, FrameLayout.LayoutParams(800, 500))
            compController.windowFocusChanged(true)

            fun collectRoots(v: View, out: MutableList<RootForTest>) {
                if (v is RootForTest) out += v
                if (v is android.view.ViewGroup) {
                    for (i in 0 until v.childCount) collectRoots(v.getChildAt(i), out)
                }
            }
            fun searchTag(node: SemanticsNode, target: String): SemanticsNode? {
                if (node.config.getOrNull(SemanticsProperties.TestTag) == target) return node
                for (child in node.children) searchTag(child, target)?.let { return it }
                return null
            }
            fun collectTexts(node: SemanticsNode): List<String> {
                val own = node.config.getOrNull(SemanticsProperties.Text)?.map { it.text }.orEmpty()
                return own + node.children.flatMap(::collectTexts)
            }
            fun findPopupDecorWithMenuPaste(): Pair<View, SemanticsNode> {
                for (candidate in android.view.inspector.WindowInspector.getGlobalWindowViews()) {
                    if (candidate === compActivity.window.decorView || candidate === view.rootView) continue
                    val roots = mutableListOf<RootForTest>()
                    collectRoots(candidate, roots)
                    for (r in roots) {
                        val hit = searchTag(r.semanticsOwner.unmergedRootSemanticsNode, "menu_paste")
                        if (hit != null) return candidate to hit
                    }
                }
                error("Popup window containing menu_paste not found")
            }
            fun setPopupWindowFocus(focused: Boolean) {
                val (popup, _) = findPopupDecorWithMenuPaste()
                val viewRoot = checkNotNull(popup.parent)
                val wf = viewRoot.javaClass.methods.first { it.name == "windowFocusChanged" }
                when (wf.parameterCount) {
                    1 -> wf.invoke(viewRoot, focused)
                    2 -> wf.invoke(viewRoot, focused, true)
                    else -> error("Unexpected windowFocusChanged signature: $wf")
                }
                main.idleFor(Duration.ofMillis(16))
                assertEquals(focused, popup.hasWindowFocus())
            }
            fun measureCompose() {
                repeat(3) {
                    androidx.compose.runtime.snapshots.Snapshot.sendApplyNotifications()
                    frameNanos += 16_000_000L
                    frameClock.sendFrame(frameNanos)
                    main.idleFor(Duration.ofMillis(16))
                }
                composeView.measure(
                    View.MeasureSpec.makeMeasureSpec(800, View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(500, View.MeasureSpec.EXACTLY),
                )
                composeView.layout(0, 0, 800, 500)
                for (popup in android.view.inspector.WindowInspector.getGlobalWindowViews()) {
                    if (popup !== compActivity.window.decorView && popup !== view.rootView) {
                        popup.measure(
                            View.MeasureSpec.makeMeasureSpec(800, View.MeasureSpec.AT_MOST),
                            View.MeasureSpec.makeMeasureSpec(500, View.MeasureSpec.AT_MOST),
                        )
                        popup.layout(0, 0, popup.measuredWidth.coerceAtLeast(1), popup.measuredHeight.coerceAtLeast(1))
                    }
                }
                repeat(3) {
                    androidx.compose.runtime.snapshots.Snapshot.sendApplyNotifications()
                    frameNanos += 16_000_000L
                    frameClock.sendFrame(frameNanos)
                    main.idleFor(Duration.ofMillis(16))
                }
            }
            fun findOverflowTrigger(): SemanticsNode {
                val roots = mutableListOf<RootForTest>()
                collectRoots(composeView, roots)
                return checkNotNull(roots.firstNotNullOfOrNull { searchTag(it.semanticsOwner.unmergedRootSemanticsNode, "top_bar_overflow") })
            }
            measureCompose()

            // Positive control (MF-R2-4): dispatching real ACTION_DOWN + ACTION_UP to popupDecor on unchanged plain text
            // triggers menu_paste and writes "echo touch-ok" to the terminal.
            output.reset()
            cm.setPrimaryClip(ClipData.newPlainText("cmd", "echo touch-ok"))
            assertTrue(findOverflowTrigger().config[SemanticsActions.OnClick].action!!.invoke())
            measureCompose()
            compController.windowFocusChanged(false)
            setPopupWindowFocus(true)
            measureCompose()
            val (controlPopup, controlNode) = findPopupDecorWithMenuPaste()
            assertEquals(listOf(view.context.getString(com.briqt.moke.R.string.paste_text)), collectTexts(controlNode))
            val controlBounds = controlNode.boundsInRoot
            val controlX = (controlBounds.left + controlBounds.right) * 0.5f
            val controlY = (controlBounds.top + controlBounds.bottom) * 0.5f
            assertTrue("menu_paste bounds must have positive area", controlBounds.width > 0f && controlBounds.height > 0f)
            MotionEvent.obtain(10_000L, 10_000L, MotionEvent.ACTION_DOWN, controlX, controlY, 0).also {
                assertTrue(controlPopup.dispatchTouchEvent(it))
                it.recycle()
            }
            measureCompose()
            MotionEvent.obtain(10_000L, 10_040L, MotionEvent.ACTION_UP, controlX, controlY, 0).also {
                assertTrue(controlPopup.dispatchTouchEvent(it))
                it.recycle()
            }
            measureCompose()
            assertEquals("echo touch-ok", output.toString(Charsets.UTF_8))
            output.reset()
            compController.windowFocusChanged(true)
            measureCompose()

            // MF1 + MF-R2-4: Same window, coordinates, and event sequence when clipboard swaps from file to text
            // while pointer is pressed DOWN: recomposes node to plain "Paste" via key(itemAnnouncesUpload) and
            // cancels the in-flight press so ACTION_UP writes zero bytes and starts zero uploads.
            cm.setPrimaryClip(imageClip(imageA))
            assertTrue(findOverflowTrigger().config[SemanticsActions.OnClick].action!!.invoke())
            measureCompose()
            compController.windowFocusChanged(false)
            setPopupWindowFocus(true)
            measureCompose()
            val (popupDecor, beforeSwapNode) = findPopupDecorWithMenuPaste()
            assertEquals(listOf(view.context.getString(com.briqt.moke.R.string.attach_paste_upload)), collectTexts(beforeSwapNode))
            val downBounds = beforeSwapNode.boundsInRoot
            val cx = (downBounds.left + downBounds.right) * 0.5f
            val cy = (downBounds.top + downBounds.bottom) * 0.5f
            val downTime = 20_000L
            MotionEvent.obtain(downTime, downTime, MotionEvent.ACTION_DOWN, cx, cy, 0).also {
                assertTrue(popupDecor.dispatchTouchEvent(it))
                it.recycle()
            }
            measureCompose()
            cm.setPrimaryClip(ClipData.newPlainText("osc52", "echo swapped-on-up\n"))
            measureCompose()
            val (_, afterSwapNode) = findPopupDecorWithMenuPaste()
            assertEquals(listOf(view.context.getString(com.briqt.moke.R.string.paste_text)), collectTexts(afterSwapNode))
            MotionEvent.obtain(downTime, downTime + 40L, MotionEvent.ACTION_UP, cx, cy, 0).also {
                assertTrue(popupDecor.dispatchTouchEvent(it))
                it.recycle()
            }
            measureCompose()
            assertEquals(0, output.size())
            assertTrue(uploads.isEmpty())
        } finally {
            recomposer.cancel()
            recomposerScope.cancel()
            compController.pause().stop().destroy()
            main.idleFor(java.time.Duration.ofMillis(50))
        }
    }

    @Test fun nativeActionModeRejectsSwappedAndStaleUploadCallbacks() {
        val (imageA, _) = registerExternalGalleryProvider()
        val uploads = mutableListOf<Pair<List<Uri>, Boolean>>()
        controller.canUploadAttachments = { true }
        controller.onAttachments = { uris, announced -> uploads += uris to announced }
        val cm = view.context.getSystemService(ClipboardManager::class.java)

        // M6 on native ActionMode: file -> plain text swap without mode.invalidate() aborts without pasting text.
        feed("\r\nplainword ")
        cm.setPrimaryClip(imageClip(imageA))
        press(true, row = 1)
        val am = checkNotNull(cursors().actionMode)
        val amPasteItem = checkNotNull(am.menu.findItem(TerminalController.ITEM_PASTE_UPLOAD))
        assertEquals(view.context.getString(com.briqt.moke.R.string.attach_paste_upload), amPasteItem.title.toString())
        output.reset()
        cm.setPrimaryClip(ClipData.newPlainText("osc52", "rm -rf /\n"))
        am.menu.performIdentifierAction(TerminalController.ITEM_PASTE_UPLOAD, 0)
        assertEquals(0, output.size())
        assertTrue(uploads.isEmpty())
        view.dismissTextSelectionMode()

        // MF2 on native ActionMode: stale upload MenuItem callback delivered AFTER mode.invalidate() refreshed
        // the menu to plain Paste is rejected because ITEM_PASTE_UPLOAD != ITEM_PASTE_PLAIN.
        cm.setPrimaryClip(imageClip(imageA))
        press(true, row = 1)
        val am2 = checkNotNull(cursors().actionMode)
        val staleAmUploadItem = checkNotNull(am2.menu.findItem(TerminalController.ITEM_PASTE_UPLOAD))
        output.reset()
        cm.setPrimaryClip(ClipData.newPlainText("osc52", "echo stale-am-callback\n"))
        am2.invalidate()
        assertNotNull(am2.menu.findItem(TerminalController.ITEM_PASTE_PLAIN))
        val amCallbackField = am2.javaClass.declaredFields.firstOrNull { android.view.ActionMode.Callback::class.java.isAssignableFrom(it.type) }
            ?: checkNotNull(am2.javaClass.superclass).declaredFields.first { android.view.ActionMode.Callback::class.java.isAssignableFrom(it.type) }
        amCallbackField.isAccessible = true
        val amCallback = amCallbackField.get(am2) as android.view.ActionMode.Callback
        amCallback.onActionItemClicked(am2, staleAmUploadItem)
        assertEquals(0, output.size())
        assertTrue(uploads.isEmpty())
        view.dismissTextSelectionMode()
    }

    @Test fun boundPasteSessionFocusHandoffAndRevocationStateMachine() {
        val (imageA, _) = registerExternalGalleryProvider()
        val uploads = mutableListOf<Pair<List<Uri>, Boolean>>()
        controller.canUploadAttachments = { true }
        controller.onAttachments = { uris, announced -> uploads += uris to announced }
        val cm = view.context.getSystemService(ClipboardManager::class.java)

        // MF3 + SF-R2-1: BoundPasteSession state machine checks with explicit popupFocused argument.
        cm.setPrimaryClip(imageClip(imageA))
        val prePopupDirect = controller.createBoundPasteSession(bound = true, initiallyFocused = true, awaitPopupFocus = true)
        assertNull(prePopupDirect.activeToken(popupFocused = false))
        assertNull(prePopupDirect.activeToken(popupFocused = true))

        val prePopupFocused = controller.createBoundPasteSession(bound = true, initiallyFocused = true, awaitPopupFocus = true)
        assertNotNull(prePopupFocused.activeToken(popupFocused = true))

        val prePopupUnfocused = controller.createBoundPasteSession(bound = true, initiallyFocused = false, awaitPopupFocus = true)
        assertNull(prePopupUnfocused.activeToken(popupFocused = false))
        assertNull(prePopupUnfocused.activeToken(popupFocused = true))

        val prePopupHostBounce = controller.createBoundPasteSession(bound = true, initiallyFocused = true, awaitPopupFocus = true)
        prePopupHostBounce.onHostFocusChanged(false)
        prePopupHostBounce.onHostFocusChanged(true)
        prePopupHostBounce.onPopupFocusChanged(true)
        assertNull(prePopupHostBounce.activeToken(popupFocused = true))

        val unfocusedSession = controller.createBoundPasteSession(bound = true, initiallyFocused = false)
        val afterFocusState = unfocusedSession.currentState(windowFocused = true, clipVersion = controller.clipboardVersion.value)
        assertTrue(afterFocusState.announcesUpload)
        assertNull(afterFocusState.token)
        controller.pasteFromMenu(view.currentSession, expectedUpload = true, token = afterFocusState.token)
        assertEquals(listOf(listOf(imageA) to false), uploads)
        uploads.clear()

        cm.setPrimaryClip(imageClip(imageA))
        val bounceSession = controller.createBoundPasteSession(bound = true, initiallyFocused = true)
        assertNotNull(bounceSession.activeToken(popupFocused = true))
        bounceSession.revoke()
        assertNull(bounceSession.activeToken(popupFocused = true))
        val afterBounceState = bounceSession.currentState(windowFocused = true, clipVersion = controller.clipboardVersion.value)
        assertTrue(afterBounceState.announcesUpload)
        assertNull(afterBounceState.token)
        controller.pasteFromMenu(view.currentSession, expectedUpload = true, token = bounceSession.activeToken(popupFocused = true))
        assertEquals(listOf(listOf(imageA) to false), uploads)
    }

    @Test fun scrollPreservesJoinedSelectionAndRefreshValidatesActionSetsAndTapHighlights() {
        view.mEmulator.resize(56, 8, 10, 20)
        var shown: ContentSelection? = null
        controller.onEntitySelected = { shown = it }
        feed("官方文档：https://portal.example.org/docs/getting-sta   \r\nrted\r\n")

        // Single-tap temporary highlight spans clear and notify mokeOnUserInput on terminal input (R2-N2).
        var unboundMenuOpen = true
        view.mokeOnUserInput = Runnable { unboundMenuOpen = false }
        view.setTapHighlightSpans(intArrayOf(0, 10, 52, 1, 0, 3))
        assertArrayEquals(intArrayOf(0, 10, 52, 1, 0, 3), view.tapHighlightSpans)
        view.mokePrepareForUserInput()
        assertNull(view.tapHighlightSpans)
        assertFalse(unboundMenuOpen)
        view.mokeOnUserInput = null

        view.setTapHighlightSpans(intArrayOf(0, 10, 52, 1, 0, 3))
        assertArrayEquals(intArrayOf(0, 10, 52, 1, 0, 3), view.tapHighlightSpans)

        val downEvent = MotionEvent.obtain(0, 1, MotionEvent.ACTION_DOWN, view.getPointX(15).toFloat(), view.getPointY(0) + 2f, 0)
        try { view.startTextSelectionMode(downEvent) } finally { downEvent.recycle() }
        assertNull(view.tapHighlightSpans)

        val selected = checkNotNull(shown)
        val session = EntityMenuSession(selected.hit)
        assertEquals(0, session.choice)
        assertArrayEquals(intArrayOf(0, 10, 52, 1, 0, 3), view.selectionSpans)

        // Scroll output so rows 0..1 move into scrollback history; refresh + syncHit shift all joined rows together.
        val shiftLines = 7
        feed("\r\n".repeat(shiftLines))
        view.draw(android.graphics.Canvas())
        assertTrue(controller.current(selected))
        session.syncHit(selected.hit)
        assertEquals(0, session.choice)
        val expectedRow0 = selected.hit.spans.first().row
        assertTrue(expectedRow0 < 0)
        assertArrayEquals(intArrayOf(expectedRow0, 10, 52, expectedRow0 + 1, 0, 3), view.selectionSpans)
        val sel = IntArray(4)
        cursors().getSelectors(sel)
        assertArrayEquals(intArrayOf(expectedRow0, expectedRow0 + 1, 10, 3), sel)
        assertEquals("https://portal.example.org/docs/getting-started", view.selectedText)

        controller.performContentAction(TextAction.COPY_LINK, selected, choice = session.choice)
        val cm = view.context.getSystemService(ClipboardManager::class.java)
        assertEquals("https://portal.example.org/docs/getting-started", cm.primaryClip?.getItemAt(0)?.text)
        view.dismissTextSelectionMode()

        // ContentSelection.refresh rejects a selection whose offered action set changed (e.g. forwarding lost).
        setup()
        var forwardable = true
        controller.canForwardLink = { forwardable }
        controller.onEntitySelected = { shown = it }
        feed("\r\nhttp://localhost:5173/app end")
        press(true)
        val localLink = checkNotNull(shown)
        assertTrue(TextAction.FORWARD_OPEN in localLink.hit.actions)
        forwardable = false
        assertFalse(controller.current(localLink))
    }

    @Test fun headlessNativeActionModeWithholdsCutExternalActionsWhileKeepingCleanLinksOpenable() {
        // Without a Compose EntityActionMenu (`onEntitySelected == null`), a possibly cut URL at the right edge
        // conservatively withholds OPEN while keeping COPY_LINK working (without PASTE).
        controller.onEntitySelected = null
        view.mEmulator.resize(30, 6, 10, 20)
        feed("https://example.org/a/very/lon\r\n$ ")
        val downCut = MotionEvent.obtain(0, 1, MotionEvent.ACTION_DOWN, view.getPointX(10).toFloat(), view.getPointY(0) + 2f, 0)
        try { view.startTextSelectionMode(downCut) } finally { downCut.recycle() }
        val modeCut = checkNotNull(cursors().actionMode)
        assertNull(modeCut.menu.findItem(TextAction.OPEN.ordinal + 1))
        assertNull(modeCut.menu.findItem(TextAction.PASTE.ordinal + 1))
        assertNotNull(modeCut.menu.findItem(TextAction.COPY_LINK.ordinal + 1))
        modeCut.menu.performIdentifierAction(TextAction.COPY_LINK.ordinal + 1, 0)
        val cm = view.context.getSystemService(ClipboardManager::class.java)
        assertEquals("https://example.org/a/very/lon", cm.primaryClip?.getItemAt(0)?.text)

        // Clean visible URLs (including chained assignment and cross-line inferred join) remain directly openable.
        setup()
        opened.clear()
        controller.onEntitySelected = null
        view.mEmulator.resize(56, 8, 10, 20)
        feed("官方文档：https://portal.example.org/docs/getting-sta   \r\nrted\r\n")
        val downJoined = MotionEvent.obtain(0, 1, MotionEvent.ACTION_DOWN, view.getPointX(15).toFloat(), view.getPointY(0) + 2f, 0)
        try { view.startTextSelectionMode(downJoined) } finally { downJoined.recycle() }
        val modeJoined = checkNotNull(cursors().actionMode)
        assertNotNull(modeJoined.menu.findItem(TextAction.OPEN.ordinal + 1))
        assertNotNull(modeJoined.menu.findItem(TextAction.COPY_LINK.ordinal + 1))
        assertNull(modeJoined.menu.findItem(TextAction.PASTE.ordinal + 1))
        modeJoined.menu.performIdentifierAction(TextAction.OPEN.ordinal + 1, 0)
        assertEquals(listOf("https://portal.example.org/docs/getting-started"), opened)

        // When both Compose entity menu and open callback are absent and forwarding is unavailable,
        // every URL offers COPY_LINK only without OPEN, FORWARD_OPEN, or PASTE.
        for (urlText in listOf(
            "http://localhost:8080 ",
            "https://example.org/docs ",
        )) {
            setup()
            controller.onEntitySelected = null
            controller.onContentAction = null
            controller.canForwardLink = { false }
            feed("\r\n$urlText")
            val down = MotionEvent.obtain(0, 1, MotionEvent.ACTION_DOWN, view.getPointX(6).toFloat(), view.getPointY(1) + 2f, 0)
            try { view.startTextSelectionMode(down) } finally { down.recycle() }
            val mode = checkNotNull(cursors().actionMode)
            assertNull(urlText, mode.menu.findItem(TextAction.OPEN.ordinal + 1))
            assertNull(urlText, mode.menu.findItem(TextAction.FORWARD_OPEN.ordinal + 1))
            assertNull(urlText, mode.menu.findItem(TextAction.PASTE.ordinal + 1))
            assertNotNull(urlText, mode.menu.findItem(TextAction.COPY_LINK.ordinal + 1))
            view.dismissTextSelectionMode()
        }
    }

    @Test fun taintedUrlShapedPlainTextAndBlankLongPressTransitionToCopyOnlyOnHandleDrag() {
        for (tainted in listOf(
            "https://example.org/a\u202Eb",
            "https://example.org\u2060\uFF1A\uFF18\uFF10",
        )) {
            setup()
            var entityShown: ContentSelection? = null
            controller.onEntitySelected = { entityShown = it }
            feed("\r\n$tainted end")
            val down = MotionEvent.obtain(0, 1, MotionEvent.ACTION_DOWN, view.getPointX(6).toFloat(), view.getPointY(1) + 2f, 0)
            try { view.startTextSelectionMode(down) } finally { down.recycle() }
            assertNull(tainted, entityShown)
            val cursors = cursors()
            val mode = checkNotNull(cursors.actionMode)
            assertNotNull(tainted, mode.menu.findItem(TextAction.COPY.ordinal + 1))
            assertNotNull(tainted, mode.menu.findItem(TextAction.PASTE.ordinal + 1))

            // Dragging a selection handle transitions to free selection ([COPY] only, no PASTE).
            val end = cursors.javaClass.getDeclaredField("mEndHandle").apply { isAccessible = true }
                .get(cursors) as TextSelectionHandleView
            cursors.updatePosition(end, view.getPointX(10), view.getPointY(1) + 1)
            cursors.render()
            assertNotNull(tainted, mode.menu.findItem(TextAction.COPY.ordinal + 1))
            assertNull(tainted, mode.menu.findItem(TextAction.PASTE.ordinal + 1))
            view.dismissTextSelectionMode()
        }

        // Blank cell long-press offers [PASTE] only (no meaningless COPY); dragging across cells switches to [COPY] only,
        // and dragging back to the original cell keeps [COPY] only.
        setup()
        feed("\r\n   hello")
        val downBlank = MotionEvent.obtain(0, 1, MotionEvent.ACTION_DOWN, view.getPointX(1).toFloat(), view.getPointY(1) + 2f, 0)
        try { view.startTextSelectionMode(downBlank) } finally { downBlank.recycle() }
        val blankCursors = cursors()
        val blankMode = checkNotNull(blankCursors.actionMode)
        assertNull(blankMode.menu.findItem(TextAction.COPY.ordinal + 1))
        assertNotNull(blankMode.menu.findItem(TextAction.PASTE.ordinal + 1))

        val endHandle = blankCursors.javaClass.getDeclaredField("mEndHandle").apply { isAccessible = true }
            .get(blankCursors) as TextSelectionHandleView
        blankCursors.updatePosition(endHandle, view.getPointX(5), view.getPointY(1) + 1)
        blankCursors.render()
        assertNotNull(blankMode.menu.findItem(TextAction.COPY.ordinal + 1))
        assertNull(blankMode.menu.findItem(TextAction.PASTE.ordinal + 1))

        blankCursors.updatePosition(endHandle, view.getPointX(1), view.getPointY(1) + 1)
        blankCursors.render()
        assertNotNull(blankMode.menu.findItem(TextAction.COPY.ordinal + 1))
        assertNull(blankMode.menu.findItem(TextAction.PASTE.ordinal + 1))
        view.dismissTextSelectionMode()
    }

    @Test fun mixedWrapFallbackUnclosedBracketsNonWebSchemesVariationDotsAndAdjacentMarkdownBehaveAccurately() {
        var shown: ContentSelection? = null

        // 1. Mixed margin + soft-wrap continuation failing parse propagates copy-only to row 0.
        setup()
        view.mEmulator.resize(29, 8, 10, 20)
        controller.onEntitySelected = { shown = it }
        feed("https://example.org/quickst  \r\n" + "a".repeat(29) + "b\u202Ec\r\n")
        val downMixed = MotionEvent.obtain(0, 1, MotionEvent.ACTION_DOWN, view.getPointX(8).toFloat(), view.getPointY(0) + 2f, 0)
        try { view.startTextSelectionMode(downMixed) } finally { downMixed.recycle() }
        val mixedHit = checkNotNull(shown).hit
        assertEquals("https://example.org/quickst", mixedHit.url)
        assertFalse(mixedHit.mayBeCut)
        assertEquals(listOf(TextAction.COPY_LINK), mixedHit.actions)
        view.dismissTextSelectionMode()

        // 2. Unclosed bracket embedded scheme across inferred 2-row seam -> copy-only on hit and candidates.
        setup()
        shown = null
        view.mEmulator.resize(25, 8, 10, 20)
        controller.onEntitySelected = { shown = it }
        feed("https://example.org/a(htt\r\nps://b.example/b?x=1\r\n\r\n")
        val downUnclosed = MotionEvent.obtain(0, 1, MotionEvent.ACTION_DOWN, view.getPointX(6).toFloat(), view.getPointY(0) + 2f, 0)
        try { view.startTextSelectionMode(downUnclosed) } finally { downUnclosed.recycle() }
        val unclosedHit = checkNotNull(shown).hit
        assertEquals(listOf(TextAction.COPY_LINK), unclosedHit.actions)
        assertTrue(unclosedHit.candidates.all { it.actions == listOf(TextAction.COPY_LINK) })
        view.dismissTextSelectionMode()

        // 3. Non-web scheme glued in token and variation selector splitting `..` truncation marker.
        for ((line, expectsCut) in listOf(
            "https://example.org/a,ftp://example.org/b end" to false,
            "https://docs.example.org/a.\uFE0F. end" to true,
        )) {
            setup()
            shown = null
            controller.onEntitySelected = { shown = it }
            feed("\r\n$line")
            val down = MotionEvent.obtain(0, 1, MotionEvent.ACTION_DOWN, view.getPointX(8).toFloat(), view.getPointY(1) + 2f, 0)
            try { view.startTextSelectionMode(down) } finally { down.recycle() }
            val hit = checkNotNull(shown).hit
            assertEquals(line, expectsCut, hit.mayBeCut)
            assertEquals(line, listOf(TextAction.COPY_LINK), hit.actions)
            view.dismissTextSelectionMode()
        }

        // 4. Bare-host adjacent Markdown links both recognize cleanly without false truncation.
        setup()
        view.mEmulator.resize(80, 6, 10, 20)
        controller.onEntitySelected = { shown = it }
        feed("\r\n[a](https://a.example)[b](https://b.example) ")
        for ((col, expectedUrl) in listOf(10 to "https://a.example", 34 to "https://b.example")) {
            shown = null
            val downMd = MotionEvent.obtain(0, 1, MotionEvent.ACTION_DOWN, view.getPointX(col).toFloat(), view.getPointY(1) + 2f, 0)
            try { view.startTextSelectionMode(downMd) } finally { downMd.recycle() }
            val mdHit = checkNotNull(shown).hit
            assertEquals(expectedUrl, mdHit.url)
            assertFalse(mdHit.mayBeCut)
            assertTrue(TextAction.OPEN in mdHit.actions && TextAction.COPY_LINK in mdHit.actions)
            view.dismissTextSelectionMode()
        }
    }

    @Test fun multiRowEntityToFreeSelectionClampsOutOfBoundsHandleColumnWithoutThrowing() {
        view.mEmulator.resize(29, 6, 10, 20)
        var shown: ContentSelection? = null
        controller.onEntitySelected = { shown = it }
        feed("https://example.org/quickst  \r\nart\r\n")
        val down = MotionEvent.obtain(0, 1, MotionEvent.ACTION_DOWN, view.getPointX(8).toFloat(), view.getPointY(0) + 2f, 0)
        try { view.startTextSelectionMode(down) } finally { down.recycle() }
        assertEquals("https://example.org/quickstart", checkNotNull(shown).hit.url)

        val cursors = cursors()
        val startHandle = cursors.javaClass.getDeclaredField("mStartHandle").apply { isAccessible = true }
            .get(cursors) as TextSelectionHandleView
        val endHandle = cursors.javaClass.getDeclaredField("mEndHandle").apply { isAccessible = true }
            .get(cursors) as TextSelectionHandleView
        val rawBeyond2x = Math.round(58f * view.mRenderer.fontWidth)
        val sel = IntArray(4)

        cursors.updatePosition(startHandle, rawBeyond2x, view.getPointY(0) + 1)
        cursors.getSelectors(sel)
        assertArrayEquals(intArrayOf(0, 1, 28, 2), sel)
        assertEquals("\nart", view.selectedText)

        cursors.updatePosition(endHandle, rawBeyond2x, view.getPointY(1) + 1)
        cursors.getSelectors(sel)
        assertArrayEquals(intArrayOf(0, 1, 28, 28), sel)
        assertEquals("\nart", view.selectedText)

        cursors.updatePosition(startHandle, -50, view.getPointY(0) + 1)
        cursors.getSelectors(sel)
        assertArrayEquals(intArrayOf(0, 1, 0, 28), sel)
        assertEquals("https://example.org/quickst\nart", view.selectedText)
        view.dismissTextSelectionMode()
    }

    @Test fun nestedBracketDepthCandidateRestrictionsAndControllerIndexZeroGuardHold() {
        var shown: ContentSelection? = null

        // Double-nested embedded brackets withhold external open/share actions.
        setup()
        controller.onEntitySelected = { shown = it }
        feed("\r\nhttps://example.org/a((https://example.org/b)) end")
        val downDouble = MotionEvent.obtain(0, 1, MotionEvent.ACTION_DOWN, view.getPointX(8).toFloat(), view.getPointY(1) + 2f, 0)
        try { view.startTextSelectionMode(downDouble) } finally { downDouble.recycle() }
        assertEquals(listOf(TextAction.COPY_LINK), checkNotNull(shown).hit.actions)
        view.dismissTextSelectionMode()

        // 41-col closed multi-row embedded bracket: whole address is openable, while unclosed first-row
        // candidate is copy-only and non-zero choice indices are rejected by TerminalController.
        setup()
        shown = null
        opened.clear()
        view.mEmulator.resize(41, 8, 10, 20)
        controller.onEntitySelected = { shown = it }
        feed("https://example.org/a(https://b.example/b\r\n)?x=1\r\n\r\n")
        val downMulti = MotionEvent.obtain(0, 1, MotionEvent.ACTION_DOWN, view.getPointX(6).toFloat(), view.getPointY(0) + 2f, 0)
        try { view.startTextSelectionMode(downMulti) } finally { downMulti.recycle() }
        val selected = checkNotNull(shown)
        assertEquals("https://example.org/a(https://b.example/b)?x=1", selected.hit.url)
        assertTrue(TextAction.OPEN in selected.hit.actions)
        assertEquals(1, selected.hit.candidates.size)
        assertEquals(listOf(TextAction.COPY_LINK), selected.hit.candidates[0].actions)

        controller.performContentAction(TextAction.OPEN, selected, choice = 1)
        assertTrue(opened.isEmpty())
        controller.performContentAction(TextAction.OPEN, selected, choice = 0)
        assertEquals(listOf("https://example.org/a(https://b.example/b)?x=1"), opened)
        view.dismissTextSelectionMode()

        opened.clear()
        shown = null
        setup()
        view.mEmulator.resize(41, 8, 10, 20)
        controller.onEntitySelected = { shown = it }
        feed("https://example.org/a/bbbbbbbbbbbbbbbbbbb\r\ncccc?x=1\r\n\r\n")
        val downOpenable = MotionEvent.obtain(0, 1, MotionEvent.ACTION_DOWN, view.getPointX(6).toFloat(), view.getPointY(0) + 2f, 0)
        try { view.startTextSelectionMode(downOpenable) } finally { downOpenable.recycle() }
        val openableHit = checkNotNull(shown)
        assertTrue(TextAction.OPEN in openableHit.hit.candidates.single().actions)
        controller.performContentAction(TextAction.OPEN, openableHit, choice = 1)
        assertTrue(opened.isEmpty())
        view.dismissTextSelectionMode()
    }

    @Test fun initialPlainTextValidatesInPlaceOverwriteIgnoresSameCellJitterAndPreservesNeighborCopy() {
        val cm = view.context.getSystemService(ClipboardManager::class.java)

        // 1. In-place overwrite BEFORE menu refresh: clicking Copy on stale menu must NOT copy overwritten text.
        setup()
        cm.setPrimaryClip(ClipData.newPlainText("seed", "untouched"))
        val plain22 = "x".repeat(22)
        val tainted22 = "https://example.org/a\u202Eb"
        feed("\r\n$plain22 ")
        val downPlain = MotionEvent.obtain(0, 1, MotionEvent.ACTION_DOWN, view.getPointX(5).toFloat(), view.getPointY(1) + 2f, 0)
        try { view.startTextSelectionMode(downPlain) } finally { downPlain.recycle() }
        val staleMode = checkNotNull(cursors().actionMode)
        assertNotNull(staleMode.menu.findItem(TextAction.COPY.ordinal + 1))
        assertNotNull(staleMode.menu.findItem(TextAction.PASTE.ordinal + 1))

        // Overwrite row 1 in-place without calling draw()/validateContent() first, then click Copy.
        feed("\u001b[2;1H$tainted22 ")
        staleMode.menu.performIdentifierAction(TextAction.COPY.ordinal + 1, 0)
        assertEquals("untouched", cm.primaryClip?.getItemAt(0)?.text)
        assertFalse(view.isSelectingText)

        // 2. Both forward and reverse in-place overwrites dismiss stale initial selection on validateContent/draw.
        setup()
        feed("\r\n$plain22 ")
        val downFwd = MotionEvent.obtain(0, 1, MotionEvent.ACTION_DOWN, view.getPointX(5).toFloat(), view.getPointY(1) + 2f, 0)
        try { view.startTextSelectionMode(downFwd) } finally { downFwd.recycle() }
        assertTrue(view.isSelectingText)
        feed("\u001b[2;1H$tainted22 ")
        view.draw(android.graphics.Canvas())
        assertFalse(view.isSelectingText)

        val downTainted = MotionEvent.obtain(0, 1, MotionEvent.ACTION_DOWN, view.getPointX(5).toFloat(), view.getPointY(1) + 2f, 0)
        try { view.startTextSelectionMode(downTainted) } finally { downTainted.recycle() }
        assertNotNull(checkNotNull(cursors().actionMode).menu.findItem(TextAction.PASTE.ordinal + 1))
        feed("\u001b[2;1H$plain22 ")
        view.draw(android.graphics.Canvas())
        assertFalse(view.isSelectingText)

        val downRestored = MotionEvent.obtain(0, 1, MotionEvent.ACTION_DOWN, view.getPointX(5).toFloat(), view.getPointY(1) + 2f, 0)
        try { view.startTextSelectionMode(downRestored) } finally { downRestored.recycle() }
        val restoredMode = checkNotNull(cursors().actionMode)
        assertNotNull(restoredMode.menu.findItem(TextAction.COPY.ordinal + 1))
        restoredMode.menu.performIdentifierAction(TextAction.COPY.ordinal + 1, 0)
        assertEquals(plain22, cm.primaryClip?.getItemAt(0)?.text)

        // 3. 1-pixel micro-move on start handle that stays in column 0 preserves initial [COPY, PASTE];
        // moving across a cell boundary switches to free selection ([COPY] only) with live substring.
        setup()
        val zwUrl = "https://example.org/a\u200Bb"
        feed("\r\n$zwUrl end")
        val downZw = MotionEvent.obtain(0, 1, MotionEvent.ACTION_DOWN, view.getPointX(5).toFloat(), view.getPointY(1) + 2f, 0)
        try { view.startTextSelectionMode(downZw) } finally { downZw.recycle() }
        val cursors = cursors()
        val zwMode = checkNotNull(cursors.actionMode)
        val startHandle = cursors.javaClass.getDeclaredField("mStartHandle").apply { isAccessible = true }
            .get(cursors) as TextSelectionHandleView
        val sel = IntArray(4)
        cursors.getSelectors(sel)
        assertArrayEquals(intArrayOf(1, 1, 0, 21), sel)
        assertNotNull(zwMode.menu.findItem(TextAction.PASTE.ordinal + 1))

        cursors.updatePosition(startHandle, view.getPointX(0) + 1, view.getPointY(1) + 1)
        cursors.render()
        cursors.getSelectors(sel)
        assertArrayEquals(intArrayOf(1, 1, 0, 21), sel)
        assertNotNull(zwMode.menu.findItem(TextAction.PASTE.ordinal + 1))

        cursors.updatePosition(startHandle, view.getPointX(2) + 1, view.getPointY(1) + 1)
        cursors.render()
        cursors.getSelectors(sel)
        assertArrayEquals(intArrayOf(1, 1, 2, 21), sel)
        assertNull(zwMode.menu.findItem(TextAction.PASTE.ordinal + 1))
        assertNotNull(zwMode.menu.findItem(TextAction.COPY.ordinal + 1))
        zwMode.menu.performIdentifierAction(TextAction.COPY.ordinal + 1, 0)
        assertEquals("tps://example.org/a\u200Bb", cm.primaryClip?.getItemAt(0)?.text)

        // 4. Plain word adjacent to a space+zero-width+URL keeps [COPY, PASTE] and copies only that word.
        setup()
        feed("\r\nhello \u200Bhttps://example.org/a")
        val downHello = MotionEvent.obtain(0, 1, MotionEvent.ACTION_DOWN, view.getPointX(2).toFloat(), view.getPointY(1) + 2f, 0)
        try { view.startTextSelectionMode(downHello) } finally { downHello.recycle() }
        val helloMode = checkNotNull(cursors().actionMode)
        assertNotNull(helloMode.menu.findItem(TextAction.COPY.ordinal + 1))
        assertNotNull(helloMode.menu.findItem(TextAction.PASTE.ordinal + 1))
        helloMode.menu.performIdentifierAction(TextAction.COPY.ordinal + 1, 0)
        assertEquals("hello", cm.primaryClip?.getItemAt(0)?.text)
    }

    @Test fun handleDraggingTraversesCombiningMarksAndAlignsWideCharactersWithHighlight() {
        // 1. Combining acute mark (U+0301) and zero-width space (U+200B) never trap start or end handle at col 2.
        for (mark in listOf("\u0301", "\u200B")) {
            setup()
            feed("\r\nab${mark}cdefghi\r\nsecond")
            val down = MotionEvent.obtain(0, 1, MotionEvent.ACTION_DOWN, view.getPointX(0).toFloat(), view.getPointY(1) + 2f, 0)
            try { view.startTextSelectionMode(down) } finally { down.recycle() }
            val cursors = cursors()
            val startHandle = cursors.javaClass.getDeclaredField("mStartHandle").apply { isAccessible = true }
                .get(cursors) as TextSelectionHandleView
            val endHandle = cursors.javaClass.getDeclaredField("mEndHandle").apply { isAccessible = true }
                .get(cursors) as TextSelectionHandleView
            val sel = IntArray(4)

            cursors.updatePosition(endHandle, view.getPointX(1), view.getPointY(1) + 1)
            cursors.updatePosition(endHandle, view.getPointX(8), view.getPointY(1) + 1)
            cursors.getSelectors(sel)
            assertEquals(mark, 8, sel[3])
            assertEquals(mark, "ab${mark}cdefghi", view.selectedText)

            cursors.updatePosition(endHandle, view.getPointX(3), view.getPointY(2) + 1)
            cursors.updatePosition(startHandle, view.getPointX(6), view.getPointY(1) + 1)
            cursors.getSelectors(sel)
            assertEquals(mark, 6, sel[2])
            assertEquals(mark, "ghi\nseco", view.selectedText)
            view.dismissTextSelectionMode()
        }

        // 2. 8-column row ending in a 2-column wide character (`abcdef界` at cols 6..7):
        // dragging end handle to col 6 aligns inclusive end column to 7 so highlight and copied text match.
        setup()
        view.mEmulator.resize(8, 4, 10, 20)
        feed("abcdef\u754C\r\nnext")
        val downWide = MotionEvent.obtain(0, 1, MotionEvent.ACTION_DOWN, view.getPointX(1).toFloat(), view.getPointY(0) + 2f, 0)
        try { view.startTextSelectionMode(downWide) } finally { downWide.recycle() }
        val cursors = cursors()
        val startHandle = cursors.javaClass.getDeclaredField("mStartHandle").apply { isAccessible = true }
            .get(cursors) as TextSelectionHandleView
        val endHandle = cursors.javaClass.getDeclaredField("mEndHandle").apply { isAccessible = true }
            .get(cursors) as TextSelectionHandleView
        cursors.updatePosition(startHandle, view.getPointX(0), view.getPointY(0) + 1)
        cursors.updatePosition(endHandle, view.getPointX(5), view.getPointY(0) + 1)
        assertEquals("abcdef", view.selectedText)

        cursors.updatePosition(endHandle, view.getPointX(6), view.getPointY(0) + 1)
        val sel = IntArray(4)
        cursors.getSelectors(sel)
        assertArrayEquals(intArrayOf(0, 0, 0, 7), sel)
        assertEquals("abcdef\u754C", view.selectedText)
        view.dismissTextSelectionMode()

        setup()
        view.mEmulator.resize(8, 4, 10, 20)
        feed("a\u754Cb\r\n")
        val downMid = MotionEvent.obtain(0, 1, MotionEvent.ACTION_DOWN, view.getPointX(0).toFloat(), view.getPointY(0) + 2f, 0)
        try { view.startTextSelectionMode(downMid) } finally { downMid.recycle() }
        val midCursors = cursors()
        val midStart = midCursors.javaClass.getDeclaredField("mStartHandle").apply { isAccessible = true }
            .get(midCursors) as TextSelectionHandleView
        val midEnd = midCursors.javaClass.getDeclaredField("mEndHandle").apply { isAccessible = true }
            .get(midCursors) as TextSelectionHandleView
        midCursors.updatePosition(midEnd, view.getPointX(1), view.getPointY(0) + 1)
        midCursors.updatePosition(midStart, view.getPointX(2), view.getPointY(0) + 1)
        midCursors.getSelectors(sel)
        assertArrayEquals(intArrayOf(0, 0, 1, 2), sel)
        assertEquals("\u754C", view.selectedText)
        view.dismissTextSelectionMode()
    }
}
