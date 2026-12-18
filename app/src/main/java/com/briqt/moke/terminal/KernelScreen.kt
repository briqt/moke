package com.briqt.moke.terminal

import android.view.KeyEvent
import com.briqt.moke.core.uniffi.*
import com.termux.terminal.*
import com.termux.terminal.TerminalEngine.Control
import com.termux.terminal.TerminalEngine.Screen
import com.termux.terminal.TerminalEngine.Search
import kotlinx.coroutines.*

/** Main-thread projection. Native mutation, input encoding and replies belong to the session. */
internal class KernelScreen(
    private val transport: KernelSshTransport,
    private val session: TerminalSession,
    private var client: TerminalSessionClient,
    var size: VtSize,
) : TerminalEngine {
    val id = client.engineSessionId() ?: session.mHandle
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val reader by lazy { VtFrameReader() }
    private var handle: TerminalHandle? = null
    private var routes = emptyList<VtScrollRoute>()
    private var state: VtEngineUpdate? = null
    private var binding = 0L
    private var retired = 0L
    private var top = 0
    private var fraction = 0.toUShort()
    private var base: VtFrame? = null
    private var shown: VtFrame? = null
    private var dirty = false
    private var full = true
    private var fetching = false
    private var clipboardSequence = 0L
    private var retryMillis = 16L
    private var oversized = false
    private var dead = false
    private var blink = false
    private var blinkOn = true
    private var title = ""
    private var bracketed = false
    private var anchor: VtPoint? = null
    private var epoch = 0L
    private var inputs = 0uL
    private var pane = 0uL
    private var scroll: TerminalScrollToken? = null
    private var token = 0uL
    private val screens = arrayOf(History(), History())

    private fun visible() = binding > 0 && client.terminalVisible() && client.activeTerminalId() == id
    private var sample = 0uL
    fun sampleChanged(value: ULong) {
        if (value <= sample || dead) return
        sample = value
        publishContext()
    }
    fun context() = TerminalContext(visible(), epoch, inputs, pane, sample)
    private fun publishContext() {
        val snapshot = context()
        val generation = token
        if (!dead) transport.control(ScreenCommand.CONTEXT) { it.changeContext(snapshot, generation) }
    }
    fun inputChanged() { inputs++; publishContext() }
    fun paneChanged(revision: Long) {
        if (dead || revision.toULong() <= pane) return
        pane = revision.toULong()
        publishContext()
    }
    override fun transportStarted() = client.observeTerminalVisibility(::visibilityChanged)
    override fun visibilityChanged() { epoch++; publishContext() }
    override fun updateTerminalSessionClient(client: TerminalSessionClient) {
        this.client.observeTerminalVisibility(null)
        this.client = client
        transportStarted()
        visibilityChanged()
    }

    fun project(native: TerminalHandle, next: TerminalProjection) {
        if (dead || next.update.sessionId != id) return
        handle = native
        val previous = state
        val update = next.update
        state = update
        routes = next.routes
        if (previous?.textVersion != update.textVersion || previous.screenEpoch != update.screenEpoch) {
            hit = null
            copied = null
            if (update.searchRefreshNeeded) search = null
        }
        if (next.gap) {
            full = true
            hit = null
            copied = null
            selection = null
            applied = null
            search = null
            (client as? TerminalController)?.invalidateDirectoryEvidence()
        }
        if (title != next.title) {
            val old = title
            title = next.title
            session.titleChanged(old, title)
        }
        for (event in update.events) when (val effect = event.effect) {
            VtEngineEffect.Bell -> session.onBell()
            is VtEngineEffect.Notification -> session.onNotification(effect.title, effect.body)
            is VtEngineEffect.Clipboard -> if (visible() && effect.sessionId == id && epoch == effect.visibilityEpoch) {
                clipboardSequence = event.sequence
                scope.launch {
                    if (runCatching { native.clipboardCurrent(id, effect.visibilityEpoch) }.getOrDefault(false) &&
                        !dead && visible() && epoch == effect.visibilityEpoch && clipboardSequence == event.sequence)
                        session.onRemoteCopyTextToClipboard(effect.text)
                }
            }
            is VtEngineEffect.Directory -> session.onDirectoryAt(effect.uri, effect.point?.row ?: Int.MIN_VALUE,
                effect.point?.col ?: -1, effect.alternate, effect.screenEpoch, effect.historyGeneration, effect.shift)
            is VtEngineEffect.Color -> session.onColorsChanged()
            is VtEngineEffect.Mode -> {
                if (effect.id.toInt() == 2004) bracketed = effect.enabled
                session.onControl(Control.MODE, effect.id.toInt(), effect.enabled)
            }
            is VtEngineEffect.Screen -> session.onControl(Control.SCREEN, 0, effect.alternate)
            is VtEngineEffect.Reset -> {
                if (effect.kind != VtResetKind.SOFT) bracketed = false
                session.onControl(Control.RESET, effect.kind.ordinal, true)
            }
            is VtEngineEffect.SaveMode -> session.onControl(Control.SAVE_MODE, effect.id.toInt(), true)
            is VtEngineEffect.RestoreMode -> session.onControl(Control.RESTORE_MODE, effect.id.toInt(), true)
            VtEngineEffect.SaveCursor -> session.onControl(Control.SAVE_CURSOR, 0, true)
            VtEngineEffect.RestoreCursor -> session.onControl(Control.RESTORE_CURSOR, 0, true)
            is VtEngineEffect.Title, is VtEngineEffect.Reply -> Unit
        }
        client.onTextChanged(session)
        request()
    }

    override fun viewport(binding: Long, top: Int, fraction: Float) {
        if (dead || binding <= retired || binding < this.binding) return
        val changed = this.binding != binding
        if (changed) {
            if (this.binding != 0L) detachView(this.binding)
            this.binding = binding
            visibilityChanged()
        }
        val row = top.coerceIn(-(state?.history ?: 0), 0)
        val offset = if (row == 0) 0.toUShort() else (fraction * 65536).toInt().coerceIn(0, 65535).toUShort()
        if (!changed && row == this.top && offset == this.fraction) return
        this.top = row
        this.fraction = offset
        request()
    }

    private fun request() {
        dirty = true
        if (fetching || dead || binding <= 0 || handle == null) return
        fetching = true
        scope.launch {
            try {
                while (dirty && !dead && binding > 0) {
                    dirty = false
                    val native = handle ?: break
                    val owner = binding
                    val old = if (full) null else base
                    full = false
                    val q = VtFrameRequest(id, owner, owner, top, fraction, old?.stamp?.frameId ?: 0L, 0L, 0u)
                    try {
                        val image = withContext(Dispatchers.Default) {
                            reader.read(q, old) { native.framePart(it) }
                        }
                        if (owner != binding || dead) continue
                        native.confirm(image.stamp)
                        if (owner != binding || dead) continue
                        retryMillis = 16L
                        oversized = false
                        base = image
                        val selected = selection
                        if (selected != null && selected.spans == null && applied === selected) {
                            val text = runCatching { native.copy(image.stamp) }.getOrNull()
                            if (text != null && selected === selection && owner == binding && applied === selected)
                                copied = Copy(selected, image.stamp, text)
                        }
                        if (image.firstRow() == top && image.stamp.fractionQ16 == fraction) {
                            (client as? TerminalController)?.view?.invalidate()
                        }
                    } catch (cancel: CancellationException) { throw cancel }
                    catch (failure: Exception) {
                        if (owner != binding || dead) continue
                        full = true
                        when {
                            failure is VtException.Closed || failure is KernelException.Closed -> return@launch
                            failure is VtException.Limit -> {
                                // Only a new viewport or screen update can make this frame fit.
                                if (!oversized) transport.frameTooLarge()
                                oversized = true
                            }
                            old != null -> dirty = true
                            failure is VtException.FrameBusy -> {
                                // The last change may already be behind us. Retry even for a still screen.
                                delay(retryMillis)
                                retryMillis = (retryMillis * 2).coerceAtMost(500L)
                                if (owner == binding && !dead) dirty = true
                            }
                            failure !is VtException.Stale && failure !is VtException.Bounds -> session.onEngineFailure()
                        }
                    }
                }
            } finally { fetching = false }
        }
    }

    override fun frame(binding: Long, top: Int, fraction: Float, y1: Int, y2: Int, x1: Int, x2: Int,
                       spans: IntArray?, tap: IntArray?): DrawSource? {
        viewport(binding, top, fraction)
        if (this.binding != binding || dead) return null
        val image = base ?: return null
        if (image.columns() != size.columns || image.terminalRows() != size.rows) return null
        val ranges = spans ?: tap?.takeIf { x1 < 0 }
        val region = if (x1 < 0 && ranges == null) null else Region(y1,y2,x1,x2,ranges?.toList(),spans == null && x1 < 0)
        if (region != selection) changeSelection(region)
        image.phase = !blink || blinkOn
        return image
    }
    override fun publishFrame(frame: DrawSource) = Unit
    override fun displayed(frame: DrawSource) {
        if (frame === base) shown = base
    }
    override fun detachView(binding: Long) {
        if (binding != this.binding || binding <= 0) return
        this.binding = 0
        retired = binding
        visibilityChanged()
        transport.control(ScreenCommand.DETACH) { it.detach(binding) }
        shown = null
        base = null
        full = true
        search = null
        selection = null
        applied = null
        copied = null
        hit = null
    }
    override fun close() {
        dead = true
        client.observeTerminalVisibility(null)
        scope.cancel()
        base = null
        shown = null
        transport.close()
    }
    override fun append(bytes: ByteArray, length: Int) = error("Session owns output")
    override fun endOfInput() = Unit
    override fun setMokeIgnoreAltScreen(ignore: Boolean) = Unit
    override fun getColumns() = size.columns
    override fun getRows() = size.rows
    override fun getTitle() = title
    override fun getContentVersion() = state?.textVersion ?: 0
    override fun getScreenEpoch() = state?.screenEpoch ?: 0
    override fun getInputModeGeneration() = state?.inputGeneration ?: 0
    override fun isAlternateBufferActive() = state?.alternate == true
    override fun isMouseTrackingActive() = (state?.mouseMode?.toInt() ?: 0) != 0
    override fun isBracketedPasteMode() = bracketed
    override fun isCursorEnabled() = base?.cursorEnabled() == true
    override fun setCursorBlinkState(visible: Boolean) { blinkOn = visible }
    override fun setCursorBlinkingEnabled(enabled: Boolean) { blink = enabled }
    override fun getCursorRow() = shown?.cursorRow() ?: 0
    override fun getCursorCol() = shown?.cursorColumn() ?: 0
    override fun getScreen(): Screen = screens[if (isAlternateBufferActive) 1 else 0]
    private inner class History : Screen {
        override fun getActiveTranscriptRows() = state?.history ?: 0
        override fun getActiveRows() = activeTranscriptRows + size.rows
        override fun getHistoryShift() = state?.shift ?: 0
        override fun getHistoryGeneration() = state?.historyGeneration ?: 0
        override fun getTranscriptText() = visibleText(top)
        override fun getLineWrap(row: Int) = shown?.let { it.lines.getOrNull(row - it.firstRow())?.bytes?.u8(0)?.and(1) == 1 } ?: false
    }
    override fun visibleText(firstRow: Int): String {
        val image = shown?.takeIf { it.firstRow() == firstRow } ?: return ""
        return image.lines.joinToString("\n") { String(it.bytes, ROW_HEADER, it.units * 2, Charsets.UTF_16LE).trimEnd() }
    }
    fun cursor() = (client.terminalCursorStyle ?: DrawSource.BLOCK).coerceIn(0,2).toUByte()
    private fun change(kind: ScreenCommand, mutation: VtMutation) {
        transport.control(kind) { it.control(mutation) }
    }
    override fun setCursorStyle() = change(ScreenCommand.CURSOR, VtMutation.CursorStyle(cursor()))
    override fun reset() = change(ScreenCommand.RESET, VtMutation.Reset)
    override fun resetPalette() = change(ScreenCommand.PALETTE, VtMutation.Palette(TerminalColors.COLOR_SCHEME.mDefaultColors.toList()))
    override fun setResizeAnchor(row: Int, column: Int) { anchor = VtPoint(row,column) }
    override fun takeResizeAnchor() = anchor?.let { anchor = null; intArrayOf(it.col, it.row) }
    override fun resize(columns: Int, rows: Int, cellWidth: Int, cellHeight: Int) {
        size = VtSize(columns,rows,cellWidth,cellHeight)
        val next = VtMutation.Resize(size, anchor)
        val owner = binding
        transport.control(ScreenCommand.RESIZE) { native ->
            val moved = native.control(next)
            if (moved != null) withContext(Dispatchers.Main) {
                if (owner == binding && size == next.size) (client as? TerminalController)?.view?.setTopRow(moved.row)
            }
        }
    }

    private fun displayedStamp(): VtFrameStamp? = shown?.stamp?.takeIf {
        it.binding == binding && it.textVersion == contentVersion && it.screenEpoch == screenEpoch &&
            it.firstRow == top && it.fractionQ16 == fraction && it.columns == columns && it.terminalRows == rows
    }

    private data class Hit(val stamp: VtFrameStamp, val col: Int, val row: Int, val caps: SelectionCaps,
                           val evidence: SelectionEvidence, val result: TextHit)
    private var hit: Hit? = null
    /** False delegates the gesture immediately. An accepted request always
     * completes in the same binding, including stale or failed recognition. */
    fun recognize(col: Int, row: Int, caps: SelectionCaps, evidence: SelectionEvidence, done: (Boolean) -> Unit): Boolean {
        hit = null
        val stamp = displayedStamp() ?: return false
        val native = handle ?: return false
        if (dead) return false
        scope.launch {
            val result = runCatching {
                native.recognize(stamp, VtPoint(row, col), caps, VtEvidence(evidence.directories, evidence.paneLines))
            }.getOrNull()
            if (dead || binding != stamp.binding) return@launch
            val matched = if (result == null || stamp != displayedStamp()) null else when (val link = result.link) {
                VtLink.None -> result.hit
                VtLink.Unavailable -> result.hit?.takeIf { it.url == null && it.actions == listOf(TextAction.COPY) }
                is VtLink.Complete -> result.hit?.takeIf { it.url == link.target }
            }
            hit = matched?.let { Hit(stamp, col, row, caps, evidence, it) }
            done(matched != null)
        }
        return true
    }

    fun cached(col: Int, row: Int, caps: SelectionCaps, evidence: SelectionEvidence): TextHit? {
        val stamp = displayedStamp() ?: return null
        return hit?.takeIf { it.col == col && it.row == row && it.caps == caps && it.evidence == evidence &&
            it.stamp.binding == stamp.binding && it.stamp.textVersion == stamp.textVersion &&
            it.stamp.screenEpoch == stamp.screenEpoch && it.stamp.layoutEpoch == stamp.layoutEpoch }?.result
    }

    private data class Region(val y1: Int, val y2: Int, val x1: Int, val x2: Int, val spans: List<Int>?, val tap: Boolean)
    private var selection: Region? = null
    private data class Copy(val region: Region, val stamp: VtFrameStamp, val text: String)
    private var copied: Copy? = null
    private var applied: Region? = null
    private fun changeSelection(next: Region?) {
        val stamp = displayedStamp() ?: return
        val native = handle ?: return
        val command = when {
            next == null -> VtOverlay.Clear
            next.spans != null -> VtOverlay.Entity(next.spans.chunked(3).map {
                GridSpan(it[0], it[1], it[2] + 1)
            }, next.tap)
            else -> VtOverlay.Select(VtPoint(next.y1,next.x1), VtPoint(next.y2,next.x2))
        }
        selection = next
        applied = null
        copied = null
        scope.launch {
            if (binding != stamp.binding || selection !== next) return@launch
            val failure = runCatching { native.overlay(stamp, command) }.exceptionOrNull()
            if (binding != stamp.binding || selection !== next) return@launch
            if (failure == null) {
                applied = next
            } else {
                copied = null
                // A repaint may invalidate an ordinary selection while its handles
                // are still in use. Do not retry the same coordinates on new text.
                if (failure is VtException.Stale && next != null && next.spans == null) return@launch
                selection = null
                (client as? TerminalController)?.view?.dismissTextSelectionMode()
            }
            request()
        }
    }
    override fun dragSelection(startHandle: Boolean, row: Int, column: Int, y1: Int, y2: Int, x1: Int, x2: Int,
                               spans: IntArray?): IntArray? {
        if (displayedStamp() == null) return null
        val end = if (startHandle) intArrayOf(row,column,y2,x2) else intArrayOf(y1,x1,row,column)
        if (end[0] > end[2] || (end[0] == end[2] && end[1] > end[3])) return null
        return end
    }
    override fun getSelectedText(x1: Int, y1: Int, x2: Int, y2: Int): String {
        val stamp = displayedStamp() ?: return ""
        return copied?.takeIf { it.region == Region(y1, y2, x1, x2, null, false) && it.stamp == stamp }?.text.orEmpty()
    }

    private var queryId = 0L
    private var search: Results? = null
    private inner class Results(val query: String, val serial: Long) : Search {
        private val grid = getScreen()
        var result: VtFindResult? = null
        var pending = false
        var next: VtFind = VtFind.Start(query)
        override fun screen() = grid
        override fun shift() = grid.historyShift
        override fun generation() = grid.historyGeneration
        override fun count() = result?.count?.toInt() ?: 0
        override fun firstRow(match: Int) = result?.target?.row ?: 0
        override fun lastRow(match: Int) = firstRow(match)
        override fun complete() = !pending && result?.complete == true
        override fun focus() = result?.focused?.toInt() ?: -1
        override fun step(forward: Boolean): Int {
            if (!complete()) return -1
            next = VtFind.Step(forward)
            advance()
            return -1
        }
        fun advance() {
            if (pending) return
            val stamp = displayedStamp() ?: return
            val native = handle ?: return
            val step = next
            pending = true
            scope.launch {
                val value = runCatching { native.search(stamp,serial,step) }.getOrNull()
                pending = false
                if (search !== this@Results || binding != stamp.binding) return@launch
                result = value
                next = if (value == null) VtFind.Start(query) else VtFind.Continue
                if (value != null) {
                    request()
                    if (step is VtFind.Step) (client as? TerminalController)?.view?.onSearchStep(this@Results)
                }
            }
        }
    }
    override fun needsSearchRefresh() = search?.complete() != true
    override fun search(query: String): Search {
        val active = search?.takeIf { it.query == query } ?: Results(query,++queryId).also { search = it }
        if (!active.complete()) active.advance()
        return active
    }
    override fun clearSearch() {
        search = null
        val stamp = displayedStamp() ?: return
        val native = handle ?: return
        val serial = ++queryId
        scope.launch {
            if (runCatching { native.search(stamp,serial,VtFind.Clear) }.isSuccess) request()
        }
    }

    override fun scrollRoute(mode: Int) = route(mode,false,state?.eof == false)
    override fun route(mode: Int, selecting: Boolean, running: Boolean): Int {
        if (selecting) return TerminalEngine.ACTION_LOCAL
        return when (routes.getOrNull(mode)) {
            VtScrollRoute.LOCAL -> TerminalEngine.ACTION_LOCAL
            VtScrollRoute.ARROWS -> if (running) TerminalEngine.ACTION_ARROWS else TerminalEngine.ACTION_NONE
            VtScrollRoute.WHEEL -> if (running) TerminalEngine.ACTION_WHEEL else TerminalEngine.ACTION_NONE
            else -> TerminalEngine.ACTION_NONE
        }
    }
    override fun sendScrollIntent(arrows: Boolean, units: Int, x: Int, y: Int, gesture: TerminalScrollToken): Boolean {
        if (!gesture.isValid) return true
        if (scroll !== gesture) { scroll = gesture; token++; publishContext() }
        val intent = if (arrows) VtInput.Physical(if (units < 0) "DPAD_UP" else "DPAD_DOWN", 0u)
            else VtInput.Mouse(if (units < 0) 64u else 65u,x,y,true)
        transport.send(intent,kotlin.math.abs(units),token,inputModeGeneration)
        return true
    }
    override fun cancelScroll(gesture: TerminalScrollToken) {
        if (scroll === gesture) { scroll = null; token++; publishContext() }
    }
    override fun sendKeyIntent(keyCode: Int, modifiers: Int): Boolean {
        val key = KeyEvent.keyCodeToString(keyCode).removePrefix("KEYCODE_")
        if (key !in special && !key.startsWith("NUMPAD_") &&
            !(key == "SPACE" && modifiers and TerminalEngine.KEYMOD_CTRL != 0)) return false
        transport.send(VtInput.Physical(key,(modifiers ushr 28).toUByte()))
        return true
    }
    override fun encodeCharacter(codePoint: Int, physical: Boolean, controlDown: Boolean, altDown: Boolean,
                                 destination: ByteArray): Int {
        val mask = (if (controlDown) 4 else 0) or (if (altDown) 8 else 0)
        transport.send(VtInput.Character(codePoint.toUInt(),physical,mask.toUByte()))
        return 0
    }
    override fun encodeKey(keyCode: Int, modifiers: Int): String? = null
    override fun encodeMouseEvent(button: Int, x: Int, y: Int, pressed: Boolean): ByteArray? = null
    override fun sendMouseEvent(button: Int, x: Int, y: Int, pressed: Boolean) =
        transport.send(VtInput.Mouse(button.toUByte(),x,y,pressed))
    override fun formatPaste(text: String): String? = null
    override fun paste(text: String) = transport.send(VtInput.Paste(text))
    private companion object {
        val special = setOf("DPAD_CENTER","DPAD_UP","DPAD_DOWN","DPAD_LEFT","DPAD_RIGHT","MOVE_HOME","MOVE_END",
            "PAGE_UP","PAGE_DOWN","ESCAPE","INSERT","FORWARD_DEL","DEL","TAB","ENTER","SYSRQ","BREAK","NUM_LOCK") +
            (1..12).map { "F$it" }
    }
}
