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
        // A hit and copied text belong to a confirmed frame and are carried to later frames only with proof.
        if ((previous?.textVersion != update.textVersion || previous.screenEpoch != update.screenEpoch) &&
            update.searchRefreshNeeded) search = null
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
                        val target = hit
                        val carried = if (target == null) Carry(null) else carry(native, target, image)
                        if (owner != binding || dead) continue
                        if (carried.retry || hit !== target) {
                            // Not drawable yet: the hit in use is undecided on this frame. A later one decides it.
                            dirty = true
                            continue
                        }
                        retryMillis = 16L
                        oversized = false
                        val from = base
                        hit = carried.hit
                        base = image
                        val selected = selection
                        if (selected != null && selected.spans == null && applied === selected) {
                            val text = runCatching { native.copy(image.stamp) }.getOrNull()
                            if (selected === selection && owner == binding && applied === selected)
                                copied = if (text != null) Copy(selected, image.stamp, text) else copied?.carried(from, image)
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
        // The view moves its selection with the scroll offset, as the session moves the applied overlay.
        if (!same(region, selection)) changeSelection(region)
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

    private fun stampOf(frame: VtFrame?): VtFrameStamp? = frame?.stamp?.takeIf {
        it.binding == binding && it.textVersion == contentVersion && it.screenEpoch == screenEpoch &&
            it.firstRow == top && it.fractionQ16 == fraction && it.columns == columns && it.terminalRows == rows
    }
    private fun displayedStamp() = stampOf(shown)
    /** The newest confirmed frame, which the view draws next, while the view's coordinates still describe it. */
    private fun currentStamp() = stampOf(base)

    /** Where the view's coordinates stand. A scroll offset relates two of them only within one screen and layout. */
    private data class Basis(val shift: Long, val generation: Long, val screen: Long, val layout: Long, val alternate: Boolean)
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
    /** Verified on [base] whenever set. Each newly confirmed frame decides it again before it is drawn. */
    private var hit: Hit? = null
    private class Carry(val hit: Hit?, val retry: Boolean = false)

    private fun accepted(result: VtRecognition?): TextHit? = when (val link = result?.link) {
        null -> null
        VtLink.None -> result.hit
        VtLink.Unavailable -> result.hit?.takeIf { it.url == null && it.actions == listOf(TextAction.COPY) }
        is VtLink.Complete -> result.hit?.takeIf { it.url == link.target }
    }

    /**
     * Decides [found], verified on [base], on the newly confirmed [image]. Unchanged text carries it over;
     * otherwise a selection or highlight that uses it asks for a new recognition on [image], and a target
     * that is no longer the same is dropped. When [image] cannot decide a hit in use, because it is already
     * behind the session or shows a viewport the view has since left, the caller waits for a later frame.
     */
    private suspend fun carry(native: TerminalHandle, found: Hit, image: VtFrame): Carry {
        val from = base?.takeIf { it.stamp == found.stamp } ?: return Carry(null)
        val delta = when (val step = followHit(found.result, from, image)) {
            is HitFollow.Same -> {
                val moved = image.stamp.shift - from.stamp.shift
                return Carry(Hit(image.stamp, found.col, (found.row - moved).toInt(), found.caps,
                    found.evidence.translated(moved), step.hit))
            }
            HitFollow.Lost -> return Carry(null)
            is HitFollow.Recheck -> step.delta
        }
        if (selection == null && (client as? TerminalController)?.view?.isSelectingText != true) return Carry(null)
        val row = (found.row - delta).toInt()
        if (row !in image.firstRow() until image.firstRow() + image.rowCount()) {
            // Off this frame. Out of the view's viewport it cannot be checked; otherwise a frame for it follows.
            return if (image.firstRow() == top && image.stamp.fractionQ16 == fraction) Carry(null) else Carry(found, retry = true)
        }
        val evidence = found.evidence.translated(delta)
        val result = try {
            native.recognize(image.stamp, VtPoint(row, found.col), found.caps,
                VtEvidence(evidence.directories, evidence.paneLines))
        } catch (cancel: CancellationException) { throw cancel }
        catch (_: VtException.Stale) { return Carry(found, retry = true) }
        catch (_: Exception) { return Carry(null) }
        val next = accepted(result)?.takeIf { found.result.sameTarget(it, delta) } ?: return Carry(null)
        return Carry(Hit(image.stamp, found.col, row, found.caps, evidence, next))
    }

    /** False delegates the gesture immediately. An accepted request always
     * completes in the same binding, including stale or failed recognition. */
    fun recognize(col: Int, row: Int, caps: SelectionCaps, evidence: SelectionEvidence, done: (Boolean) -> Unit): Boolean {
        hit = null
        val stamp = currentStamp() ?: return false
        val native = handle ?: return false
        if (dead) return false
        scope.launch {
            val result = runCatching {
                native.recognize(stamp, VtPoint(row, col), caps, VtEvidence(evidence.directories, evidence.paneLines))
            }.getOrNull()
            if (dead || binding != stamp.binding) return@launch
            val matched = if (stamp != currentStamp()) null else accepted(result)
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

    private data class Region(val y1: Int, val y2: Int, val x1: Int, val x2: Int, val spans: List<Int>?, val tap: Boolean,
                              val at: Basis) {
        /** The same cells in the coordinates [to], or null when no scroll offset relates the two. */
        fun moved(to: Basis): Region? {
            val d = to.shift - at.shift
            if (to.copy(shift = at.shift) != at || d !in 0..Int.MAX_VALUE.toLong()) return null
            if (d == 0L) return this
            val n = d.toInt()
            return Region(y1 - n, y2 - n, x1, x2, spans?.mapIndexed { i, v -> if (i % 3 == 0) v - n else v }, tap, to)
        }
    }
    private fun same(a: Region?, b: Region?) = if (a == null || b == null) a === b else b.moved(a.at) == a
    private var selection: Region? = null
    /** The text of [region], read on the confirmed frame [stamp]. */
    private data class Copy(val region: Region, val stamp: VtFrameStamp, val text: String) {
        /** The same text on [to], when the selected rows of [from], where it was read, are unchanged there. */
        fun carried(from: VtFrame?, to: VtFrame): Copy? {
            val read = from?.stamp?.takeIf { it == stamp } ?: return null
            val at = region.at
            val delta = to.scrolledSince(from) ?: return null
            val d = read.shift - at.shift
            if (read.historyGeneration != at.generation || read.screenEpoch != at.screen ||
                read.layoutEpoch != at.layout || read.alternate != at.alternate || d < 0) return null
            return if (to.keeps(from, region.y1 - d..region.y2 - d, delta)) copy(stamp = to.stamp) else null
        }
    }
    private var copied: Copy? = null
    private var applied: Region? = null
    private fun changeSelection(next: Region?) {
        val stamp = currentStamp() ?: return
        val native = handle ?: return
        val command = when {
            next == null -> VtOverlay.Clear
            next.spans != null -> VtOverlay.Entity(next.spans.chunked(3).map {
                GridSpan(it[0], it[1], it[2] + 1)
            }, next.tap)
            else -> VtOverlay.Select(VtPoint(next.y1,next.x1), VtPoint(next.y2,next.x2))
        }
        val previous = selection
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
                // Behind the session: the next draw asks again, in the view's coordinates at that point.
                // Whether those are still the same cells is decided by the view and the hit, not here.
                val stale = failure is VtException.Stale
                selection = if (stale && next == null) previous else null
                if (!stale) (client as? TerminalController)?.view?.dismissTextSelectionMode()
            }
            request()
        }
    }
    override fun dragSelection(startHandle: Boolean, row: Int, column: Int, y1: Int, y2: Int, x1: Int, x2: Int,
                               spans: IntArray?): IntArray? {
        if (currentStamp() == null) return null
        val end = if (startHandle) intArrayOf(row,column,y2,x2) else intArrayOf(y1,x1,row,column)
        if (end[0] > end[2] || (end[0] == end[2] && end[1] > end[3])) return null
        return end
    }
    override fun getSelectedText(x1: Int, y1: Int, x2: Int, y2: Int): String {
        val at = basis() ?: return ""
        val copy = copied?.takeIf { it.stamp == base?.stamp } ?: return ""
        return if (same(Region(y1, y2, x1, x2, null, false, at), copy.region)) copy.text else ""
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
