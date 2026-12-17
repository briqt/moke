package com.briqt.moke.terminal

import android.view.KeyEvent
import com.briqt.moke.core.uniffi.*
import com.termux.terminal.DrawSource
import com.termux.terminal.TerminalColors
import com.termux.terminal.TerminalEngine
import com.termux.terminal.TerminalEngine.Control
import com.termux.terminal.TerminalEngine.Screen
import com.termux.terminal.TerminalEngine.Search
import com.termux.terminal.TerminalOutput
import com.termux.terminal.TerminalSession
import com.termux.terminal.TerminalSessionClient
import java.util.UUID

/** Main thread only. Native state, event delivery and publication have one owner. */
internal class VtEngine private constructor(
    private val output: TerminalOutput,
    private var client: TerminalSessionClient?,
    private val vt: VtSession,
    private var size: VtSize,
) : TerminalEngine {
    internal val session = client?.engineSessionId() ?: (output as? TerminalSession)?.mHandle ?: UUID.randomUUID().toString()
    private val reader = VtFrameReader()
    private val screens = arrayOf(History(), History())
    private lateinit var state: VtEngineUpdate
    private var sequence = 0L
    private var revision = 0L
    private var title: String? = null
    private var dead = false
    private var failure = false
    private var visible = false
    private var visibilityEpoch = 0L
    private var binding = 0L
    private var retired = 0L
    private var top = 0
    private var fraction = 0.toUShort()
    private var published: VtFrame? = null
    private var dirty = true
    private var blink = false
    private var blinkOn = true
    private var cursorOn = true
    private var bracketed = false
    private var delivering = false
    private var visibilityPending = false

    companion object : TerminalEngine.Factory {
        override fun create(events: TerminalOutput, columns: Int, rows: Int, cellWidth: Int, cellHeight: Int,
                            transcriptRows: Int?, client: TerminalSessionClient?) =
            open(events, columns, rows, cellWidth, cellHeight, transcriptRows, client)

        override fun encodeBeforeSize(codePoint: Int, physical: Boolean, control: Boolean, alt: Boolean,
                                      destination: ByteArray): Int {
            val mods = (if (control) 4 else 0) or (if (alt) 8 else 0)
            val bytes = vtEncodeCharacter(codePoint.toUInt(), physical, mods.toUByte())
            bytes.copyInto(destination)
            return bytes.size
        }

        private fun geometry(cols: Int, rows: Int, w: Int, h: Int) =
            if (w == 0 && h == 0) VtSize(cols, rows, 1, 1) else VtSize(cols, rows, w, h)

        @JvmStatic fun open(events: TerminalOutput, cols: Int, rows: Int, w: Int, h: Int,
                            total: Int?, client: TerminalSessionClient?): VtEngine {
            val size = geometry(cols, rows, w, h)
            return connect(events, client, size, VtSession(size, maxOf(total ?: 2000, rows)))
        }

        internal fun connect(events: TerminalOutput, client: TerminalSessionClient?, size: VtSize, vt: VtSession): VtEngine {
            try {
                val engine = VtEngine(events, client, vt, size)
                engine.commit(VtMutation.Palette(TerminalColors.COLOR_SCHEME.mDefaultColors.toList()))
                engine.commit(engine.cursorPreference())
                return engine
            } catch (error: Throwable) {
                try { vt.shutdown() } finally { vt.close() }
                throw error
            }
        }
    }

    override fun failed() = failure
    override fun close() {
        if (dead) return
        dead = true
        client?.observeTerminalVisibility(null)
        published = null
        selection = null
        activeSearch = null
        try {
            vt.shutdown()
        } catch (_: VtException) {
            // Always release the UniFFI handle, including after native failure.
        } finally {
            vt.close()
        }
    }

    private fun fatal() {
        if (dead) return
        failure = true
        try { close() } finally { output.onEngineFailure() }
    }

    private inline fun <T> guarded(fallback: T, action: () -> T): T {
        if (dead) return fallback
        return try {
            action()
        } catch (_: VtException.Stale) {
            fallback
        } catch (_: VtException.Limit) {
            fallback
        } catch (_: VtException.Bounds) {
            fallback
        } catch (_: VtException.Closed) {
            fallback
        } catch (_: Exception) {
            fatal()
            fallback
        } catch (_: LinkageError) {
            fatal()
            fallback
        }
    }

    private fun mutate(mutation: VtMutation) {
        if (dead) return
        // A failed mutation may already have executed. Never try it twice.
        try {
            commit(mutation)
        } catch (_: Exception) {
            fatal()
        } catch (_: LinkageError) {
            fatal()
        }
    }

    private fun commit(mutation: VtMutation) {
        check(!delivering)
        val next = vt.applyMutation(session, mutation)
        check(next.sessionId == session)
        var expected = sequence
        for (event in next.events) check(event.sequence == ++expected)
        val old = if (::state.isInitialized) state else null
        if (old != null && (old.screenEpoch != next.screenEpoch || old.historyGeneration != next.historyGeneration ||
                old.layoutEpoch != next.layoutEpoch)) {
            selection = null
            activeSearch = null
        }
        if (mutation is VtMutation.Resize) size = mutation.size
        refresh = next.searchRefreshNeeded
        state = next
        revision = next.viewRevision
        history().depth = next.history
        history().generation = next.historyGeneration
        history().shift = next.shift
        dirty = true
        delivering = true
        try {
            for (event in next.events) {
                if (dead) return
                sequence = event.sequence
                deliver(event.effect)
            }
        } finally {
            next.events = emptyList()
            delivering = false
        }
        if (visibilityPending && !dead && !next.eof) visibilityChanged()
    }

    private fun deliver(effect: VtEngineEffect) {
        when (effect) {
            is VtEngineEffect.Reply -> output.write(effect.data, 0, effect.data.size)
            VtEngineEffect.Bell -> output.onBell()
            is VtEngineEffect.Title -> {
                val previous = title
                title = effect.text
                output.titleChanged(previous, title)
            }
            is VtEngineEffect.Clipboard -> {
                val owner = client?.activeTerminalId() ?: return
                val active = isVisible()
                val current = try {
                    vt.clipboardCurrent(effect.sessionId, effect.visibilityEpoch, owner, visibilityEpoch, active)
                } catch (_: Exception) { false }
                if (current && active && !visibilityPending) output.onRemoteCopyTextToClipboard(effect.text)
            }
            is VtEngineEffect.Notification -> output.onNotification(effect.title, effect.body)
            is VtEngineEffect.Directory -> output.onDirectoryAt(effect.uri, effect.point?.row ?: Int.MIN_VALUE,
                effect.point?.col ?: -1, effect.alternate, effect.screenEpoch, effect.historyGeneration, effect.shift)
            is VtEngineEffect.Color -> output.onColorsChanged()
            is VtEngineEffect.Mode -> {
                val id = effect.id.toInt()
                if (id == 25) cursorOn = effect.enabled
                if (id == 2004) bracketed = effect.enabled
                output.onControl(Control.MODE, id, effect.enabled)
            }
            is VtEngineEffect.Screen -> output.onControl(Control.SCREEN, 0, effect.alternate)
            is VtEngineEffect.SaveMode -> output.onControl(Control.SAVE_MODE, effect.id.toInt(), true)
            is VtEngineEffect.RestoreMode -> output.onControl(Control.RESTORE_MODE, effect.id.toInt(), true)
            VtEngineEffect.SaveCursor -> output.onControl(Control.SAVE_CURSOR, 0, true)
            VtEngineEffect.RestoreCursor -> output.onControl(Control.RESTORE_CURSOR, 0, true)
            is VtEngineEffect.Reset -> {
                cursorOn = true
                if (effect.kind != VtResetKind.SOFT) bracketed = false
                output.onControl(Control.RESET, effect.kind.ordinal, true)
            }
        }
    }

    override fun transportStarted() {
        if (!dead) client?.observeTerminalVisibility(::visibilityChanged)
    }
    private fun isVisible() = binding > 0 && client?.terminalVisible() == true && client?.activeTerminalId() == session

    override fun visibilityChanged() {
        if (dead || state.eof) return
        visibilityEpoch++
        visible = isVisible()
        visibilityPending = delivering
        if (!delivering) mutate(VtMutation.Feed(ByteArray(0), visible, visibilityEpoch))
    }
    override fun append(bytes: ByteArray, length: Int) {
        if (dead || state.eof || length == 0) return
        if (visible != isVisible()) visibilityChanged()
        mutate(VtMutation.Feed(if (length == bytes.size) bytes else bytes.copyOf(length), visible, visibilityEpoch))
    }
    override fun endOfInput() {
        if (!dead && !state.eof) {
            client?.observeTerminalVisibility(null)
            mutate(VtMutation.Eof)
        }
    }
    override fun updateTerminalSessionClient(client: TerminalSessionClient?) {
        this.client?.observeTerminalVisibility(null)
        this.client = client
        if (!dead && !state.eof) {
            client?.observeTerminalVisibility(::visibilityChanged)
            visibilityChanged()
        }
        setCursorStyle()
        blinkOn = true
    }
    override fun setMokeIgnoreAltScreen(ignore: Boolean) {
        if (!state.eof) mutate(VtMutation.PrimaryOnly(ignore))
    }
    override fun reset() { if (!state.eof) mutate(VtMutation.Reset) }
    override fun resetPalette() = setPalette(TerminalColors.COLOR_SCHEME.mDefaultColors)
    internal fun setPalette(colors: IntArray) = mutate(VtMutation.Palette(colors.toList()))
    override fun setResizeAnchor(row: Int, column: Int) = guarded(Unit) {
        val point = if (row in -state.history until size.rows && column in 0 until size.columns)
            VtPoint(row, column) else null
        vt.setResizeAnchor(point)
        history().hasAnchor = point != null
    }
    override fun takeResizeAnchor(): IntArray? = guarded(null) {
        val screen = history()
        if (!screen.hasAnchor) return@guarded null
        screen.hasAnchor = false
        vt.takeResizeAnchor()?.let { intArrayOf(it.col, it.row) }
    }
    override fun resize(columns: Int, rows: Int, cellWidth: Int, cellHeight: Int) {
        mutate(VtMutation.Resize(geometry(columns, rows, cellWidth, cellHeight), null))
        top = top.coerceIn(-state.history, 0)
        if (top == 0) fraction = 0u
    }
    override fun getColumns() = size.columns
    override fun getRows() = size.rows
    override fun getTitle() = title
    override fun getContentVersion() = state.textVersion
    override fun getScreenEpoch() = state.screenEpoch
    override fun getInputModeGeneration() = state.inputGeneration
    override fun isAlternateBufferActive() = state.alternate
    override fun isAutoScrollDisabled() = false
    override fun clearScrollCounter() = Unit
    override fun isMouseTrackingActive() = state.mouseMode.toInt() != 0
    override fun isBracketedPasteMode() = bracketed
    override fun isCursorEnabled() = cursorOn
    override fun setCursorBlinkState(visible: Boolean) { blinkOn = visible }
    override fun setCursorBlinkingEnabled(enabled: Boolean) { blink = enabled }
    private fun cursorPreference(): VtMutation {
        val shape = client?.terminalCursorStyle?.takeIf { it in DrawSource.BLOCK..DrawSource.BAR } ?: DrawSource.BLOCK
        return VtMutation.CursorStyle(shape.toUByte())
    }
    override fun setCursorStyle() = mutate(cursorPreference())
    override fun getCursorRow() = guarded(0) { window().cursorRow() }
    override fun getCursorCol() = guarded(0) { window().cursorColumn() }
    private fun history() = screens[if (state.alternate) 1 else 0]
    override fun getScreen(): Screen = history()

    private inner class History : Screen {
        var hasAnchor = false
        var depth = 0
        var shift = 0L
        var generation = 0L
        override fun getActiveTranscriptRows() = depth
        override fun getActiveRows() = depth + size.rows
        override fun getHistoryShift() = shift
        override fun getHistoryGeneration() = generation
        override fun getTranscriptText() = guarded("") {
            if (this === history()) vt.transcriptText().trim() else ""
        }
        override fun getLineWrap(row: Int) = guarded(false) {
            val f = window()
            f.lines.getOrNull(row - f.firstRow())?.bytes?.u8(0)?.and(1) == 1
        }
    }

    override fun viewport(binding: Long, top: Int, fraction: Float) {
        if (dead || binding <= retired || binding < this.binding) return
        if (binding != this.binding) {
            if (this.binding > 0) detachView(this.binding)
            this.binding = binding
            if (isVisible()) visibilityChanged()
        }
        this.top = top.coerceIn(-state.history, 0)
        this.fraction = if (this.top == 0) 0u else (fraction * 65536).toInt().coerceIn(0, 65535).toUShort()
    }

    override fun detachView(binding: Long) {
        if (binding != this.binding || dead) return
        this.binding = 0
        retired = binding
        visibilityChanged()
        guarded(Unit) { vt.detachView(binding) }
        published = null
        activeSearch = null
        selection = null
    }

    /** The candidate is private until every part and the native acknowledgement agree. */
    private fun window(force: Boolean = false): VtFrame {
        if (binding <= 0L || dead || delivering) throw VtException.Stale()
        val old = published
        if (!force && !dirty && old != null && old.firstRow() == top && old.stamp.fractionQ16 == fraction) return old
        val q = VtFrameRequest(session, binding, binding, top, fraction, if (force) 0 else old?.stamp?.frameId ?: 0, 0, 0u)
        repeat(2) { attempt ->
            try {
                val frame = reader.read(q, old, vt::framePart)
                val stamp = frame.stamp
                require(stamp.columns == size.columns && stamp.terminalRows == size.rows &&
                    stamp.screenEpoch == state.screenEpoch && stamp.layoutEpoch == state.layoutEpoch &&
                    stamp.alternate == state.alternate && stamp.historyGeneration == state.historyGeneration &&
                    stamp.shift == state.shift && stamp.textVersion == state.textVersion &&
                    stamp.viewRevision >= revision && frame.historyDepth() == state.history &&
                    frame.sequence == sequence && frame.inputGeneration() == state.inputGeneration &&
                    frame.encoding == state.encodingRevision)
                vt.publishFrame(stamp)
                published = frame
                revision = stamp.viewRevision
                cursorOn = frame.cursorEnabled()
                dirty = false
                return frame
            } catch (error: Exception) {
                if (error is VtException && error !is VtException.Stale) {
                    throw IllegalStateException("Cannot obtain terminal frame", error)
                }
                if (attempt != 0) throw IllegalStateException("Invalid terminal frame", error)
                q.baseId = 0
            }
        }
        error("Missing terminal frame")
    }

    private inline fun <T> stamped(action: (VtFrameStamp) -> T): T {
        val frame = window()
        return try {
            action(frame.stamp)
        } catch (_: VtException.Stale) {
            if (binding != frame.binding() || dead) throw VtException.Stale()
            action(window(force = true).stamp)
        }
    }

    override fun frame(binding: Long, top: Int, fraction: Float, y1: Int, y2: Int, x1: Int, x2: Int,
                       selection: IntArray?, tap: IntArray?): DrawSource? =
        guarded(null) {
            viewport(binding, top, fraction)
            if (binding != this.binding) return@guarded null
            val discarded = try {
                syncSelection(y1, y2, x1, x2, selection, tap)
                false
            } catch (error: VtException) {
                if (error !is VtException.Stale && error !is VtException.Bounds && error !is VtException.Limit) throw error
                // The grid is still drawable. Clear any previously committed
                // region and let the view dismiss the corresponding handles.
                if (this.selection != null) {
                    revision = vt.discardSelection(binding)
                    dirty = true
                }
                this.selection = null
                true
            }
            window().also {
                it.phase = !blink || blinkOn
                it.discarded = discarded
            }
        }

    override fun publishFrame(frame: DrawSource) {
        // Stamped operations also publish. A draw must only consume that same complete window.
        check(frame === published)
    }

    private class Region(val y1: Int, val y2: Int, val x1: Int, val x2: Int, val spans: IntArray?, val tap: Boolean)
    private var selection: Region? = null

    private fun overlay(action: VtOverlay): VtSelection {
        val result = stamped { vt.updateOverlay(it, action) }
        revision = result.viewRevision
        dirty = true
        return result
    }

    private fun syncSelection(y1: Int, y2: Int, x1: Int, x2: Int, spans: IntArray?, tap: IntArray?) {
        val isTap = spans == null && x1 < 0 && tap != null
        val ranges = if (isTap) tap else spans
        val old = selection
        if (ranges == null && x1 < 0) {
            if (old != null) {
                overlay(VtOverlay.Clear)
                selection = null
            }
            return
        }
        if (old != null && old.y1 == y1 && old.y2 == y2 && old.x1 == x1 && old.x2 == x2 &&
            old.tap == isTap && old.spans.contentEquals(ranges)) return
        if (ranges != null) {
            if (ranges.isEmpty() || ranges.size % 3 != 0) throw VtException.Bounds()
            if (ranges.size / 3 > 65536) throw VtException.Limit()
            if (isTap && old != null && !old.tap) overlay(VtOverlay.Clear)
            val list = List(ranges.size / 3) { i ->
                GridSpan(ranges[i * 3], ranges[i * 3 + 1], ranges[i * 3 + 2] + 1)
            }
            overlay(VtOverlay.Entity(list, isTap))
        } else {
            overlay(VtOverlay.Select(VtPoint(y1, x1), VtPoint(y2, x2)))
        }
        selection = Region(y1, y2, x1, x2, ranges?.clone(), isTap)
    }

    override fun dragSelection(startHandle: Boolean, row: Int, column: Int,
                               y1: Int, y2: Int, x1: Int, x2: Int, spans: IntArray?): IntArray? = guarded(null) {
        syncSelection(y1, y2, x1, x2, spans, null)
        val result = overlay(VtOverlay.Drag(startHandle, VtPoint(row, column)))
        val a = result.start ?: return@guarded null
        val b = result.end ?: return@guarded null
        selection = Region(a.row, b.row, a.col, b.col, null, false)
        intArrayOf(a.row, a.col, b.row, b.col)
    }
    override fun getSelectedText(x1: Int, y1: Int, x2: Int, y2: Int): String = guarded("") {
        syncSelection(y1, y2, x1, x2, null, null)
        stamped { vt.copySelection(it) }
    }
    override fun visibleText(firstRow: Int): String = guarded("") {
        if (firstRow != top) return@guarded ""
        stamped { vt.visibleText(it) }
    }
    // The app always supplies a recognizer. Do not scan or reclassify native text in the view.
    override fun wordAt(row: Int, col: Int) = intArrayOf(col, col)
    override fun selectionColumn(row: Int, col: Int, start: Boolean) = col
    fun <T> recognizeAt(col: Int, row: Int, read: (VtSessionInterface, VtFrameStamp, VtPoint) -> T?): T? =
        guarded(null) {
            val first = window().stamp
            val viewportRow = row - first.firstRow
            stamped { stamp ->
                if (stamp.binding != first.binding || stamp.screenEpoch != first.screenEpoch ||
                    stamp.historyGeneration != first.historyGeneration || viewportRow !in 0 until stamp.rowCount) null
                else read(vt, stamp, VtPoint(stamp.firstRow + viewportRow, col))
            }
        }

    private var queryId = 0L
    private var activeSearch: Results? = null
    private var refresh = false
    private inner class Results(val query: String, val id: Long) : Search {
        var result: VtFindResult? = null
        val owner = binding
        private val grid = history()
        private var offset = grid.shift
        private var gen = grid.generation
        override fun screen(): Screen = grid
        override fun shift() = offset
        override fun generation() = gen
        override fun count() = result?.count?.toInt() ?: 0
        override fun firstRow(match: Int) = result?.target?.row ?: 0
        override fun firstCol(match: Int) = result?.target?.col ?: 0
        override fun lastRow(match: Int) = firstRow(match)
        override fun complete() = result?.complete != false
        override fun focus(suggested: Int) = result?.focused?.toInt() ?: -1
        override fun retainFocus(previous: Search, index: Int) = focus(-1)

        fun advance(action: VtFind) {
            if (owner != binding || activeSearch !== this) return
            val next = stamped { vt.findText(it, id, action) }
            check(next.queryId == id && next.binding == binding && next.textVersion == state.textVersion)
            offset = grid.shift
            gen = grid.generation
            result = next
            revision = next.viewRevision
            dirty = true
            if (next.complete) refresh = false
        }
        override fun step(forward: Boolean, suggested: Int): Int = guarded(-1) {
            if (activeSearch !== this || !complete()) return@guarded -1
            advance(VtFind.Step(forward))
            focus(-1)
        }
    }
    override fun clearSearch() {
        activeSearch = null
        refresh = false
        if (binding > 0) guarded(Unit) {
            val id = ++queryId
            revision = stamped { vt.findText(it, id, VtFind.Clear) }.viewRevision
            dirty = true
        }
    }
    override fun needsSearchRefresh() = refresh || activeSearch == null
    override fun search(query: String): Search {
        val pending = activeSearch
        val resume = pending != null && pending.query == query && pending.owner == binding && !pending.complete()
        val search = if (resume) checkNotNull(pending) else Results(query, ++queryId)
        activeSearch = search
        guarded(Unit) {
            if (resume) {
                try {
                    search.advance(VtFind.Continue)
                } catch (_: VtException.Stale) {
                    search.advance(VtFind.Start(query))
                }
            } else search.advance(VtFind.Start(query))
        }
        return search
    }

    override fun scrollRoute(mode: Int) = route(mode, false, !state.eof)
    override fun route(mode: Int, selecting: Boolean, running: Boolean): Int = guarded(TerminalEngine.ACTION_NONE) {
        val request = when (mode) {
            TerminalEngine.MODE_ARROWS -> VtScrollMode.ARROWS
            TerminalEngine.MODE_WHEEL -> VtScrollMode.WHEEL
            else -> VtScrollMode.SMART
        }
        when (stamped { vt.scrollRoute(it, state.inputGeneration, request, selecting, running) }) {
            VtScrollRoute.LOCAL -> TerminalEngine.ACTION_LOCAL
            VtScrollRoute.ARROWS -> TerminalEngine.ACTION_ARROWS
            VtScrollRoute.WHEEL -> TerminalEngine.ACTION_WHEEL
            VtScrollRoute.IGNORE -> TerminalEngine.ACTION_NONE
        }
    }

    private fun encode(input: VtInput): ByteArray? = guarded(null) {
        if (state.eof) null else vt.encodeInput(state.encodingRevision, input)
    }
    override fun encodeKey(keyCode: Int, modifiers: Int): String? {
        val mask = (modifiers ushr 28).toUByte()
        val key = KeyEvent.keyCodeToString(keyCode).removePrefix("KEYCODE_")
        return encode(VtInput.Physical(key, mask))?.decodeToString()
    }
    override fun encodeCharacter(codePoint: Int, physical: Boolean, controlDown: Boolean, altDown: Boolean,
                                 destination: ByteArray): Int {
        val mods = (if (controlDown) 4 else 0) or (if (altDown) 8 else 0)
        val bytes = encode(VtInput.Character(codePoint.toUInt(), physical, mods.toUByte())) ?: return 0
        bytes.copyInto(destination)
        return bytes.size
    }
    fun encodeExtraKey(key: ExtraInput) = encode(key.input())?.decodeToString().orEmpty()

    override fun encodeMouseEvent(button: Int, x: Int, y: Int, pressed: Boolean) =
        encode(VtInput.Mouse(button.toUByte(), x, y, pressed))
    override fun sendMouseEvent(button: Int, x: Int, y: Int, pressed: Boolean) {
        encodeMouseEvent(button, x, y, pressed)?.let { output.write(it, 0, it.size) }
    }
    override fun formatPaste(text: String): String? = encode(VtInput.Paste(text))?.decodeToString()
    override fun paste(text: String) {
        encode(VtInput.Paste(text))?.let { output.write(it, 0, it.size) }
    }
}
