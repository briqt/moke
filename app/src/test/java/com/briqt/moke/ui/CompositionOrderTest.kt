package com.briqt.moke.ui

import android.app.Activity
import android.app.Application
import android.content.ClipData
import android.content.ClipboardManager
import android.os.Looper
import android.view.KeyEvent
import android.view.View
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import android.view.inputmethod.InputMethodManager
import android.widget.FrameLayout
import com.briqt.moke.core.uniffi.VtExtraKey
import com.briqt.moke.core.uniffi.VtInput
import com.briqt.moke.terminal.HostTerminalSession
import com.briqt.moke.terminal.KeyId
import com.briqt.moke.terminal.KeyStep
import com.briqt.moke.terminal.ModKind
import com.briqt.moke.terminal.Modifiers
import com.briqt.moke.terminal.RecordingTerminal
import com.briqt.moke.terminal.TerminalController
import com.termux.view.TerminalSession
import com.termux.view.TerminalView
import com.termux.view.TerminalViewClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadows.ShadowInputMethodManager

/** What the user sends otherwise, also with a key of the input method, lands after the text it is still composing. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class, shadows = [CompositionOrderTest.Restarts::class])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class CompositionOrderTest {
    private lateinit var view: TerminalView
    private lateinit var controller: TerminalController
    private lateinit var terminal: RecordingTerminal
    private lateinit var session: HostTerminalSession
    private lateinit var keyboard: Keyboard
    private var mods = Modifiers()
    /** The keys that came down in the view. */
    private val keys = mutableListOf<Int>()

    /**
     * Keeps the word being composed on its own side and sends all of it with every letter, as input
     * methods do. Only a restart makes it forget the word.
     */
    private class Keyboard(private val view: TerminalView) {
        private var connection = connect()
        private var word = ""
        var restarts = 0
        private fun connect(): InputConnection = checkNotNull(view.onCreateInputConnection(EditorInfo()))
        fun type(text: String) = text.forEach { word += it; connection.setComposingText(word, 1) }
        fun confirm() { connection.commitText(word, 1); word = "" }
        /** Its own Enter. The word is still open then, and it has not forgotten it. */
        fun enter() { connection.performEditorAction(EditorInfo.IME_ACTION_UNSPECIFIED) }
        fun key(code: Int, action: Int = KeyEvent.ACTION_DOWN) { connection.sendKeyEvent(KeyEvent(action, code)) }
        fun deleteBefore(count: Int) { connection.deleteSurroundingText(count, 0) }
        fun correct(count: Int, text: String) { deleteBefore(count); connection.commitText(text, 1) }
        fun restart() {
            val old = connection
            restarts++
            word = ""
            connection = connect()
            old.closeConnection()
        }
    }

    @Implements(InputMethodManager::class)
    class Restarts : ShadowInputMethodManager() {
        @Implementation override fun restartInput(view: View) { onRestart?.invoke() }
        companion object { var onRestart: (() -> Unit)? = null }
    }

    @Before fun setup() {
        // The window only hands keys on while it has the focus.
        val activity = Robolectric.buildActivity(Activity::class.java).setup().windowFocusChanged(true).get()
        controller = TerminalController(activity).apply { onModifiersConsumed = { mods = mods.consumeOnce() } }
        view = TerminalView(activity, null)
        controller.view = view
        // Key codes have no names in these tests, and the engine is sent the name.
        val names = mapOf(KeyEvent.KEYCODE_ENTER to "ENTER", KeyEvent.KEYCODE_DEL to "DEL")
        view.setTerminalViewClient(object : TerminalViewClient by controller {
            override fun onKeyDown(keyCode: Int, e: KeyEvent, session: TerminalSession): Boolean {
                keys += keyCode
                return names[keyCode]?.let { terminal.send(VtInput.Physical(it, 0u)) } != null
            }
        })
        view.setTextSize(16)
        activity.setContentView(view, FrameLayout.LayoutParams(600, 400))
        view.layout(0, 0, 600, 400)
        terminal = RecordingTerminal(activity)
        session = HostTerminalSession(terminal, controller)
        view.attachSession(session)
        view.isFocusableInTouchMode = true
        view.requestFocus()
        shadowOf(Looper.getMainLooper()).idle()
        keyboard = Keyboard(view)
        Restarts.onRestart = { keyboard.restart() }
    }

    @After fun dispose() {
        Restarts.onRestart = null
        session.dispose()
        controller.view = null
    }

    private fun press(key: KeyId) { mods = sendKey(terminal, controller, { mods }, key) }
    private fun tap(kind: ModKind) { mods = applyMod(controller, mods, kind, hold = false) }

    /** What has been sent since the last call, a key in brackets and Ctrl as a caret. */
    private fun sent(): String = terminal.sent.joinToString("") {
        when (it) {
            is VtInput.Character -> caret(it.modifiers) + String(Character.toChars(it.scalar.toInt()))
            is VtInput.Extra -> caret(it.modifiers) + when (val key = it.key) {
                is VtExtraKey.Chars -> "[${key.text}]"
                is VtExtraKey.Named -> "[${key.name}]"
                is VtExtraKey.Macro -> "[macro]"
            }
            is VtInput.Combo -> "[combo]"
            is VtInput.Paste -> "[paste ${it.text}]"
            is VtInput.Physical -> "<${it.key}>"
            else -> it.toString()
        }
    }.also { terminal.sent.clear() }

    private fun caret(modifiers: UByte) = if (modifiers.toInt() and 4 != 0) "^" else ""

    @Test fun everyKeyLandsAfterTheTextBeingComposed() {
        for ((key, name) in listOf(
            KeyId.Chars("/") to "[/]",
            KeyId.Esc to "[Esc]",
            KeyId.Up to "[Up]",
            KeyId.Macro("\u0003") to "[macro]",
            KeyId.Combo(listOf(KeyStep(KeyId.Chars("b"), ctrl = true), KeyStep(KeyId.Chars("c")))) to "[combo]",
        )) {
            keyboard.type("ls")
            press(key)
            assertEquals("ls$name", sent())
            // The input method starts over, so the word already sent does not come again.
            keyboard.type("x")
            press(key)
            keyboard.type("y")
            keyboard.confirm()
            assertEquals("x${name}y", sent())
        }
    }

    @Test fun aModifierOnlyTakesTheTextTypedAfterIt() {
        keyboard.type("ls")
        tap(ModKind.Ctrl)
        assertEquals("ls", sent())
        // The letter uses the modifier up, and the key that follows goes out without it.
        keyboard.type("c")
        press(KeyId.Up)
        assertEquals("^c[Up]", sent())

        // Turning a modifier off must not send the letter it was meant for.
        tap(ModKind.Ctrl)
        keyboard.type("c")
        tap(ModKind.Ctrl)
        assertEquals("", sent())
        keyboard.confirm()
        assertEquals("c", sent())
    }

    /** Text takes no Shift of its own, so one meant for the next key is still there for it. */
    @Test fun submittedTextLeavesShiftToTheKey() {
        tap(ModKind.Ctrl)
        keyboard.type("c")
        tap(ModKind.Shift)
        press(KeyId.Tab)
        assertEquals(listOf(4, 2), terminal.sent.map {
            when (it) {
                is VtInput.Character -> it.modifiers.toInt()
                is VtInput.Extra -> it.modifiers.toInt()
                else -> error("Unexpected $it")
            }
        })
        assertEquals(Modifiers(), mods)
    }

    @Test fun textComposedBeforeTheSessionIsReadyWaitsForIt() {
        terminal.usable = false
        keyboard.type("ls")
        press(KeyId.Chars("/"))
        keyboard.enter()
        assertEquals(0, keyboard.restarts)
        terminal.usable = true
        keyboard.confirm()
        assertEquals("ls", sent())
    }

    @Test fun aPasteLandsAfterTheTextBeingComposed() {
        val clipboard = view.context.getSystemService(ClipboardManager::class.java)
        clipboard.setPrimaryClip(ClipData.newPlainText("text", "pwd"))
        keyboard.type("ls")
        controller.pasteFromMenu(session, expectedUpload = false)
        assertEquals("ls[paste pwd]", sent())
    }

    @Test fun aKeyOfTheInputMethodLandsAfterItsText() {
        keyboard.type("ls")
        keyboard.enter()
        keyboard.type("pwd")
        keyboard.enter()
        assertEquals("ls<ENTER>pwd<ENTER>", sent())
        assertEquals(2, keyboard.restarts)

        // One that sends the key itself, as some do for Backspace in the middle of a word.
        keyboard.type("lss")
        keyboard.key(KeyEvent.KEYCODE_DEL)
        keyboard.type("x")
        keyboard.key(KeyEvent.KEYCODE_ENTER)
        assertEquals("lss<DEL>x<ENTER>", sent())
    }

    /** The main thread does nothing else in between here, as when it is busy: the text must not overtake the key. */
    @Test fun textThatFollowsAKeyLandsAfterIt() {
        keyboard.key(KeyEvent.KEYCODE_ENTER)
        keyboard.type("ls")
        keyboard.confirm()
        assertEquals("<ENTER>ls", sent())
        keyboard.correct(2, "cd")
        assertEquals("<DEL><DEL>cd", sent())
    }

    /** What it deletes is before the word, which stays open. */
    @Test fun textDeletedBeforeTheWordLeavesTheWordOpen() {
        keyboard.type("ls")
        keyboard.deleteBefore(2)
        assertEquals("<DEL><DEL>", sent())
        assertEquals(0, keyboard.restarts)
        keyboard.confirm()
        assertEquals("ls", sent())
    }

    @Test fun aKeyThatTypesNothingLeavesTheWordOpen() {
        keyboard.type("ls")
        keyboard.key(KeyEvent.KEYCODE_SHIFT_LEFT)
        keyboard.key(KeyEvent.KEYCODE_ENTER, KeyEvent.ACTION_UP)
        keyboard.key(KeyEvent.KEYCODE_VOLUME_UP)
        // One of the system's still goes by way of the window. The others are not handed on there a second time.
        assertEquals(listOf(KeyEvent.KEYCODE_SHIFT_LEFT), keys)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(listOf(KeyEvent.KEYCODE_SHIFT_LEFT, KeyEvent.KEYCODE_VOLUME_UP), keys)
        assertEquals("", sent())
        assertEquals(0, keyboard.restarts)
        keyboard.confirm()
        assertEquals("ls", sent())
    }

    @Test fun nothingBeingComposedLeavesTheInputMethodAlone() {
        keyboard.type("ls")
        keyboard.confirm()
        press(KeyId.Chars("/"))
        keyboard.enter()
        tap(ModKind.Ctrl)
        assertEquals("ls[/]<ENTER>", sent())
        assertEquals(0, keyboard.restarts)
    }
}
