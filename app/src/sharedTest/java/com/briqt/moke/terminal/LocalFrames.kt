package com.briqt.moke.terminal

import android.content.Context
import com.briqt.moke.MokeApplication
import com.briqt.moke.core.uniffi.TerminalHandle
import com.briqt.moke.core.uniffi.VtFrameRequest
import com.termux.terminal.TerminalSession
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout

/**
 * A preview terminal on the application's kernel that draws [sample], bound to no view, so a test owns its frame
 * requests, confirmations and searches. [settle] lets pending main-thread work run between checks. Every wait,
 * including a read that is still suspended, gives up after [LIMIT_MILLIS].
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
    suspend fun titled(title: String) = within("title $title") {
        var after = 0uL
        poll(settle) {
            val projection = handle.next(after)
            after = projection.through
            projection.established && projection.title == title
        }
    }

    /** Waits until the session is ready and a full frame shows [shown]. */
    suspend fun until(shown: (VtFrame) -> Boolean): VtFrame = within("a frame shown") {
        var after = 0uL
        poll(settle) { handle.next(after).also { after = it.through }.established }
        var found: VtFrame? = null
        poll(settle) {
            val frame = read()
            if (shown(frame)) found = frame else frame.close()
            found != null
        }
        checkNotNull(found)
    }

    /** Releases the handle and the session, then waits until the application reclaimed the admission. */
    suspend fun close() {
        try {
            handle.close()
        } finally {
            release(session)
            within("admission reclaimed") { poll(settle) { app.kernelHost.idle } }
        }
    }

    companion object {
        private const val LIMIT_MILLIS = 20_000L

        /** The text of [row] in [frame], trailing blanks trimmed. */
        fun text(frame: VtFrame, row: Int): String =
            frame.lines[row - frame.firstRow()].let { String(it.bytes, ROW_HEADER, it.units * 2, Charsets.UTF_16LE) }.trimEnd()

        /** Runs [block] within the limit; running out is a failure named by [label], not a cancellation. */
        private suspend fun <T> within(label: String, block: suspend CoroutineScope.() -> T): T = try {
            withTimeout(LIMIT_MILLIS, block)
        } catch (timeout: TimeoutCancellationException) {
            throw IllegalStateException("Timed out: $label", timeout)
        }

        private suspend fun poll(settle: suspend () -> Unit, done: suspend () -> Boolean) {
            while (!done()) settle()
        }

        private suspend fun release(session: TerminalSession) =
            withContext(NonCancellable + Dispatchers.Main.immediate) { session.dispose() }

        /**
         * Opens the preview and its handle within the limit. The session is recorded as soon as it exists, so a failure
         * or cancellation before the frames reach the caller releases it here, on the main thread.
         */
        suspend fun open(context: Context, sample: ByteArray, columns: Int, rows: Int, settle: suspend () -> Unit): LocalFrames {
            val app = context.applicationContext as MokeApplication
            var session: TerminalSession? = null
            var handle: TerminalHandle? = null
            var delivered = false
            try {
                val frames = within("open") {
                    val preview = withContext(Dispatchers.Main.immediate) {
                        PreviewTransport(app, sample).also { preview ->
                            val created = TerminalSession(preview, 200, TerminalController(app), preview)
                            session = created
                            created.updateSize(columns, rows, 8, 16)
                        }
                    }
                    val opened = checkNotNull(session)
                    poll(settle) {
                        // A refused admission ends the session without a root.
                        check(opened.isRunning) { "The preview ended before it was admitted" }
                        preview.root != null
                    }
                    val terminal = checkNotNull(app.kernelHost.start().terminal(checkNotNull(preview.root)))
                    handle = terminal
                    LocalFrames(app, opened, terminal, settle)
                }
                // A timeout can drop the result even as the block returns, so delivery counts only here.
                delivered = true
                return frames
            } finally {
                if (!delivered) {
                    try {
                        handle?.close()
                    } finally {
                        session?.let { release(it) }
                    }
                }
            }
        }
    }
}
