package com.briqt.moke.terminal

import android.util.Log
import com.briqt.moke.core.uniffi.VtSize
import com.termux.view.TerminalSession
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * What a view shows of [terminal]: its screen, from the first size until the disposal, and whether it still runs.
 * The frame reader, the terminal and the owner each report from their own work, in any order; [controller] hears of
 * one end at most and of nothing after the disposal. Changes happen on the main thread.
 */
internal class HostTerminalSession(
    private val terminal: KernelTerminal,
    private val controller: TerminalController,
) : TerminalSession {
    @Volatile private var screen: KernelScreen? = null
    /** The code the session ended with; null while it runs. */
    @Volatile private var ended: Int? = null
    private var broken = false
    private var disposed = false
    private val starting = MutableStateFlow(false)
    /** Whether the first size made [terminal] start. Before that nothing connects, and nothing ends either. */
    val started: StateFlow<Boolean> = starting.asStateFlow()
    /** Runs once, just before [terminal] starts. */
    var onStart: (() -> Unit)? = null

    override fun getEmulator(): KernelScreen? = screen
    override fun isRunning() = ended == null
    /** Negative when the session never connected or broke; 0 while it runs. */
    val exitStatus: Int get() = ended ?: 0
    val title: String? get() = screen?.title

    override fun updateSize(columns: Int, rows: Int, cellWidthPixels: Int, cellHeightPixels: Int) {
        val current = screen
        when {
            disposed -> Unit
            current != null -> current.resize(columns, rows, cellWidthPixels, cellHeightPixels)
            // A session that broke before it had a screen does not get one later.
            !broken -> open(VtSize(columns, rows, cellWidthPixels, cellHeightPixels))
        }
    }

    private fun open(size: VtSize) {
        val created = try {
            terminal.create(this, controller, size)
        } catch (failure: Exception) {
            return fail("No screen", failure)
        } catch (failure: LinkageError) {
            return fail("No screen", failure)
        }
        screen = created
        created.observeVisibility()
        try {
            starting.value = true
            onStart?.invoke()
            terminal.start(this)
        } catch (failure: Exception) {
            fail("Not started", failure)
        }
    }

    private fun fail(what: String, failure: Throwable) {
        Log.e(TAG, what, failure)
        onEngineFailure()
    }

    override fun write(text: String) {
        if (takesInput) terminal.write(text)
    }

    override fun writeCharacter(codePoint: Int, physical: Boolean, controlDown: Boolean, altDown: Boolean) {
        if (takesInput) screen?.sendCharacter(codePoint, physical, controlDown, altDown)
    }

    private val takesInput get() = !disposed && ended == null
    /** Whether what is typed now reaches the session instead of being dropped. */
    val acceptsInput: Boolean get() = takesInput && terminal.usable

    /** The server asks something else, or nothing any more: text still being composed was not meant for that. */
    fun onOtherQuestion(asked: Boolean) {
        controller.dropComposition()
        if (asked) controller.sayQuestion()
    }

    override fun onPasteTextFromClipboard() = controller.onPasteTextFromClipboard(this)

    /**
     * The screen or the terminal broke. This also shows on a session that already ended, which keeps the one end it
     * reported.
     */
    fun onEngineFailure() {
        if (disposed || broken) return
        broken = true
        val running = ended == null
        ended = -1
        closeTerminal()
        controller.onEngineFailure()
        if (running) finish(-1)
    }

    /** The terminal ended with [code] and its last output is on the screen, which stays readable. */
    fun onProjectedEnd(code: Int) {
        if (disposed || ended != null) return
        ended = code
        finish(code)
    }

    private fun finish(code: Int) {
        if (!disposed) controller.onSessionFinished(code)
    }

    /** Closes the terminal and drops the screen, whether or not the terminal ever ended. */
    fun dispose() {
        if (disposed) return
        disposed = true
        closeTerminal()
        screen?.close()
        screen = null
    }

    private fun closeTerminal() {
        try {
            terminal.close()
        } catch (failure: Exception) {
            Log.e(TAG, "Not closed", failure)
        }
    }

    private companion object { const val TAG = "TerminalSession" }
}
