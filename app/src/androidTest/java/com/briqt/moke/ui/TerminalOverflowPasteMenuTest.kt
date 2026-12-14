package com.briqt.moke.ui

import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.net.Uri
import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.briqt.moke.R
import com.briqt.moke.terminal.TerminalController
import com.briqt.moke.ui.theme.MokeTheme
import com.termux.terminal.TerminalSession
import com.termux.terminal.TerminalTransport
import com.termux.view.TerminalView
import java.io.ByteArrayOutputStream
import java.util.concurrent.CopyOnWriteArrayList
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Real WindowManager PopupWindow focus-handoff test for the terminal top-bar overflow paste action.
 * Verifies that DropdownMenu taking window focus from the Activity preserves one-tap upload consent,
 * while genuine external window focus loss revokes consent and file-to-text swap aborts text injection.
 */
@RunWith(AndroidJUnit4::class)
class TerminalOverflowPasteMenuTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val moreLabel get() = context.getString(R.string.action_more)
    private val uploadPasteLabel get() = context.getString(R.string.attach_paste_upload)
    private val plainPasteLabel get() = context.getString(R.string.paste_text)

    @Test
    fun popupFocusHandoffPreservesUploadConsentWhileExternalFocusLossAndTextSwapStaySafe() {
        val output = ByteArrayOutputStream()
        val uploads = CopyOnWriteArrayList<Pair<List<Uri>, Boolean>>()
        val externalAuthority = context.packageManager.queryContentProviders(null, 0, 0)
            .asSequence()
            .filter { it.packageName != context.packageName && !it.authority.isNullOrBlank() }
            .map { it.authority.substringBefore(';') }
            .firstOrNull { it.isNotBlank() }
            ?: "media"
        val externalUri = Uri.parse("content://$externalAuthority/item/1")
        fun fileClip(uri: Uri) = ClipData(
            ClipDescription("file", arrayOf("image/png")),
            ClipData.Item(uri),
        )

        MokeActivityFixture.open().use { window ->
            lateinit var controller: TerminalController
            lateinit var terminalView: TerminalView
            lateinit var session: TerminalSession
            lateinit var clipboard: ClipboardManager

            window.onActivity { activity ->
                clipboard = activity.getSystemService(ClipboardManager::class.java)
                controller = TerminalController(activity)
                terminalView = TerminalView(activity, null).apply {
                    setTextSize(16)
                    setTerminalViewClient(controller)
                }
                controller.view = terminalView
                controller.canUploadAttachments = { true }
                controller.onAttachments = { uris, announced ->
                    uploads += uris to announced
                }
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
                                sessionKey = "live-session",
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
            val uploadNode = awaitNode("upload paste menu item") { it.text?.toString() == uploadPasteLabel }
            uploadNode.recycle()
            assertFalse(
                "Focusable DropdownMenu PopupWindow must hold window focus instead of Activity",
                window.onActivity { it.hasWindowFocus() },
            )
            clickByText(uploadPasteLabel)
            await("direct upload consent preserved across PopupWindow focus handoff") {
                uploads.size == 1
            }
            assertEquals(listOf(listOf(externalUri) to true), uploads.toList())
            uploads.clear()

            // 3. External window focus theft (AlertDialog) while overflow menu is open revokes consent:
            // even after dismissing the dialog and clicking "Upload and paste", announced downgrades to false.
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
                if (root == null) false else try { find(root) { it.text?.toString() == "focus-interrupt" }?.also { it.recycle() } != null } finally { root.recycle() }
            }
            window.onActivity { dialog?.dismiss() }
            SystemClock.sleep(150)
            // If PopupWindow remained open and regained focus, clicking it MUST downgrade announced to false.
            val popupStillOpen = run {
                val root = instrumentation.uiAutomation.rootInActiveWindow ?: return@run false
                try { find(root) { it.text?.toString() == uploadPasteLabel }?.also { it.recycle() } != null } finally { root.recycle() }
            }
            if (popupStillOpen) {
                clickByText(uploadPasteLabel)
                await("downgraded upload after external dialog focus loss") { uploads.size == 1 }
                assertEquals(listOf(listOf(externalUri) to false), uploads.toList())
                uploads.clear()
            }

            // 4. File -> plain text replacement when user clicked "Upload and paste" aborts with zero terminal bytes.
            await("activity regains focus before swap check") { window.onActivity { it.hasWindowFocus() } }
            window.onActivity {
                clipboard.setPrimaryClip(fileClip(externalUri))
                val token = controller.selectionPasteState().token
                assertTrue(token != null)
                clipboard.setPrimaryClip(ClipData.newPlainText("osc52", "echo injected\n"))
                controller.pasteFromMenu(session, expectedUpload = true, token = token)
            }
            assertEquals(0, synchronized(output) { output.size() })
            assertTrue(uploads.isEmpty())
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
