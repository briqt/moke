package com.briqt.moke.ui

import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.graphics.Rect
import android.net.Uri
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.view.accessibility.AccessibilityNodeInfo
import android.view.inspector.WindowInspector
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.briqt.moke.R
import com.briqt.moke.data.Host
import com.briqt.moke.data.summary
import com.briqt.moke.terminal.TermSession
import com.briqt.moke.terminal.TerminalController
import com.briqt.moke.terminal.attach.AttachmentStatus
import com.briqt.moke.terminal.attach.AttachmentUploads
import com.briqt.moke.terminal.TmuxIntent
import com.briqt.moke.terminal.TmuxScope
import com.briqt.moke.terminal.TmuxScripts
import com.termux.view.textselection.TextSelectionCursorController
import com.briqt.moke.ui.theme.MokeTheme
import com.termux.terminal.TerminalSession
import com.termux.terminal.TerminalTransport
import com.termux.view.TerminalView
import java.io.ByteArrayOutputStream
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Real WindowManager PopupWindow & ActionMode device tests for terminal paste consent, focus handoff,
 * press-time clipboard swap cancellation, and AttachmentUploads confirm-before-upload gating.
 */
@RunWith(AndroidJUnit4::class)
class TerminalOverflowPasteMenuTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val moreLabel get() = context.getString(R.string.action_more)
    private val uploadPasteLabel get() = context.getString(R.string.attach_paste_upload)
    private val plainPasteLabel get() = context.getString(R.string.paste_text)

    private fun externalTestUri(): Uri {
        val authority = context.packageManager.queryContentProviders(null, 0, 0)
            .asSequence()
            .filter { it.packageName != context.packageName && !it.authority.isNullOrBlank() }
            .map { it.authority.substringBefore(';') }
            .firstOrNull { it.isNotBlank() }
            ?: "media"
        return Uri.parse("content://$authority/item/1")
    }

    private fun fileClip(uri: Uri) = ClipData(
        ClipDescription("file", arrayOf("image/png")),
        ClipData.Item(uri),
    )

    @Test
    fun popupFocusHandoffGrantsConsentAndExternalFocusLossEntersAttachmentConfirmWithoutUploading() {
        val output = ByteArrayOutputStream()
        val recordedCalls = CopyOnWriteArrayList<Pair<List<Uri>, Boolean>>()
        val externalUri = externalTestUri()
        val uploadScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

        try {
            MokeActivityFixture.open().use { window ->
                lateinit var controller: TerminalController
                lateinit var terminalView: TerminalView
                lateinit var session: TerminalSession
                lateinit var termSession: TermSession
                lateinit var attachmentUploads: AttachmentUploads
                lateinit var clipboard: ClipboardManager
                var routeToRealUploads = false

                window.onActivity { activity ->
                    clipboard = activity.getSystemService(ClipboardManager::class.java)
                    controller = TerminalController(activity)
                    terminalView = TerminalView(activity, null).apply {
                        setTextSize(16)
                        setTerminalViewClient(controller)
                    }
                    controller.view = terminalView
                    val transport = object : TerminalTransport {
                        override fun start(s: TerminalSession, cols: Int, rows: Int, cw: Int, ch: Int) {}
                        override fun write(data: ByteArray, offset: Int, count: Int) {
                            synchronized(output) { output.write(data, offset, count) }
                        }
                        override fun updateSize(cols: Int, rows: Int, cw: Int, ch: Int) {}
                        override fun close() {}
                    }
                    session = TerminalSession(transport, 200, controller)
                    terminalView.attachSession(session)
                    session.initializeEmulator(80, 24, 10, 20)

                    val host = Host(host = "127.0.0.1", port = 22, username = "dev")
                    termSession = TermSession(
                        id = "live-session",
                        host = host.summary(),
                        keepAliveEligible = true,
                        controller = controller,
                        session = session,
                        transport = transport,
                        jumpHost = null,
                        network = null,
                        scopeKey = TmuxScope("h", "s"),
                        tmuxIntent = TmuxIntent.None,
                        title = MutableStateFlow("dev"),
                        baseTitleState = MutableStateFlow("dev"),
                        customTitle = MutableStateFlow(null),
                        displayTitleState = MutableStateFlow("dev"),
                        alive = MutableStateFlow(true),
                        startedAt = 0L,
                        scripts = TmuxScripts("", ""),
                        problemText = { "" },
                    ).also {
                        it.dataReady.value = true
                    }
                    attachmentUploads = AttachmentUploads(activity, uploadScope) { it === termSession }
                    controller.canUploadAttachments = { attachmentUploads.canTake(termSession) }
                    controller.onAttachments = { uris, announced ->
                        recordedCalls += uris to announced
                        if (routeToRealUploads) {
                            attachmentUploads.offer(termSession, uris, announced)
                        }
                    }

                    activity.setContent {
                        MokeTheme(darkTheme = true) {
                            Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.TopEnd) {
                                TerminalTopBarOverflowMenu(
                                    sessionKey = termSession.id,
                                    controller = controller,
                                    canSendPaste = true,
                                    isTelnet = false,
                                    fontSizeSp = 14f,
                                    extraKeysVisible = true,
                                    onPaste = { expectedUpload, token ->
                                        controller.pasteFromMenu(session, expectedUpload, token)
                                    },
                                )
                            }
                        }
                    }
                }

                // 1. Plain text paste over real DropdownMenu PopupWindow.
                window.onActivity { clipboard.setPrimaryClip(ClipData.newPlainText("cmd", "echo ok")) }
                clickByDescription(moreLabel)
                clickByText(plainPasteLabel)
                await("plain text pasted") {
                    synchronized(output) { output.toString("UTF-8") == "echo ok" }
                }
                synchronized(output) { output.reset() }

                // 2. File clip: DropdownMenu PopupWindow takes window focus from Activity, yet clicking
                // "Upload and paste" preserves one-tap upload consent (announced == true).
                await("activity regains focus before second open") { window.onActivity { it.hasWindowFocus() } }
                window.onActivity { clipboard.setPrimaryClip(fileClip(externalUri)) }
                clickByDescription(moreLabel)
                awaitNode("upload paste menu item") { it.text?.toString() == uploadPasteLabel }.recycle()
                assertFalse(
                    "Focusable DropdownMenu PopupWindow must hold window focus instead of Activity",
                    window.onActivity { it.hasWindowFocus() },
                )
                clickByText(uploadPasteLabel)
                await("direct upload consent preserved across PopupWindow focus handoff") {
                    recordedCalls.size == 1
                }
                assertEquals(listOf(listOf(externalUri) to true), recordedCalls.toList())
                recordedCalls.clear()

                // 3. External window focus theft (AlertDialog) while overflow PopupWindow remains open
                // permanently revokes upload consent and enters AttachmentStatus.Confirm(1) without uploading.
                routeToRealUploads = true
                await("activity regains focus before third open") { window.onActivity { it.hasWindowFocus() } }
                window.onActivity { clipboard.setPrimaryClip(fileClip(externalUri)) }
                clickByDescription(moreLabel)
                awaitNode("upload paste menu item before dialog") { it.text?.toString() == uploadPasteLabel }.recycle()
                var dialog: AlertDialog? = null
                window.onActivity { activity ->
                    dialog = AlertDialog.Builder(activity).setMessage("focus-interrupt").show()
                }
                await("dialog active window") {
                    val root = instrumentation.uiAutomation.rootInActiveWindow
                    if (root == null) false else try {
                        find(root) { it.text?.toString() == "focus-interrupt" }?.also { it.recycle() } != null
                    } finally {
                        root.recycle()
                    }
                }
                window.onActivity { dialog?.dismiss() }
                awaitNode("upload paste menu item after dialog dismiss") { it.text?.toString() == uploadPasteLabel }.recycle()
                clickByText(uploadPasteLabel)
                await("downgraded upload enters AttachmentStatus.Confirm without starting transfer") {
                    recordedCalls.size == 1 && termSession.attachments.value is AttachmentStatus.Confirm
                }
                assertEquals(listOf(listOf(externalUri) to false), recordedCalls.toList())
                assertEquals(AttachmentStatus.Confirm(1), termSession.attachments.value)
            }
        } finally {
            uploadScope.cancel()
        }
    }

    @Test
    fun popupPressThenClipboardFileToTextSwapCancelsClickWithZeroTerminalBytes() {
        val output = ByteArrayOutputStream()
        val uploads = CopyOnWriteArrayList<Pair<List<Uri>, Boolean>>()
        val externalUri = externalTestUri()

        MokeActivityFixture.open().use { window ->
            lateinit var controller: TerminalController
            lateinit var terminalView: TerminalView
            lateinit var session: TerminalSession
            lateinit var clipboard: ClipboardManager
            lateinit var activityDecor: View

            window.onActivity { activity ->
                activityDecor = activity.window.decorView
                clipboard = activity.getSystemService(ClipboardManager::class.java)
                controller = TerminalController(activity)
                terminalView = TerminalView(activity, null).apply {
                    setTextSize(16)
                    setTerminalViewClient(controller)
                }
                controller.view = terminalView
                controller.canUploadAttachments = { true }
                controller.onAttachments = { uris, announced -> uploads += uris to announced }
                val transport = object : TerminalTransport {
                    override fun start(s: TerminalSession, cols: Int, rows: Int, cw: Int, ch: Int) {}
                    override fun write(data: ByteArray, offset: Int, count: Int) {
                        synchronized(output) { output.write(data, offset, count) }
                    }
                    override fun updateSize(cols: Int, rows: Int, cw: Int, ch: Int) {}
                    override fun close() {}
                }
                session = TerminalSession(transport, 200, controller)
                terminalView.attachSession(session)
                session.initializeEmulator(80, 24, 10, 20)

                activity.setContent {
                    MokeTheme(darkTheme = true) {
                        Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.TopEnd) {
                            TerminalTopBarOverflowMenu(
                                sessionKey = "swap-session",
                                controller = controller,
                                canSendPaste = true,
                                isTelnet = false,
                                fontSizeSp = 14f,
                                extraKeysVisible = true,
                                onPaste = { expectedUpload, token ->
                                    controller.pasteFromMenu(session, expectedUpload, token)
                                },
                            )
                        }
                    }
                }
            }

            await("activity has window focus") { window.onActivity { it.hasWindowFocus() } }
            window.onActivity { clipboard.setPrimaryClip(fileClip(externalUri)) }
            clickByDescription(moreLabel)

            val bounds = Rect()
            awaitNode("upload paste item before press") { it.text?.toString() == uploadPasteLabel }.also {
                it.getBoundsInScreen(bounds)
                it.recycle()
            }

            lateinit var popupDecor: View
            var localX = 0f
            var localY = 0f
            val downTime = SystemClock.uptimeMillis()
            window.onActivity {
                popupDecor = WindowInspector.getGlobalWindowViews().first { it !== activityDecor }
                val loc = IntArray(2)
                popupDecor.getLocationOnScreen(loc)
                localX = (bounds.centerX() - loc[0]).toFloat()
                localY = (bounds.centerY() - loc[1]).toFloat()
                MotionEvent.obtain(downTime, downTime, MotionEvent.ACTION_DOWN, localX, localY, 0).also { ev ->
                    popupDecor.dispatchTouchEvent(ev)
                    ev.recycle()
                }
            }

            // While pointer is pressed DOWN on "Upload and paste", swap clipboard to plain text and wait for live recomposition.
            window.onActivity {
                clipboard.setPrimaryClip(ClipData.newPlainText("osc52", "echo injected\n"))
            }
            awaitNode("menu item recomposed to plain Paste while pressed") {
                it.text?.toString() == plainPasteLabel
            }.recycle()

            window.onActivity {
                val upTime = SystemClock.uptimeMillis()
                MotionEvent.obtain(downTime, upTime, MotionEvent.ACTION_UP, localX, localY, 0).also { ev ->
                    popupDecor.dispatchTouchEvent(ev)
                    ev.recycle()
                }
            }
            SystemClock.sleep(150)
            assertEquals(0, synchronized(output) { output.size() })
            assertTrue(uploads.isEmpty())
        }
    }

    @Test
    fun nativeActionModeRevokesConsentOnFocusLossAndCleansUpAcrossCycles() {
        val output = ByteArrayOutputStream()
        val uploads = CopyOnWriteArrayList<Pair<List<Uri>, Boolean>>()
        val externalUri = externalTestUri()

        MokeActivityFixture.open().use { window ->
            lateinit var controller: TerminalController
            lateinit var terminalView: TerminalView
            lateinit var session: TerminalSession
            lateinit var clipboard: ClipboardManager

            window.onActivity { activity ->
                clipboard = activity.getSystemService(ClipboardManager::class.java)
                controller = TerminalController(activity)
                terminalView = TerminalView(activity, null).apply {
                    setTextSize(28)
                    setTerminalViewClient(controller)
                }
                controller.view = terminalView
                controller.canUploadAttachments = { true }
                controller.onAttachments = { uris, announced -> uploads += uris to announced }
                val transport = object : TerminalTransport {
                    override fun start(s: TerminalSession, cols: Int, rows: Int, cw: Int, ch: Int) {}
                    override fun write(data: ByteArray, offset: Int, count: Int) {
                        synchronized(output) { output.write(data, offset, count) }
                    }
                    override fun updateSize(cols: Int, rows: Int, cw: Int, ch: Int) {}
                    override fun close() {}
                }
                session = TerminalSession(transport, 200, controller)
                terminalView.attachSession(session)
                activity.setContentView(terminalView)
            }

            await("terminalView laid out and focused") {
                window.onActivity {
                    terminalView.width > 0 && terminalView.height > 0 &&
                        session.emulator != null && it.hasWindowFocus()
                }
            }
            window.onActivity {
                val data = "plainword   \r\n".toByteArray(Charsets.UTF_8)
                session.emulator.append(data, data.size)
                terminalView.onScreenUpdated()
            }

            fun startSelectionOnWord() {
                window.onActivity {
                    val now = SystemClock.uptimeMillis()
                    MotionEvent.obtain(now, now, MotionEvent.ACTION_DOWN, 12f, 12f, 0).also { ev ->
                        terminalView.startTextSelectionMode(ev)
                        ev.recycle()
                    }
                }
                await("ActionMode active") {
                    window.onActivity { (TerminalView::class.java.getDeclaredMethod("getTextSelectionCursorController").apply { isAccessible = true }.invoke(terminalView) as TextSelectionCursorController).actionMode != null }
                }
            }

            // Cycle 1: Repeated open/dismiss cycles cleanly detach listeners without leaking stale sessions.
            window.onActivity { clipboard.setPrimaryClip(fileClip(externalUri)) }
            repeat(2) {
                startSelectionOnWord()
                window.onActivity {
                    val am = checkNotNull((TerminalView::class.java.getDeclaredMethod("getTextSelectionCursorController").apply { isAccessible = true }.invoke(terminalView) as TextSelectionCursorController).actionMode)
                    assertTrue(am.menu.findItem(TerminalController.ITEM_PASTE_UPLOAD) != null)
                    terminalView.dismissTextSelectionMode()
                }
                await("selection dismissed") { window.onActivity { !terminalView.isSelectingText } }
            }

            // Cycle 2: Real AlertDialog focus theft while ActionMode is open revokes upload consent.
            await("activity focused before Cycle 2") { window.onActivity { it.hasWindowFocus() } }
            window.onActivity { clipboard.setPrimaryClip(fileClip(externalUri)) }
            startSelectionOnWord()
            var dialog: AlertDialog? = null
            window.onActivity { activity ->
                dialog = AlertDialog.Builder(activity).setMessage("am-focus-interrupt").show()
            }
            await("am dialog active") {
                val root = instrumentation.uiAutomation.rootInActiveWindow
                if (root == null) false else try {
                    find(root) { it.text?.toString() == "am-focus-interrupt" }?.also { it.recycle() } != null
                } finally {
                    root.recycle()
                }
            }
            window.onActivity { dialog?.dismiss() }
            await("activity regains focus after am dialog") { window.onActivity { it.hasWindowFocus() } }
            window.onActivity {
                val am = checkNotNull((TerminalView::class.java.getDeclaredMethod("getTextSelectionCursorController").apply { isAccessible = true }.invoke(terminalView) as TextSelectionCursorController).actionMode)
                am.invalidate()
                assertNull(am.menu.findItem(TerminalController.ITEM_PASTE_UPLOAD))
                val plainItem = checkNotNull(am.menu.findItem(TerminalController.ITEM_PASTE_PLAIN))
                assertTrue(am.menu.performIdentifierAction(plainItem.itemId, 0))
            }
            await("downgraded ActionMode paste recorded") { uploads.size == 1 }
            assertEquals(listOf(listOf(externalUri) to false), uploads.toList())
        }
    }

    private fun clickByDescription(desc: String) {
        val label = awaitNode("desc=$desc") { it.contentDescription?.toString() == desc }
        val button = clickTarget(label)
        try {
            assertTrue(button.isEnabled)
            assertTrue(button.performAction(AccessibilityNodeInfo.ACTION_CLICK))
        } finally {
            button.recycle()
            label.recycle()
        }
    }

    private fun clickByText(text: String) {
        val label = awaitNode("text=$text") { it.text?.toString() == text }
        val button = clickTarget(label)
        try {
            assertTrue(button.isEnabled)
            assertTrue(button.performAction(AccessibilityNodeInfo.ACTION_CLICK))
        } finally {
            button.recycle()
            label.recycle()
        }
    }

    private fun clickTarget(node: AccessibilityNodeInfo): AccessibilityNodeInfo {
        var current = AccessibilityNodeInfo.obtain(node)
        while (!current.isClickable) {
            val parent = current.parent ?: error("Node has no clickable ancestor: ${node.text ?: node.contentDescription}")
            current.recycle()
            current = parent
        }
        return current
    }

    private fun awaitNode(label: String, predicate: (AccessibilityNodeInfo) -> Boolean): AccessibilityNodeInfo {
        var found: AccessibilityNodeInfo? = null
        await(label) {
            val root = instrumentation.uiAutomation.rootInActiveWindow ?: return@await false
            try {
                found = find(root, predicate)
            } finally {
                root.recycle()
            }
            found != null
        }
        return checkNotNull(found)
    }

    private fun find(node: AccessibilityNodeInfo, predicate: (AccessibilityNodeInfo) -> Boolean): AccessibilityNodeInfo? {
        if (predicate(node)) return AccessibilityNodeInfo.obtain(node)
        repeat(node.childCount) { index ->
            val child = node.getChild(index) ?: return@repeat
            try {
                find(child, predicate)?.let { return it }
            } finally {
                child.recycle()
            }
        }
        return null
    }

    private fun await(label: String, predicate: () -> Boolean) {
        val deadline = SystemClock.uptimeMillis() + 10_000
        do {
            if (predicate()) return
            SystemClock.sleep(25)
        } while (SystemClock.uptimeMillis() < deadline)
        throw AssertionError("Timed out: $label")
    }
}
