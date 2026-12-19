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
        // A hit and a selection belong to confirmed frames and are carried to later frames only with proof.
        if ((previous?.textVersion != update.textVersion || previous.screenEpoch != update.screenEpoch) &&
            update.searchRefreshNeeded) search = null
        if (next.gap) {
            full = true
            hit = null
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
                        val target = hit
                        var kept = target?.let { carry(native, it, image) }
                        if (owner != binding || dead) continue
                        // Recognized on the old base meanwhile: only unchanged text carries it over.
                        if (hit !== target) kept = hit?.let { found -> base?.let { follow(found, it, image) } }
                        // Never withheld: what this frame cannot prove is dropped, and the frame is drawn.
                        val selected = selections.publish(base, image)
                        retryMillis = 16L
                        oversized = false
                        hit = kept
                        base = image
                        if (!selected) (client as? TerminalController)?.view?.takeIf { it.isSelectingText }
                            ?.dismissTextSelectionMode()
                        selections.needsText(image)?.let { range ->
                            val text = runCatching { native.copy(image.stamp) }.getOrNull()
                            if (text != null && owner == binding) selections.read(range, text, image)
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
        val at = basis() ?: return null
        val ranges = spans ?: tap?.takeIf { x1 < 0 }
        val region = if (x1 < 0 && ranges == null) null else Region(y1,y2,x1,x2,ranges?.toList(),spans == null && x1 < 0,at)
        // The view moves its selection with the scroll offset, as the session moves the overlay it holds.
        val before = selections.wanted
        if (!selections.want(region, shown, base) && region?.tap == false)
            (client as? TerminalController)?.view?.dismissTextSelectionMode()
        if (selections.wanted !== before) request()
        sync()
        image.phase = !blink || blinkOn
        return image
    }
    override fun publishFrame(frame: DrawSource) = Unit
    override fun displayed(frame: DrawSource) {
        if (frame !== base || frame === shown) return
        shown = base
        sync()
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
        selections.detached()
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

    private fun stampOf(frame: VtFrame?): VtFrameStamp? = frame?.stamp?.takeIf {
        it.binding == binding && it.textVersion == contentVersion && it.screenEpoch == screenEpoch &&
            it.firstRow == top && it.fractionQ16 == fraction && it.columns == columns && it.terminalRows == rows
    }
    private fun displayedStamp() = stampOf(shown)
    /**
     * The drawn frame, while it is also the frame the session confirmed last and the view's coordinates
     * describe it. Only then may a gesture or overlay act on what the user sees.
     */
    private fun actionable() = shown?.takeIf { it === base }?.let(::stampOf)

    private fun basis() = state?.let { Basis(it.shift, it.historyGeneration, it.screenEpoch, it.layoutEpoch, it.alternate) }

    /** Rows of scrolling from [stamp] to the view's coordinates, or null when they describe different screens. */
    private fun offset(stamp: VtFrameStamp): Long? {
        val now = state ?: return null
        if (stamp.binding != binding || stamp.screenEpoch != now.screenEpoch || stamp.layoutEpoch != now.layoutEpoch ||
            stamp.historyGeneration != now.historyGeneration || stamp.alternate != now.alternate ||
            stamp.columns != size.columns || stamp.terminalRows != size.rows) return null
        return (now.shift - stamp.shift).takeIf { it >= 0 }
    }

    /** A recognition, verified on the confirmed frame [stamp] and in its coordinates. */
    private data class Hit(val stamp: VtFrameStamp, val col: Int, val row: Int, val caps: SelectionCaps,
                           val evidence: SelectionEvidence, val result: TextHit)
    /** Verified on [base] and every frame since its recognition. Each newly confirmed frame decides it again. */
    private var hit: Hit? = null

    private fun accepted(result: VtRecognition?): TextHit? = when (val link = result?.link) {
        null -> null
        VtLink.None -> result.hit
        VtLink.Unavailable -> result.hit?.takeIf { it.url == null && it.actions == listOf(TextAction.COPY) }
        is VtLink.Complete -> result.hit?.takeIf { it.url == link.target }
    }

    /** [found] on [image] when unchanged text carries it over from [from]. */
    private fun follow(found: Hit, from: VtFrame, image: VtFrame): Hit? {
        if (from.stamp != found.stamp) return null
        val step = followHit(found.result, from, image) as? HitFollow.Same ?: return null
        val moved = image.stamp.shift - from.stamp.shift
        return Hit(image.stamp, found.col, (found.row - moved).toInt(), found.caps, found.evidence.translated(moved), step.hit)
    }

    /**
     * Decides [found], verified on [base], on the newly confirmed [image]. Unchanged text carries it over.
     * Otherwise a selection or highlight that uses it asks for a new recognition on [image]; a target that
     * is no longer the same, or that [image] cannot decide, is dropped.
     */
    private suspend fun carry(native: TerminalHandle, found: Hit, image: VtFrame): Hit? {
        val from = base?.takeIf { it.stamp == found.stamp } ?: return null
        val delta = when (val step = followHit(found.result, from, image)) {
            is HitFollow.Same -> return follow(found, from, image)
            HitFollow.Lost -> return null
            is HitFollow.Recheck -> step.delta
        }
        if (selections.wanted == null && (client as? TerminalController)?.view?.isSelectingText != true) return null
        val row = (found.row - delta).toInt()
        if (row !in image.firstRow() until image.firstRow() + image.rowCount()) return null
        val evidence = found.evidence.translated(delta)
        val result = try {
            native.recognize(image.stamp, VtPoint(row, found.col), found.caps,
                VtEvidence(evidence.directories, evidence.paneLines))
        } catch (cancel: CancellationException) { throw cancel }
        catch (_: Exception) { return null }
        val next = accepted(result)?.takeIf { found.result.sameTarget(it, delta) } ?: return null
        return Hit(image.stamp, found.col, row, found.caps, evidence, next)
    }

    /** False delegates the gesture immediately. An accepted request always
     * completes in the same binding, including stale or failed recognition. */
    fun recognize(col: Int, row: Int, caps: SelectionCaps, evidence: SelectionEvidence, done: (Boolean) -> Unit): Boolean {
        hit = null
        val stamp = actionable() ?: return false
        val native = handle ?: return false
        if (dead) return false
        scope.launch {
            val result = runCatching {
                native.recognize(stamp, VtPoint(row, col), caps, VtEvidence(evidence.directories, evidence.paneLines))
            }.getOrNull()
            if (dead || binding != stamp.binding) return@launch
            val matched = if (stamp != actionable()) null else accepted(result)
            hit = matched?.let { Hit(stamp, col, row, caps, evidence, it) }
            done(matched != null)
        }
        return true
    }

    /** The hit at a cell in the view's coordinates, while it holds on the frame drawn next. */
    fun cached(col: Int, row: Int, caps: SelectionCaps, evidence: SelectionEvidence): TextHit? {
        val found = hit ?: return null
        val stamp = base?.stamp?.takeIf { it == found.stamp } ?: return null
        val delta = offset(stamp) ?: return null
        if (found.col != col || found.row - delta != row.toLong() || found.caps != caps) return null
        // Only a path resolves against where directories were reported; other targets are their cells alone.
        if (found.result.path != null && found.evidence.translated(delta) != evidence) return null
        return found.result.translated(delta)
    }

    private val selections = SelectionTrack()

    /** Brings the session's overlay to the proven region the view asks for, on a frame the user sees. */
    private fun sync() {
        if (dead || !selections.due()) return
        val stamp = actionable() ?: return
        val native = handle ?: return
        val next = selections.desired()
        // In the coordinates of the drawn frame, which are the view's own here.
        val cells = if (next == null) null else next.moved(basis() ?: return) ?: return
        val command = when {
            cells == null -> VtOverlay.Clear
            cells.spans != null -> VtOverlay.Entity(cells.spans.chunked(3).map { GridSpan(it[0], it[1], it[2] + 1) }, cells.tap)
            else -> VtOverlay.Select(VtPoint(cells.y1,cells.x1), VtPoint(cells.y2,cells.x2))
        }
        selections.sending = true
        scope.launch {
            val failure = try { native.overlay(stamp, command); null }
                catch (cancel: CancellationException) { throw cancel }
                catch (failure: Exception) { failure }
            if (binding != stamp.binding || dead) return@launch
            selections.sending = false
            when {
                failure == null -> {
                    selections.applied(next)
                    val frame = base?.takeIf { it.stamp == stamp }
                    val range = selections.needsText(frame)
                    if (frame != null && range != null) runCatching { native.copy(stamp) }.getOrNull()
                        ?.let { if (binding == stamp.binding) selections.read(range, it, frame) }
                }
                // Behind the session, which still holds what it held. The next drawn frame asks again.
                failure is VtException.Stale -> Unit
                next != null -> {
                    selections.refuse()
                    if (!next.tap) (client as? TerminalController)?.view?.dismissTextSelectionMode()
                }
                else -> selections.applied(null)
            }
            request()
            sync()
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
        val at = basis() ?: return ""
        return selections.text(Region(y1, y2, x1, x2, null, false, at))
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
