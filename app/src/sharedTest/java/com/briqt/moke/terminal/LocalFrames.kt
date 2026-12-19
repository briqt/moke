package com.briqt.moke.terminal

import android.content.Context
import com.briqt.moke.MokeApplication
import com.briqt.moke.core.uniffi.TerminalHandle
import com.briqt.moke.core.uniffi.VtFrameRequest
import com.termux.terminal.TerminalSession
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext

/**
 * A preview terminal on the application's kernel that draws [sample], bound to no view, so a test owns its frame
 * requests, confirmations and searches. [settle] lets pending main-thread work run between checks. Every wait gives
 * up after [LIMIT_NANOS].
 */
internal class LocalFrames private constructor(
    private val app: MokeApplication,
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
        bounded("title $title", settle) {
            val projection = handle.next(after)
            after = projection.through
            projection.established && projection.title == title
        }
    }

    /** Waits until the session is ready and a full frame shows [shown]. */
    suspend fun until(shown: (VtFrame) -> Boolean): VtFrame {
        var after = 0uL
        bounded("ready", settle) { handle.next(after).also { after = it.through }.established }
        var found: VtFrame? = null
        bounded("frame shown", settle) {
            val frame = read()
            if (shown(frame)) found = frame else frame.close()
            found != null
        }
        return checkNotNull(found)
    }

    /** Releases the handle and the session, then waits until the application reclaimed the admission. */
    suspend fun close() {
        try {
            handle.close()
        } finally {
            release(session)
            bounded("admission reclaimed", settle) { app.kernelHost.idle }
        }
    }

    companion object {
        private const val LIMIT_NANOS = 20_000_000_000L

        /** The text of [row] in [frame], trailing blanks trimmed. */
        fun text(frame: VtFrame, row: Int): String =
            frame.lines[row - frame.firstRow()].let { String(it.bytes, ROW_HEADER, it.units * 2, Charsets.UTF_16LE) }.trimEnd()

        private suspend fun bounded(label: String, settle: suspend () -> Unit, done: suspend () -> Boolean) {
            val limit = System.nanoTime() + LIMIT_NANOS
            while (!done()) {
                check(System.nanoTime() < limit) { "Timed out: $label" }
                settle()
            }
        }

        private suspend fun release(session: TerminalSession) =
            withContext(NonCancellable + Dispatchers.Main.immediate) { session.dispose() }

        /**
         * Opens the preview and its handle. A failure or cancellation before the frames reach the caller releases the
         * session here, on the main thread.
         */
        suspend fun open(context: Context, sample: ByteArray, columns: Int, rows: Int, settle: suspend () -> Unit): LocalFrames {
            val app = context.applicationContext as MokeApplication
            val (session, preview) = withContext(Dispatchers.Main.immediate) {
                val preview = PreviewTransport(app, sample)
                val session = TerminalSession(preview, 200, TerminalController(app), preview)
                session.updateSize(columns, rows, 8, 16)
                session to preview
            }
            var handle: TerminalHandle? = null
            try {
                bounded("admission", settle) {
                    // A refused admission ends the session without a root.
                    check(session.isRunning) { "The preview ended before it was admitted" }
                    preview.root != null
                }
                handle = checkNotNull(app.kernelHost.start().terminal(checkNotNull(preview.root)))
                return LocalFrames(app, session, handle, settle)
            } catch (failure: Throwable) {
                handle?.close()
                release(session)
                throw failure
            }
        }
    }
}
