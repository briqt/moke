package com.briqt.moke.ui

import android.app.Activity
import android.content.ContextWrapper
import android.graphics.Bitmap
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.view.Window
import android.view.WindowManager
import android.view.accessibility.AccessibilityNodeInfo
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import android.view.inputmethod.InputMethodManager
import android.view.inspector.WindowInspector
import androidx.activity.compose.setContent
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.window.DialogWindowProvider
import androidx.test.espresso.Espresso.onView
import androidx.test.espresso.UiController
import androidx.test.espresso.ViewAction
import androidx.test.espresso.matcher.RootMatchers.isDialog
import androidx.test.espresso.matcher.ViewMatchers.isRoot
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.briqt.moke.terminal.TmuxPhase
import com.briqt.moke.terminal.TmuxUiState
import com.briqt.moke.ui.theme.MokeTheme
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import org.hamcrest.Matcher
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Real dialog/input component tests, not a connection journey or a remote-create authorization.
 * The test is the editor's only input method: a system keyboard bound to the same editor would edit
 * composing regions it did not create on its own schedule, so results would depend on the device IME.
 */
@RunWith(AndroidJUnit4::class)
class TmuxNameDialogInputTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val evidenceEnabled = InstrumentationRegistry.getArguments().getString("evidence") == "true"

    @Test
    fun initialSelectionAndContinuousTypingRespectAManuallyMovedCaret() = withDialog { _, _ ->
        captureEvidence("initial-selection.png")
        type("a")
        assertEditor("a", 1)
        type("b")
        assertEditor("ab", 2)

        edit("move caret between letters") { setSelection(1, 1) }
        assertEditor("ab", 1)
        type("c")
        assertEditor("acb", 2)
        captureEvidence("continuous-input.png")
    }

    @Test
    fun composingTextAndSelectionSurviveParentRefreshAndError() = withDialog { scenario, state ->
        edit("start Chinese composition") { setComposingText("中", 1) }
        assertEditor("中", 1)
        edit("extend Chinese composition") { setComposingText("中文", 1) }
        assertEditor("中文", 2)

        val error = "Component refresh error"
        scenario.onActivity {
            state.value = DialogState(
                initial = "new-background-default",
                ui = TmuxUiState(phase = TmuxPhase.ERROR, message = error),
            )
        }
        awaitNode("parent error rendered") { node -> node.text?.toString()?.takeIf { it == error } }
        assertEditor("中文", 2)

        // This must replace the composing range, not append to text whose composition was lost.
        edit("continue composition after refresh") { setComposingText("中文名", 1) }
        assertEditor("中文名", 3)
        edit("commit Chinese and emoji") { commitText("中文🚀", 1) }
        assertEditor("中文🚀", 4)
        edit("move caret inside committed text") { setSelection(1, 1) }
        assertEditor("中文🚀", 1)

        val refreshed = "Component refresh completed"
        scenario.onActivity {
            state.value = DialogState(
                initial = "another-background-default",
                ui = TmuxUiState(phase = TmuxPhase.READY, message = refreshed),
            )
        }
        awaitNode("second parent state rendered") { node -> node.text?.toString()?.takeIf { it == refreshed } }
        assertEditor("中文🚀", 1)
        edit("insert at the retained caret") { commitText("x", 1) }
        assertEditor("中x文🚀", 2)
        captureEvidence("composition-refresh.png")
    }

    private fun withDialog(
        test: (MokeActivityFixture, MutableState<DialogState>) -> Unit,
    ) {
        val state = mutableStateOf(DialogState())
        val isolation = AtomicReference<Result<Unit>>()
        MokeActivityFixture.open().use { scenario ->
            scenario.onActivity { activity ->
                activity.setContent {
                    MokeTheme {
                        TmuxNameDialog(
                            initial = state.value.initial,
                            state = state.value.ui,
                            onDismiss = {},
                            onSubmit = { throw AssertionError("This fixture has no remote-create permit") },
                            onSuccess = { throw AssertionError("This fixture must not submit") },
                        )
                    }
                    // Applied right after the dialog's show() in the same frame, before its window can gain focus.
                    SideEffect {
                        if (isolation.get() == null) {
                            isolation.set(runCatching {
                                dialogWindow(activity).addFlags(WindowManager.LayoutParams.FLAG_ALT_FOCUSABLE_IM)
                            })
                        }
                    }
                }
            }
            assertEditor("moke", 0, 4)
            checkNotNull(isolation.get()) { "The dialog was never composed" }.getOrThrow()
            test(scenario, state)
        }
    }

    private fun type(text: String) = edit("type '$text'") { commitText(text, 1) }

    private fun dialogWindow(activity: Activity): Window {
        val windows = WindowInspector.getGlobalWindowViews().mapNotNull(::dialogWindowProvider).map { it.window }
            .filter { window -> generateSequence(window.context) { (it as? ContextWrapper)?.baseContext }.any { it === activity } }
        return windows.singleOrNull() ?: throw AssertionError("Expected one attached dialog window, found ${windows.size}")
    }

    private fun dialogWindowProvider(view: View): DialogWindowProvider? {
        if (view is DialogWindowProvider) return view
        if (view is ViewGroup) {
            for (index in 0 until view.childCount) {
                dialogWindowProvider(view.getChildAt(index))?.let { return it }
            }
        }
        return null
    }

    private fun edit(description: String, action: InputConnection.() -> Boolean) {
        onView(isRoot()).inRoot(isDialog()).perform(object : ViewAction {
            override fun getConstraints(): Matcher<View> = isRoot()
            override fun getDescription(): String = description

            override fun perform(uiController: UiController, view: View) {
                val editor = focusedEditorView(view)
                    ?: throw AssertionError("No focused text editor in the actual dialog root")
                val systemIme = view.context.getSystemService(InputMethodManager::class.java)
                assertFalse("A system IME is bound to the dialog editor", systemIme.isActive(editor))
                val connection = editor.onCreateInputConnection(EditorInfo())
                    ?: throw AssertionError("The focused dialog editor supplied no InputConnection")
                assertTrue("InputConnection rejected: $description", connection.action())
                uiController.loopMainThreadUntilIdle()
            }
        })
    }

    /** Opt-in only: save a newly committed dialog frame, never just a matching accessibility tree. */
    private fun captureEvidence(fileName: String) {
        if (!evidenceEnabled) return
        val committed = CountDownLatch(1)
        val callback = Runnable { committed.countDown() }
        var observer: ViewTreeObserver? = null
        try {
            onView(isRoot()).inRoot(isDialog()).perform(object : ViewAction {
                override fun getConstraints(): Matcher<View> = isRoot()
                override fun getDescription(): String = "commit a fresh dialog frame for $fileName"

                override fun perform(uiController: UiController, view: View) {
                    assertTrue("Frame commit evidence requires hardware acceleration", view.isHardwareAccelerated)
                    val currentObserver = view.viewTreeObserver
                    assertTrue("Dialog ViewTreeObserver is not alive", currentObserver.isAlive)
                    observer = currentObserver
                    currentObserver.registerFrameCommitCallback(callback)
                    view.invalidate()
                }
            })
            // Wait on the test thread, leaving the UI/render threads free to submit the new frame.
            assertTrue("Dialog frame was not committed for $fileName", committed.await(5, TimeUnit.SECONDS))
        } finally {
            instrumentation.runOnMainSync {
                observer?.takeIf { it.isAlive }?.unregisterFrameCommitCallback(callback)
            }
        }

        val screenshot = instrumentation.uiAutomation.takeScreenshot()
            ?: throw AssertionError("UiAutomation returned no screenshot for $fileName")
        try {
            val directory = File(instrumentation.targetContext.cacheDir, "tmux-name-evidence")
            assertTrue("Cannot create evidence directory", directory.isDirectory || directory.mkdirs())
            val output = File(directory, fileName)
            output.outputStream().use { stream ->
                assertTrue("Cannot encode screenshot $fileName", screenshot.compress(Bitmap.CompressFormat.PNG, 100, stream))
            }
            assertTrue("Screenshot file is empty: $fileName", output.isFile && output.length() > 0)
        } finally {
            screenshot.recycle()
        }
    }

    private fun focusedEditorView(view: View): View? {
        if (view.isFocused && view.onCheckIsTextEditor()) return view
        if (view is ViewGroup) {
            for (index in 0 until view.childCount) {
                focusedEditorView(view.getChildAt(index))?.let { return it }
            }
        }
        return null
    }

    private fun assertEditor(text: String, start: Int, end: Int = start) {
        val expected = EditorState(text, start, end)
        var lastSeen: EditorState? = null
        val actual = awaitNode({ "editor state $expected (lastSeen=$lastSeen)" }) { node ->
            if (node.isFocused && node.isEditable && node.className == "android.widget.EditText") {
                val cur = EditorState(node.text?.toString().orEmpty(), node.textSelectionStart, node.textSelectionEnd)
                lastSeen = cur
                cur.takeIf { it == expected }
            } else null
        }
        assertEquals(expected, actual)
    }

    private fun <T : Any> awaitNode(description: () -> String, read: (AccessibilityNodeInfo) -> T?): T {
        val deadline = SystemClock.uptimeMillis() + 5_000
        do {
            instrumentation.waitForIdleSync()
            instrumentation.uiAutomation.rootInActiveWindow?.let { root ->
                readNode(root, read)?.let { return it }
            }
            SystemClock.sleep(25)
        } while (SystemClock.uptimeMillis() < deadline)
        throw AssertionError("Timed out waiting for ${description()} in the active window")
    }

    private fun <T : Any> awaitNode(description: String, read: (AccessibilityNodeInfo) -> T?): T =
        awaitNode({ description }, read)

    @Suppress("DEPRECATION")
    private fun <T : Any> readNode(node: AccessibilityNodeInfo, read: (AccessibilityNodeInfo) -> T?): T? {
        try {
            read(node)?.let { return it }
            for (index in 0 until node.childCount) {
                node.getChild(index)?.let { child -> readNode(child, read)?.let { return it } }
            }
            return null
        } finally {
            node.recycle()
        }
    }

    private data class DialogState(val initial: String = "moke", val ui: TmuxUiState = TmuxUiState())
    private data class EditorState(val text: String, val start: Int, val end: Int)
}
