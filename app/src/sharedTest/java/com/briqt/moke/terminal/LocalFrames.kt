package com.briqt.moke.terminal

import android.content.Context
import com.briqt.moke.MokeApplication
import com.briqt.moke.core.uniffi.TerminalHandle
import com.briqt.moke.core.uniffi.VtFrameRequest
import com.termux.terminal.TerminalSession
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * A preview terminal on the application's kernel that draws [sample], bound to no view, so a test owns its frame
 * requests, confirmations and searches. [settle] lets pending main-thread work run between checks.
 */
internal class LocalFrames private constructor(
    val session: TerminalSession,
    val handle: TerminalHandle,
    private val settle: suspend () -> Unit,
) {
    /** The terminal's own id, which every frame request names. */
    val id: String = (session.emulator as KernelScreen).id
    private val reader = VtFrameReader()

    fun request(binding: Long = 1, base: Long = 0, top: Int = 0, fraction: Float = 0f) =
        VtFrameRequest(id, binding, binding, top, (fraction * 65536).toInt().toUShort(), base, 0, 0u)

    /** A complete frame from row [top] scrolled by [fraction] of a row, delta from [base] when given. */
    suspend fun read(base: VtFrame? = null, binding: Long = 1, top: Int = 0, fraction: Float = 0f): VtFrame =
        reader.read(request(binding, base?.stamp?.frameId ?: 0, top, fraction), base) { handle.framePart(it) }

    /** Waits until the session is ready and its title is [title]. */
    suspend fun titled(title: String) {
        var after = 0uL
        while (true) {
            val projection = handle.next(after)
            after = projection.through
            if (projection.established && projection.title == title) return
            settle()
        }
    }

    /** Waits until the session is ready and a full frame shows [shown]. */
    suspend fun until(shown: (VtFrame) -> Boolean): VtFrame {
        var after = 0uL
        while (!handle.next(after).also { after = it.through }.established) settle()
        while (true) {
            val frame = read()
            if (shown(frame)) return frame
            frame.close()
            settle()
        }
    }

    /** Releases the handle and the session; the application reclaims the admission afterwards. */
    suspend fun close() {
        handle.close()
        withContext(Dispatchers.Main.immediate) { session.dispose() }
    }

    companion object {
        /** The text of [row] in [frame], trailing blanks trimmed. */
        fun text(frame: VtFrame, row: Int): String =
            frame.lines[row - frame.firstRow()].let { String(it.bytes, ROW_HEADER, it.units * 2, Charsets.UTF_16LE) }.trimEnd()

        suspend fun open(context: Context, sample: ByteArray, columns: Int, rows: Int, settle: suspend () -> Unit): LocalFrames {
            val app = context.applicationContext as MokeApplication
            val (session, preview) = withContext(Dispatchers.Main.immediate) {
                val preview = PreviewTransport(app, sample)
                val session = TerminalSession(preview, 200, TerminalController(app), preview)
                session.updateSize(columns, rows, 8, 16)
                session to preview
            }
            while (preview.root == null) settle()
            val handle = checkNotNull(app.kernelHost.start().terminal(checkNotNull(preview.root)))
            return LocalFrames(session, handle, settle)
        }
    }
}
