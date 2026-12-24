package com.briqt.moke.terminal

import android.os.SystemClock
import android.view.Choreographer
import android.view.KeyEvent
import android.view.View
import com.briqt.moke.core.uniffi.*
import com.termux.view.DrawSource
import com.termux.view.MokeScroll
import com.termux.view.TerminalEngine
import com.termux.view.TerminalEngine.Control
import com.termux.view.TerminalEngine.Screen
import com.termux.view.TerminalEngine.Search
import java.util.UUID
import kotlin.math.abs
import kotlin.math.floor
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Main-thread projection. Native mutation, input encoding and replies belong to the session. */
internal class KernelScreen(
    private val transport: KernelTerminal,
    private val session: HostTerminalSession,
    private val controller: TerminalController,
    var size: VtSize,
) : TerminalEngine {
    val id = controller.engineSessionId() ?: UUID.randomUUID().toString()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val reader by lazy { VtFrameReader() }
    private var handle: TerminalHandle? = null
    private var routes = emptyList<VtScrollRoute>()
    private var state: VtEngineUpdate? = null
    private var binding = 0L
    private var retired = 0L
    /** The viewport as the view gave it last, in rows of [state], and where the history began then. */
    private var top = 0
    private var fraction = 0f
    private var topShift = 0L
    /** A gesture moved the viewport there, and none of its movement is to be left out. */
    private var scrolling = false
    /** When a gesture last moved the viewport: the rows around it are wanted for a while. */
    private var gestureAt = -GESTURE_MILLIS
    /** A gesture asked for the next frame, or may begin with it: that one has the rows around in any case. */
    private var touched = false
    /** When the grid last changed. Another change may follow at once and show some of the rows above. */
    private var resizedAt = -GESTURE_MILLIS
    /** With rows around it the frame was too large. */
    private var cramped = false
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
    var title = ""
        private set
    private var bracketed = false
    private var epoch = 0L
    private var inputs = 0uL
    private var pane = 0uL
    private var scroll = 0L
    private var token = 0uL
    private val screens = arrayOf(History(), History())

    private fun visible() = binding > 0 && controller.terminalVisible() && controller.activeTerminalId() == id
    /** The last pane sample taken. Written on the main thread only. */
    @Volatile var sample = 0uL
        private set
    fun sampleChanged(value: ULong) {
        if (value <= sample || dead) return
        sample = value
        publishContext()
    }
    fun context() = TerminalContext(visible(), epoch, inputs, pane, sample)
    private val contextState = MutableStateFlow(context())
    /** Every [context] as it changes. */
    val contexts = contextState.asStateFlow()
    private fun publishContext() {
        val snapshot = context()
        contextState.value = snapshot
        val generation = token
        if (!dead) transport.control(ScreenCommand.CONTEXT) { it.changeContext(snapshot, generation) }
    }
    fun inputChanged() { inputs++; publishContext() }
    fun paneChanged(revision: Long) {
        if (dead || revision.toULong() <= pane) return
        pane = revision.toULong()
        publishContext()
    }
    fun observeVisibility() = controller.observeTerminalVisibility(::visibilityChanged)
    fun visibilityChanged() {
        epoch++
        publishContext()
        if (dirty) request()
    }

    fun project(
        native: TerminalHandle,
        next: TerminalProjection,
        requestFrame: KernelScreen.() -> Unit = KernelScreen::request,
    ) {
        if (dead || next.update.sessionId != id) return
        handle = native
        val previous = state
        val update = next.update
        transport.projectHealth(next.mosh)
        // A new age alone does not invalidate the terminal or its selection.
        if (next.mosh != null && !next.gap && update.events.isEmpty() && update == previous &&
            routes == next.routes && title == next.title) return
        // Keep only persistent state. Dispatch this delivery's events below.
        state = if (update.events.isEmpty()) update else update.copy(events = emptyList())
        if (previous != null && (update.cleared != previous.cleared || update.screenEpoch != previous.screenEpoch)) left()
        routes = next.routes
        controller.onScreenProjected()
        // A lost event changes nothing for search: the flag holds until a pass completes, and passes survive output.
        if (update.searchRefreshNeeded) search?.let { it.changed = maxOf(it.changed, update.textVersion) }
        if (next.gap) {
            full = true
            controller.invalidateDirectoryEvidence()
            if (update.encodingRevision != previous?.encodingRevision) controller.onControl(Control.MOUSE_OFF)
        }
        if (title != next.title) {
            title = next.title
            controller.onTitleChanged(title)
        }
        for (event in update.events) when (val effect = event.effect) {
            VtEngineEffect.Bell -> controller.onBell()
            is VtEngineEffect.Notification -> controller.onNotification(effect.title, effect.body)
            is VtEngineEffect.Clipboard -> if (visible() && effect.sessionId == id && epoch == effect.visibilityEpoch) {
                clipboardSequence = event.sequence
                scope.launch {
                    if (runCatching { native.clipboardCurrent(id, effect.visibilityEpoch) }.getOrDefault(false) &&
                        !dead && visible() && epoch == effect.visibilityEpoch && clipboardSequence == event.sequence)
                        controller.onRemoteCopyTextToClipboard(effect.text)
                }
            }
            is VtEngineEffect.Directory -> controller.onDirectoryAt(this, effect.uri, effect.point?.row ?: Int.MIN_VALUE,
                effect.point?.col ?: -1, effect.alternate, effect.screenEpoch, effect.historyGeneration, effect.shift)
            is VtEngineEffect.Color -> controller.onColorsChanged()
            is VtEngineEffect.Mode -> {
                if (effect.id.toInt() == 2004) bracketed = effect.enabled
                val off = !effect.enabled && effect.id.toInt() in MOUSE_MODES
                controller.onControl(if (off) Control.MOUSE_OFF else Control.MODE)
            }
            is VtEngineEffect.Screen -> controller.onControl(Control.SCREEN)
            is VtEngineEffect.Reset -> {
                if (effect.kind != VtResetKind.SOFT) bracketed = false
                controller.onControl(Control.RESET)
            }
            is VtEngineEffect.SaveMode -> controller.onControl(Control.SAVE_MODE)
            is VtEngineEffect.RestoreMode -> controller.onControl(Control.RESTORE_MODE)
            VtEngineEffect.SaveCursor -> controller.onControl(Control.SAVE_CURSOR)
            VtEngineEffect.RestoreCursor -> controller.onControl(Control.RESTORE_CURSOR)
            is VtEngineEffect.Title, is VtEngineEffect.Reply -> Unit
        }
        controller.onTextChanged()
        requestFrame()
    }

    override fun viewport(binding: Long, top: Int, fraction: Float) = move(binding, top, fraction, false)
    override fun scroll(binding: Long, top: Int, fraction: Float) = move(binding, top, fraction, true)

    private fun move(binding: Long, top: Int, fraction: Float, gesture: Boolean) {
        if (dead || binding <= retired || binding < this.binding) return
        val changed = this.binding != binding
        if (changed) {
            if (this.binding != 0L) detachView(this.binding)
            this.binding = binding
            visibilityChanged()
        }
        val row = top.coerceIn(-(state?.history ?: 0), 0)
        val offset = if (row == 0) 0f else fraction
        val shift = state?.shift ?: 0L
        if (!gesture && !changed && row == this.top && offset == this.fraction && shift == topShift) return
        // Rows that only moved up with new output are the same ones as before.
        val moved = changed || offset != this.fraction ||
            row != this.top && row + shift != this.top + topShift
        this.top = row
        this.fraction = offset
        topShift = shift
        if (moved) {
            scrolling = gesture
            // At the last row output is followed again, and its frames are as large as ever.
            gestureAt = if (gesture && row != 0) SystemClock.uptimeMillis() else -GESTURE_MILLIS
        }
        if (!changed && holds(if (gesture) margin() / 2 else 0)) return
        touched = gesture
        request()
    }

    /** Rows to have above and below the viewport while a gesture moves it. */
    private fun margin(): Int {
        val most = minOf(MAX_ROWS, MAX_CELLS / size.columns.coerceAtLeast(1))
        return if (cramped) 0 else ((most - size.rows - 1) / 2).coerceIn(0, size.rows)
    }

    /** Whether the viewport can be drawn now, with [more] rows on either side or all there are. */
    private fun holds(more: Int): Boolean {
        val image = base ?: return false
        val at = rowIn(image) ?: return false
        val held = image.stamp
        val end = at + held.terminalRows + if (fraction > 0f) 1 else 0
        return held.columns == size.columns && held.terminalRows == size.rows &&
            maxOf(at - more, -image.historyDepth().toLong()) >= held.firstRow &&
            minOf(end + more, held.terminalRows.toLong()) <= held.firstRow.toLong() + held.rowCount && at <= 0
    }

    /** The row of [image] that the viewport starts with, or null if it is of another screen. */
    private fun rowIn(image: VtFrame): Long? {
        val now = projectionBasis() ?: return null
        val then = image.stamp.let { VtBasis(it.alternate, it.screenEpoch, it.historyGeneration, it.shift) }
        return if (!sameScreen(now, then)) null else if (top == 0) 0L else top + (topShift - then.shift)
    }

    /** It shows the screen as it is since that was last switched, reset or cleared. Nothing starts from another one. */
    private fun VtFrame.current() = state?.let {
        alternate() == it.alternate && screenEpoch() == it.screenEpoch && textVersion() >= it.cleared
    } == true
    /** What may be set to other rows or another size: the newest one first, unless it may not have what is read. */
    private fun images() = listOfNotNull(base, shown.takeIf { it !== base }).filter { it.current() }.sortedBy {
        // The last rows are the same ones by any count.
        !it.placed && (if (top == 0) 0L else rowIn(it))?.let { at -> it.holds(at, fraction) } != true
    }
    /** A whole screen that was left may stay as it is drawn until the next one is here: an empty view would flash. */
    private fun remains() = shown?.takeIf { it.fits() && !it.fitted }

    /** Nothing reads out what is drawn any more, and an earlier frame that was cut for another size goes. */
    private fun left() {
        drawnRows = null
        describe()
        controller.view?.onEngineScreenLeft()
        if (remains() == null) controller.view?.invalidate()
    }

    /**
     * The frame to draw, set to the viewport: the newest one that has its rows, which may be the one drawn last. With
     * neither, a gesture that got ahead stops at the closest row that one of them has, and otherwise what is drawn
     * stays as it is until the rows are here.
     */
    private fun front(images: List<VtFrame>): VtFrame {
        val rows = images.filter { it.fits() }.mapNotNull { image -> rowIn(image)?.let { image to it } }
        rows.firstOrNull { (image, at) -> image.show(at, fraction) }?.let { return it.first.also { image -> image.placed = true } }
        // Unless it was set to another height meanwhile, and there was no frame of that.
        if (!scrolling || rows.isEmpty()) return (images.firstOrNull { it === shown && it.fits() } ?: images.first())
            .also { if (it.fitted) fit(it, size.rows) }
        val (image, at) = rows.minBy { (image, at) -> abs(at + fraction - image.nearest(at)) }
        image.show(image.nearest(at), 0f)
        return image
    }

    /** Completes at the display refresh after the last confirmation: at most one confirmation per refresh. */
    private var refresh: CompletableDeferred<Unit>? = null
    /**
     * That confirmation was the first after a rest. The next one does not wait then, so that what follows an update at
     * once, as the rest of it does, is drawn together with it.
     */
    private var leading = false
    private fun paced() {
        val next = CompletableDeferred<Unit>()
        refresh = next
        Choreographer.getInstance().postFrameCallback { next.complete(Unit) }
    }

    /** Nobody sees what would be drawn. The application starts before its window shows, which asks for the frame in time. */
    private fun hidden() = !TerminalAlerts.appVisible &&
        controller.view?.let { it.isAttachedToWindow && it.windowVisibility != View.VISIBLE } == true

    private fun request() {
        dirty = true
        if (fetching || dead || binding <= 0 || handle == null) return
        fetching = true
        scope.launch {
            try {
                while (dirty && !dead && binding > 0 && !hidden()) {
                    val rested = refresh?.isCompleted != false
                    if (!leading) refresh?.await()
                    if (!dirty || dead || binding <= 0) break
                    dirty = false
                    val native = handle ?: break
                    val owner = binding
                    val old = if (full) null else base
                    full = false
                    val time = SystemClock.uptimeMillis()
                    val more = when {
                        touched || time - gestureAt < GESTURE_MILLIS -> margin()
                        time - resizedAt < GESTURE_MILLIS -> minOf(STEP_ROWS, margin())
                        else -> 0
                    }
                    touched = false
                    val row = top
                    val offset = fraction
                    val counted = state?.historyGeneration
                    val first = minOf(row, maxOf(row - more, -(state?.history ?: 0)))
                    val extra = minOf(-first, row - first + (if (offset > 0f) 1 else 0) + more)
                    val shift = if (row == 0) null else topShift
                    val q = VtFrameRequest(id, owner, owner, first, shift, extra.toUInt(),
                        old?.stamp?.frameId ?: 0L, 0L, 0u)
                    try {
                        val image = withContext(Dispatchers.Default) {
                            reader.read(q, old) { native.framePart(it) }.also { native.confirm(it.stamp) }
                        }
                        if (owner != binding || dead) continue
                        leading = rested
                        paced()
                        retryMillis = 16L
                        oversized = false
                        base = image
                        val at = row + if (shift == null) 0L else shift - image.stamp.shift
                        if (!image.show(at, offset)) image.show(image.nearest(at), 0f)
                        image.placed = image.historyGeneration() == counted
                        // The viewport may have gone back meanwhile to rows that only the frame before had.
                        if ((row != top || offset != fraction) && !holds(0)) dirty = true
                        val view = controller.view
                        // What is on the screen keeps its rows until the next draw: only the new frame is set here.
                        if (rowIn(image)?.let { image.show(it, fraction) } == true) {
                            image.placed = true
                            view?.onEngineFrameInstalled(image)
                        }
                        view?.invalidate()
                    } catch (cancel: CancellationException) { throw cancel }
                    catch (failure: Exception) {
                        if (owner != binding || dead) continue
                        full = true
                        when {
                            failure is VtException.Closed || failure is KernelException.Closed -> return@launch
                            failure is VtException.Limit && more > 0 -> {
                                cramped = true
                                dirty = true
                            }
                            failure is VtException.Limit -> {
                                // Only a new viewport or screen update can make this frame fit.
                                if (!oversized) transport.frameTooLarge()
                                oversized = true
                                // Nothing would take the place of one that is kept for the time being.
                                if (images().firstOrNull()?.fits() != true) {
                                    base = null
                                    shown = null
                                    left()
                                }
                            }
                            old != null -> dirty = true
                            failure is VtException.FrameBusy || failure is VtException.Stale -> {
                                // The last change may already be behind us. Retry even for a still screen, also when
                                // the process stood still for so long that its confirmation came too late.
                                delay(retryMillis)
                                retryMillis = (retryMillis * 2).coerceAtMost(500L)
                                if (owner == binding && !dead) dirty = true
                            }
                            failure !is VtException.Bounds -> session.onEngineFailure()
                        }
                    }
                }
            } finally { fetching = false }
        }
    }

    override fun frame(binding: Long, top: Int, fraction: Float): DrawSource? {
        viewport(binding, top, fraction)
        if (this.binding != binding || dead) return null
        val images = images()
        val image = (if (images.isEmpty()) remains() else if (images[0].fits()) front(images) else null) ?: return null
        image.phase = !blink || blinkOn
        return image
    }
    private fun VtFrame.fits() = columns() == size.columns && terminalRows() == size.rows

    override fun earlierFrame(binding: Long): DrawSource? {
        if (this.binding != binding || dead) return null
        val image = images().firstOrNull()
        // Then nothing is drawn, and what was does not come back.
        if (image == null) shown = null
        image?.phase = !blink || blinkOn
        return image
    }
    override fun fit(frame: DrawSource, rows: Int) {
        val image = frame as VtFrame
        if (top == 0) return image.fit(rows, null, 0f)
        // Once the engine has the new size its rows are others than these, and what is read stays where it is drawn.
        val row = rowIn(image)
        if (row != null) image.placed = true
        image.fit(rows, row ?: image.firstRow().toLong(), if (row == null) image.fraction() else fraction)
    }

    override fun isGridDrawn() = drawn?.let { it.fits() && !it.fitted } == true

    override fun displayed(frame: DrawSource) {
        val image = frame as? VtFrame ?: return
        if (image !== base && image !== shown) return
        if (!image.fits() || !image.current()) {
            // Another one is about to come, and until then nothing reads this one out.
            shown = image
            return
        }
        val row = rowIn(image)?.let { image.firstRow() + (top - it).toInt() }
        val said = Triple(image.stamp.textVersion, row, image.rowCount())
        val same = shown != null && drawnRows == said
        shown = image
        drawnRows = said
        onHeldFrame?.invoke()
        if (!same && row != null) describe()
    }

    /** The text version, first row in the view's rows and number of rows drawn last. A frame may be drawn again. */
    private var drawnRows: Triple<Long, Int?, Int>? = null
    /** The row drawn first, in the view's rows, or none while the rows of another screen are still drawn. */
    override fun getDrawnRow(): Int = drawnRows?.second ?: TerminalEngine.NOT_DRAWN

    /** Spoken content follows the drawn frame: the first one on a binding, a text change or a scroll. */
    private fun describe() {
        val view = controller.view ?: return
        if (!view.describesContent()) return
        val owner = binding
        view.post {
            if (!dead && owner == binding && controller.view === view) view.describeContent()
        }
    }

    /** Shows [text] in place of the screen, for a terminal that never had one. */
    fun staticNotice(text: String) {
        controller.showStaticNotice(text)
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
        held = null
        cramped = false
        touched = false
        gestureAt = -GESTURE_MILLIS
    }
    fun close() {
        dead = true
        controller.observeTerminalVisibility(null)
        scope.cancel()
        base = null
        shown = null
        transport.close()
    }
    override fun getColumns() = size.columns
    override fun getRows() = size.rows
    val contentVersion: Long get() = state?.textVersion ?: 0
    override fun getScreenEpoch() = state?.screenEpoch ?: 0
    override fun getInputModeGeneration() = state?.inputGeneration ?: 0
    override fun isAlternateBufferActive() = state?.alternate == true
    override fun isMouseTrackingActive() = (state?.mouseMode?.toInt() ?: 0) != 0
    val isBracketedPasteMode: Boolean get() = bracketed
    override fun isCursorEnabled() = base?.cursorEnabled() == true
    override fun setCursorBlinkState(visible: Boolean) { blinkOn = visible }
    override fun setCursorBlinkingEnabled(enabled: Boolean) { blink = enabled }
    override fun getCursorRow() = shown?.cursorRow() ?: 0
    override fun getScreen(): Screen = screens[if (isAlternateBufferActive) 1 else 0]
    private inner class History : Screen {
        override fun getActiveTranscriptRows() = state?.history ?: 0
        override fun getActiveRows() = activeTranscriptRows + size.rows
        override fun getHistoryShift() = state?.shift ?: 0
        override fun getHistoryGeneration() = state?.historyGeneration ?: 0
    }
    override fun visibleText(firstRow: Int): String {
        val image = drawn?.takeIf { firstRow != TerminalEngine.NOT_DRAWN && drawnRow == firstRow } ?: return ""
        return (image.firstRow() until image.firstRow() + image.rowCount())
            .joinToString("\n") { image.line(it).text() }
    }
    fun cursor() = controller.cursorStyle.coerceIn(0,2).toUByte()
    private fun change(kind: ScreenCommand, mutation: VtMutation) {
        transport.control(kind) { it.control(mutation) }
    }
    fun setCursorStyle() = change(ScreenCommand.CURSOR, VtMutation.CursorStyle(cursor()))
    fun resetPalette() = change(ScreenCommand.PALETTE, VtMutation.Palette(TerminalPalette.snapshot()))
    private var resizeSequence = 0L
    override fun getResizeSequence() = resizeSequence
    fun resize(columns: Int, rows: Int, cellWidth: Int, cellHeight: Int) {
        size = VtSize(columns, rows, cellWidth, cellHeight)
        resizedAt = SystemClock.uptimeMillis()
        cramped = false
        val next = VtMutation.Resize(size)
        val owner = binding
        val request = ++resizeSequence
        val viewAtStart = controller.view?.takeIf {
            it.mEmulator === this && it.bindingGeneration == owner
        }
        val actionSerial = viewAtStart?.viewportActionSerial ?: -1L
        val searchActive = search != null
        tell()
        transport.control(ScreenCommand.RESIZE) { native ->
            native.control(next)
            if (owner <= 0L || !searchActive) return@control
            val applied = native.gridAnchor()?.basis ?: return@control
            withContext(Dispatchers.Main) {
                if (dead || owner != binding || request != resizeSequence) return@withContext
                val view = controller.view?.takeIf {
                    it.mEmulator === this@KernelScreen && it.bindingGeneration == owner
                } ?: return@withContext
                view.onEngineResizeApplied(request, actionSerial, applied.historyGeneration)
            }
        }
    }

    /** Where the view reads the history, or null while it follows output, and what the engine was told of that. */
    private var read: VtPlace? = null
    private var told: VtPlace? = null
    /** A place the engine keeps, and where that was in the grid that the view went to last. */
    private var kept: Pair<VtPlace, VtPlace>? = null
    private var resting = false
    override fun readFrom(row: Int) = note(row)
    override fun follow() = note(null)

    private fun note(row: Int?) {
        val now = state?.takeUnless { it.alternate } ?: return
        fun place(row: Int) = VtPlace(now.historyGeneration, row + now.shift)
        val place = row?.let(::place)
        if (place == read) return
        read = place
        if (place == null) {
            kept = null
            return tell()
        }
        if (told?.historyGeneration == place.historyGeneration) {
            // A finger that goes on is told of once it rests. Until then the engine has a place nearby.
            if (resting) return
            resting = true
            scope.launch {
                do {
                    val last = read
                    delay(REST_MILLIS)
                } while (read != last)
                resting = false
                tell()
            }
        } else if (place == now.reading?.let { place(it.row) }) told = place
        else tell()
    }

    private fun tell() {
        val place = read
        if (place == told) return
        told = place
        transport.control(ScreenCommand.READ) { it.readFrom(place) }
    }

    override fun rowNow(generation: Long, position: Double): Double {
        val now = state
        val reading = now?.reading
        val before = kept?.takeIf { it.first == reading?.place }?.second
        kept = null
        if (reading == null) return Double.NaN
        // The view may have moved since, while the engine was not told or could not take it.
        val since = listOf(reading.place, before).firstOrNull { it?.historyGeneration == generation }
        kept = reading.place to VtPlace(now.historyGeneration, reading.row + now.shift)
        return reading.row + (position - (since?.position?.toDouble() ?: floor(position)))
    }

    /**
     * A selection this screen holds in the engine, as the newest accepted result reported it: [afterFrame] is the
     * last frame issued before that state, [press] the press that created it.
     */
    class Held(val binding: Long, val id: Long, val revision: Long, val kind: VtSelectionKind, val afterFrame: Long,
               val press: Long)
    var held: Held? = null
        private set
    /** Called after each drawn frame. */
    var onHeldFrame: (() -> Unit)? = null
    /** The frame last drawn, whose own rows and columns name gesture cells. None while it is of a screen that was left. */
    val drawn: VtFrame? get() = shown?.takeIf { it.binding() == binding && it.current() }
    private var serial = 0uL
    /** The last gesture serial allocated; any press, drag or clear advances it. */
    val gestures get() = serial
    /** Presses issued so far: a selection from an earlier press may no longer be acted on. */
    var presses = 0L
        private set
    /** The newest press still able to replace the held selection, with its binding; zero when none. */
    private var pending = 0uL
    private var pendingBinding = 0L

    /** The drawn frame carries [held]'s selection, in any revision. */
    fun drawnRecord(held: Held): VtFrame? = drawn?.takeIf { held.binding == binding && it.selectionId() == held.id }

    /** The held selection is gone: replaced, cleared, or no longer carried by a frame issued after its last change. */
    fun lost(selection: Held): Boolean {
        val frame = drawn
        return lostAt(held, selection, binding, frame?.stamp?.frameId, frame?.selectionId() ?: 0L,
            frame?.selectionRevision() ?: 0L)
    }

    companion object {
        /** A press names a cell of a frame only up to this many rows. */
        private const val MAX_ROWS = 1024
        private const val MAX_CELLS = 1_048_576
        /** Longer than a finger that goes on scrolling rests between two moves. */
        private const val GESTURE_MILLIS = 500L
        private val MOUSE_MODES = setOf(9, 1000, 1002, 1003)
        /** More than the height of a view changes by from one refresh to the next while it is animated. */
        private const val STEP_ROWS = 8
        private const val REST_MILLIS = 100L

        /** A found row on the projected screen: [row] is meaningful only when [placement] is [Search.PLACE]. */
        internal class Placed(val placement: Int, val row: Int = 0)

        /**
         * Where [row], found under [found] at text version [version], is on the projected screen [now] at
         * [nowVersion] with [history] rows of history above [rows]. A result ahead of the projection waits for it;
         * one from another screen or generation, or scrolled out since, is never placed.
         */
        internal fun place(found: VtBasis, version: Long, row: Int, now: VtBasis, nowVersion: Long, history: Int,
                           rows: Int): Placed {
            if (version > nowVersion) return Placed(Search.WAIT)
            if (!sameScreen(found, now)) return Placed(Search.GONE)
            val at = row + found.shift - now.shift
            return if (at >= -history && at < rows) Placed(Search.PLACE, at.toInt()) else Placed(Search.GONE)
        }

        private fun sameScreen(a: VtBasis, b: VtBasis) =
            a.alternate == b.alternate && a.screenEpoch == b.screenEpoch && a.historyGeneration == b.historyGeneration

        private val special = setOf("DPAD_CENTER","DPAD_UP","DPAD_DOWN","DPAD_LEFT","DPAD_RIGHT","MOVE_HOME","MOVE_END",
            "PAGE_UP","PAGE_DOWN","ESCAPE","INSERT","FORWARD_DEL","DEL","TAB","ENTER","SYSRQ","BREAK","NUM_LOCK") +
            (1..12).map { "F$it" }

        /**
         * Whether [selection] is gone, given the newest known state [current] and a drawn frame [frameId] carrying
         * the record ([recordId], [recordRevision]). A frame may show a newer revision before the drag that made it
         * reports back; frames issued before the last change may still show an older one.
         */
        internal fun lostAt(current: Held?, selection: Held, binding: Long, frameId: Long?, recordId: Long,
                            recordRevision: Long): Boolean {
            if (selection.binding != binding || current == null || current.id != selection.id) return true
            if (frameId == null) return false
            if (recordId == current.id && recordRevision >= current.revision) return false
            return frameId > current.afterFrame
        }

        /**
         * The revision to copy a plain range at: the drawn one, unless it is known to be behind the newest state,
         * or [selection] came from an earlier press than the last one issued ([presses]).
         */
        internal fun rangeRevision(current: Held?, selection: Held, presses: Long, recordId: Long,
                                   recordRevision: Long): Long? = recordRevision.takeIf {
            current != null && current.id == selection.id && selection.press == presses &&
                recordId == selection.id && recordRevision >= current.revision
        }

        /** The revision to recognize a hit again at: only the one [selection] showed, still drawn and current. */
        internal fun hitRevision(current: Held?, selection: Held, presses: Long, recordId: Long,
                                 recordRevision: Long): Long? = recordRevision.takeIf {
            current != null && current.id == selection.id && selection.press == presses &&
                recordId == selection.id && recordRevision == selection.revision && current.revision == selection.revision
        }
    }

    /** Projection basis for outside evidence, from the same state its rows are computed with. */
    fun projectionBasis(): VtBasis? = state?.let { VtBasis(it.alternate, it.screenEpoch, it.historyGeneration, it.shift) }

    private fun evidence(e: SelectionEvidence) = VtEvidence(e.directories, e.paneLines, e.basis)

    /** A cell of [frame] as it is drawn: the rows around it have not been seen. */
    private fun cell(frame: VtFrame, row: Int, col: Int) =
        VtFrameCell(binding, frame.stamp.frameId, row, col, frame.firstRow(), frame.rowCount())

    /**
     * Long press ([hold]) or tap on a cell of [drawn], in that frame's rows. False if nothing is drawn yet. Only the
     * newest press reports to [done]; an older one is already replaced and only brings a frame.
     */
    fun press(row: Int, col: Int, hold: Boolean, caps: SelectionCaps, evidence: SelectionEvidence,
              done: (VtPress?) -> Unit): Boolean {
        val frame = drawn ?: return false
        val native = handle ?: return false
        if (dead) return false
        val owner = binding
        val gesture = ++serial
        val press = ++presses
        pending = gesture
        pendingBinding = owner
        val at = cell(frame, row, col)
        val sent = evidence(evidence)
        scope.launch {
            val result = runCatching { native.press(gesture, at, hold, caps, sent) }.getOrNull()
            if (pending == gesture) pending = 0uL
            if (dead || owner != binding) return@launch
            val newest = gesture == serial
            if (newest) {
                held = (result as? VtPress.Selected)?.held?.let {
                    Held(owner, it.id, it.revision, it.kind, it.afterFrame, press)
                }
            }
            request()
            if (newest) done(result)
        }
        return true
    }

    /** Move a handle of the held selection to a cell of [drawn]. */
    fun drag(startHandle: Boolean, row: Int, col: Int) {
        val current = held ?: return
        val frame = drawn ?: return
        val native = handle ?: return
        if (dead || current.binding != binding) return
        val gesture = ++serial
        pending = 0uL
        val at = cell(frame, row, col)
        scope.launch {
            val result = runCatching { native.drag(gesture, current.id, startHandle, at) }.getOrNull()
            if (dead || current.binding != binding) return@launch
            // Drags overlap while a handle moves: the newest revision returned is the one frames will carry.
            val moved = (result as? VtDrag.Held)?.held
            val now = held
            if (moved != null && now != null && now.id == moved.id && moved.revision > now.revision) {
                held = Held(current.binding, moved.id, moved.revision, moved.kind, moved.afterFrame, now.press)
            }
            request()
        }
    }

    /** Clear with a new serial, whatever is selected. */
    fun clearSelection() {
        val native = handle ?: return
        if (dead || binding <= 0) return
        val owner = binding
        val gesture = ++serial
        pending = 0uL
        held = null
        scope.launch {
            runCatching { native.clearSelection(owner, gesture) }
            if (!dead && owner == binding) request()
        }
    }

    /**
     * Clear [selection] if it is still the held one. A newer press in flight on this binding replaces it anyway, and
     * clearing now would overtake that press.
     */
    fun release(selection: Held) {
        if (selection.binding != binding || held?.id != selection.id) return
        if (pending != 0uL && pendingBinding == binding) return
        clearSelection()
    }

    /**
     * Copy the plain range held under [selection]'s id at the revision drawn. False when it cannot be sent: not
     * drawn, known to be behind, or from an earlier press. [done] gets the result and whether no other gesture,
     * press or binding came in between.
     */
    fun copyRange(selection: Held, done: (VtCopy?, Boolean) -> Unit): Boolean {
        val frame = drawn ?: return false
        val revision = rangeRevision(held, selection, presses, frame.selectionId(), frame.selectionRevision())
        return send(selection, revision, done) { native, owner, r -> native.selectionText(owner, selection.id, r) }
    }

    /** Recognize the hit [selection] showed again, at exactly that revision, before copying or acting on it. */
    fun actOn(selection: Held, caps: SelectionCaps, evidence: SelectionEvidence, done: (VtAct?, Boolean) -> Unit): Boolean {
        val frame = drawn ?: return false
        val revision = hitRevision(held, selection, presses, frame.selectionId(), frame.selectionRevision())
        val sent = evidence(evidence)
        return send(selection, revision, done) { native, owner, r -> native.act(owner, selection.id, r, caps, sent) }
    }

    private fun <T> send(selection: Held, revision: Long?, done: (T?, Boolean) -> Unit,
                         call: suspend (TerminalHandle, Long, Long) -> T): Boolean {
        val native = handle ?: return false
        if (revision == null || dead || selection.binding != binding) return false
        val owner = binding
        val started = serial
        val press = presses
        scope.launch {
            val result = runCatching { call(native, owner, revision) }.getOrNull()
            if (!dead) done(result, owner == binding && serial == started && presses == press)
        }
        return true
    }

    /** The cursor row and its basis, sampled together by the engine. */
    fun gridAnchor(done: (VtGridAnchor?) -> Unit) {
        scope.launch {
            val native = handle
            val anchor = if (native == null || dead) null else runCatching { native.gridAnchor() }.getOrNull()
            if (!dead) done(anchor)
        }
    }

    private var queryId = 0L
    private var search: Results? = null
    internal val searchViewRevision: Long get() = search?.viewRevision ?: 0L

    /**
     * One query. A pass runs to completion in the background, one kernel turn per page, so output interleaves and
     * no current frame is needed. The view keeps the last completed pass until the next one completes; a pass runs
     * again only for changes reported after the text version the last one covered.
     */
    private inner class Results(val query: String) : Search {
        private val serial = ++queryId
        private val grid = getScreen()
        /** The last completed pass, or a step on it. */
        private var result: VtFindResult? = null
        /** The text version the last completed pass covered. */
        private var scanned = Long.MIN_VALUE
        /** The newest text version the engine reported may have moved matches. */
        var changed = Long.MIN_VALUE
        /** A completed pass or a stop the view has not picked up. */
        var fresh = false
        /** Too large to search, or the terminal is gone: nothing runs again for this query. */
        private var stopped = false
        private var running = false
        /** Steps asked for and not yet sent, forward positive: they go before the next pass. */
        private var steps = 0
        val viewRevision: Long get() = result?.viewRevision ?: 0L
        val due get() = !stopped && result != null && changed > scanned

        override fun screen() = result?.let { screens[if (it.basis.alternate) 1 else 0] } ?: grid
        override fun shift() = result?.basis?.shift ?: grid.historyShift
        override fun generation() = result?.basis?.historyGeneration ?: grid.historyGeneration
        override fun count() = if (stopped) 0 else result?.count?.toInt() ?: 0
        override fun focus() = if (stopped) -1 else result?.focused?.toInt() ?: -1
        /** Delivered once a pass found on the projected screen completes; a stale screen waits for the next pass. */
        override fun complete() = stopped || result?.let { onScreen(it.basis) } == true
        /** The focused match as found, bound to this binding; only the focused one is known. */
        override fun target(match: Int): Any? {
            val found = result?.takeUnless { stopped || match != focus() } ?: return null
            return found.target?.let { Target(binding, found.basis, found.textVersion, it.row) }
        }
        override fun placement(target: Any?) = placed(target).placement
        override fun row(target: Any?) = placed(target).row
        private fun onScreen(basis: VtBasis) = state?.let {
            basis.alternate == it.alternate && basis.screenEpoch == it.screenEpoch &&
                basis.historyGeneration == it.historyGeneration
        } == true
        override fun step(forward: Boolean): Int {
            if (!complete() || stopped) return -1
            steps += if (forward) 1 else -1
            pump()
            return -1
        }

        /** Starts what is due, one operation at a time: the steps asked for so far, then a pass. */
        fun pump() {
            if (running || stopped || dead || binding <= 0) return
            val native = handle ?: return
            // Steps move the delivered focus; once that is off the projected screen they have nothing to move.
            if (!complete()) steps = 0
            val moves = steps
            if (moves == 0 && result != null && changed <= scanned) return
            steps = 0
            val owner = binding
            running = true
            scope.launch {
                var value: VtFindResult? = null
                var failure: Exception? = null
                try {
                    if (moves != 0) repeat(kotlin.math.abs(moves)) {
                        if (search === this@Results && binding == owner && !dead)
                            value = native.search(owner, serial, VtFind.Step(moves > 0))
                    } else {
                        var action: VtFind = VtFind.Start(query)
                        while (search === this@Results && binding == owner && !dead) {
                            val page = native.search(owner, serial, action)
                            value = page
                            if (page.complete) break
                            action = VtFind.Continue
                        }
                    }
                } catch (cancel: CancellationException) { throw cancel }
                catch (e: Exception) { failure = e }
                running = false
                if (search !== this@Results || binding != owner || dead) return@launch
                val view = controller.view?.takeIf {
                    it.mEmulator === this@KernelScreen && it.bindingGeneration == owner
                }
                val found = value
                when {
                    // No confirmed frame yet, or a screen change dropped the pages: a pass that is due starts over.
                    failure is VtException.Stale -> steps = 0
                    failure != null -> stop(native, owner, failure)
                    found == null || !found.complete -> return@launch
                    moves != 0 -> {
                        result = found
                        view?.onSearchStep(this@Results)
                        if (search !== this@Results || binding != owner || dead) return@launch
                        request()
                    }
                    else -> {
                        // Steps asked for on another screen do not carry over to this one.
                        if (result?.basis?.let { sameScreen(it, found.basis) } == false) steps = 0
                        result = found
                        scanned = found.textVersion
                        fresh = true
                        if (view?.onSearchResult(this@Results) == true) fresh = false
                        if (search !== this@Results || binding != owner || dead) return@launch
                        request()
                    }
                }
                if (failure == null && steps != 0) pump() else view?.onSearchUpdated()
            }
        }

        private fun stop(native: TerminalHandle, owner: Long, failure: Exception) {
            stopped = true
            fresh = true
            result = null
            steps = 0
            if (failure is VtException.Closed) return
            // Clear what an earlier query left highlighted; this one runs again only once the query changes.
            val clear = ++queryId
            scope.launch {
                if (runCatching { native.search(owner, clear, VtFind.Clear) }.isSuccess && owner == binding && !dead)
                    request()
            }
        }
    }
    /** A search target as found: where it is now depends on the projection and binding at that time. */
    private data class Target(val binding: Long, val basis: VtBasis, val version: Long, val row: Int)

    private fun placed(target: Any?): Placed {
        val aim = target as? Target ?: return Placed(Search.GONE)
        if (dead || aim.binding != binding) return Placed(Search.GONE)
        val now = state ?: return Placed(Search.WAIT)
        return place(aim.basis, aim.version, aim.row,
            VtBasis(now.alternate, now.screenEpoch, now.historyGeneration, now.shift), now.textVersion, now.history, rows)
    }

    override fun needsSearchRefresh() = search.let { it == null || !it.complete() || it.fresh || it.due }
    override fun search(query: String): Search {
        val active = search?.takeIf { it.query == query } ?: Results(query).also { search = it }
        if (active.complete()) active.fresh = false
        active.pump()
        return active
    }
    override fun clearSearch() {
        search = null
        val native = handle ?: return
        val owner = binding
        if (dead || owner <= 0) return
        val serial = ++queryId
        scope.launch {
            if (runCatching { native.search(owner,serial,VtFind.Clear) }.isSuccess) request()
        }
    }

    override fun route(mode: Int, selecting: Boolean, running: Boolean): Int {
        if (selecting) return MokeScroll.ACTION_LOCAL
        return when (routes.getOrNull(mode)) {
            VtScrollRoute.LOCAL -> MokeScroll.ACTION_LOCAL
            VtScrollRoute.ARROWS -> if (running) MokeScroll.ACTION_ARROWS else MokeScroll.ACTION_NONE
            VtScrollRoute.WHEEL -> if (running) MokeScroll.ACTION_WHEEL else MokeScroll.ACTION_NONE
            else -> MokeScroll.ACTION_NONE
        }
    }
    override fun sendScrollIntent(arrows: Boolean, units: Int, x: Int, y: Int, gesture: Long) {
        if (gesture == 0L) return
        if (scroll != gesture) { scroll = gesture; token++; publishContext() }
        val intent = if (arrows) VtInput.Physical(if (units < 0) "DPAD_UP" else "DPAD_DOWN", 0u)
            else VtInput.Mouse(if (units < 0) 64u else 65u,x,y,true)
        transport.send(intent,kotlin.math.abs(units),token,inputModeGeneration)
    }
    override fun cancelScroll(gesture: Long) {
        if (gesture != 0L && scroll == gesture) { scroll = 0L; token++; publishContext() }
    }
    override fun sendKeyIntent(keyCode: Int, modifiers: Int): Boolean {
        val key = KeyEvent.keyCodeToString(keyCode).removePrefix("KEYCODE_")
        if (key !in special && !key.startsWith("NUMPAD_") &&
            !(key == "SPACE" && modifiers and TerminalEngine.KEYMOD_CTRL != 0)) return false
        transport.send(VtInput.Physical(key,(modifiers ushr 28).toUByte()))
        return true
    }
    fun sendCharacter(codePoint: Int, physical: Boolean, controlDown: Boolean, altDown: Boolean) {
        val mask = (if (controlDown) 4 else 0) or (if (altDown) 8 else 0)
        transport.send(VtInput.Character(codePoint.toUInt(),physical,mask.toUByte()))
    }
    override fun sendMouseEvent(button: Int, x: Int, y: Int, pressed: Boolean) =
        transport.send(VtInput.Mouse(button.toUByte(),x,y,pressed))
    fun paste(text: String) = transport.send(VtInput.Paste(text))
}
