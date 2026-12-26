package com.briqt.moke.terminal

import com.briqt.moke.core.uniffi.VtFrameRequest
import com.briqt.moke.core.uniffi.VtFrameStamp
import com.briqt.moke.core.uniffi.glyphRanges
import com.termux.view.DrawSource

private const val MAX_PART = 8 shl 20
private const val MAX_WINDOW = 64 shl 20
internal const val CLUSTER_BYTES = 17
internal const val BORROW_MASK = 3
internal const val SYMBOL_FLAG = 4
internal const val FLAG_START = 8
/** The terminal's own text follows the row, which is drawn with other cells. */
private const val SHADOWED = 4
internal const val RUN_BYTES = 38
internal const val ROW_HEADER = 21
/** Header bytes before the rows, excluding the session ID text. */
internal const val FRAME_HEADER = 1240
/** Bytes of the selection record that ends the header. */
internal const val SELECTION_RECORD = 33

internal fun ByteArray.u8(i: Int) = this[i].toInt() and 255
internal fun ByteArray.u16(i: Int) = u8(i) or (u8(i + 1) shl 8)
internal fun ByteArray.i32(i: Int) = u16(i) or (u16(i + 2) shl 16)

/** Every retained row owns exactly its payload, including the row-local link table.
 * A single surviving row must never keep an old frame or a whole part alive.
 * [own] is the terminal's own text as UTF-16, for a row drawn with cells the terminal does not have. */
internal class VtLine(val bytes: ByteArray, val overlays: ByteArray?, val hasGraphics: Boolean, val hasFocus: Boolean = false,
    private val own: ByteArray? = null) {
    val size: Int get() = bytes.size + (own?.size ?: 0)
    val units = bytes.i32(1)
    /** What the terminal holds here, never what is only drawn. */
    fun text(): String = (if (own != null) String(own, Charsets.UTF_16LE)
        else String(bytes, ROW_HEADER, units * 2, Charsets.UTF_16LE)).trimEnd()
    val clusters = ROW_HEADER + 2 * units
    val runs = clusters + CLUSTER_BYTES * bytes.i32(5)
    val padded = bytes.u8(0) and 2 != 0

    fun end(cluster: Int): Int = if (padded && cluster + CLUSTER_BYTES == runs) units + 1 else bytes.i32(cluster + 8)
}

internal class VtFrame(
    val stamp: VtFrameStamp, val sequence: Long, val paletteVersion: Long,
    private val input: Long, val encoding: Long, private val history: Int,
    private val cy: Int, private val cx: Int, val shape: Int, val flags: Int, val colors: IntArray,
    private val selection: Selection,
    private val scratch: VtRowCursor,
) : DrawSource {
    /** The engine-held selection this frame shows, with inclusive cells; all zero when none. */
    class Selection(val id: Long, val revision: Long, val kind: Int, val cells: IntArray)
    override fun selectionId() = selection.id
    override fun selectionRevision() = selection.revision
    override fun selectionKind() = selection.kind
    override fun selectionStartRow() = selection.cells[0]
    override fun selectionStartColumn() = selection.cells[1]
    override fun selectionEndRow() = selection.cells[2]
    override fun selectionEndColumn() = selection.cells[3]
    /** The rows held, from the stamp's first one on. Only some of them may be drawn. */
    val lines = ArrayList<VtLine>(stamp.rowCount)
    fun line(row: Int) = lines[row - stamp.firstRow]
    private var viewRow = stamp.firstRow
    private var viewFraction = 0f
    private var viewRows = stamp.terminalRows
    /**
     * The rows it is set to are known to be the ones that are read. They are not if it came with another count of the
     * rows than it was asked for with, until the screen has that count too and it turns out to hold them.
     */
    var placed = false

    /** Whether all of a screen from [row] on, scrolled by [fraction] of a row, is held. */
    fun holds(row: Long, fraction: Float) = row >= stamp.firstRow &&
        row + stamp.terminalRows + (if (fraction > 0f) 1 else 0) <= stamp.firstRow.toLong() + stamp.rowCount

    /** Draws a screen from [row] on, scrolled by [fraction] of a row. False if some of it is not held. */
    fun show(row: Long, fraction: Float): Boolean {
        if (!holds(row, fraction)) return false
        viewRow = row.toInt()
        viewFraction = fraction
        viewRows = stamp.terminalRows + if (fraction > 0f) 1 else 0
        return true
    }

    /**
     * Draws a screen of [rows] rows instead of its own number, while there is no frame of that size: from [reading]
     * on, or the end of the output if that is null. If those rows are not held it starts where it did, and what is
     * missing at the end stays empty. The end of the output is where a terminal has it that changes its height: empty
     * rows below the cursor go first, unless one ends what a program drew there. Only a screen with the cursor on its
     * last row takes some back from the history at once. The other screen has no history, and a program lays out all of
     * its rows, empty or not.
     */
    fun fit(rows: Int, reading: Long?, fraction: Float) {
        val end = stamp.firstRow + stamp.rowCount
        if (alternate()) {
            viewRow = maxOf(end - rows, 0)
            viewFraction = 0f
        } else if (reading == null && end == stamp.terminalRows) {
            val used = primaryUsedRows()
            viewRow = when {
                rows <= end -> maxOf(used - rows, 0)
                cy == end - 1 -> maxOf(end - rows, stamp.firstRow)
                else -> 0
            }
            viewFraction = 0f
        } else if (reading != null && reading in stamp.firstRow until end) {
            viewRow = reading.toInt()
            viewFraction = fraction
        }
        viewRows = minOf(rows + if (viewFraction > 0f) 1 else 0, end - viewRow)
    }

    private fun primaryUsedRows(): Int {
        val end = stamp.firstRow + stamp.rowCount
        if (alternate() || end != stamp.terminalRows) return 0
        val last = (end - 1 downTo 0).firstOrNull { line(it).text().isNotEmpty() } ?: 0
        return if (last > cy && flags and 32 == 0) minOf(last + 2, end) else maxOf(cy, last) + 1
    }

    override fun usedRows(): Int {
        val used = primaryUsedRows()
        return if (used > 0) (used - viewRow).coerceIn(0, viewRows) else 0
    }
    /** It was set to another number of rows. */
    val fitted get() = viewRows != stamp.terminalRows + if (viewFraction > 0f) 1 else 0

    /** The row closest to [row] that a screen of held rows can start with. */
    fun nearest(row: Long): Long {
        val last = stamp.firstRow + stamp.rowCount - stamp.terminalRows
        return row.coerceIn(stamp.firstRow.toLong(), last.toLong())
    }
    override fun searchFocusRow() =
        (firstRow() until firstRow() + rowCount()).firstOrNull { line(it).hasFocus } ?: Int.MIN_VALUE
    var phase = true
    override fun binding() = stamp.binding
    override fun textVersion() = stamp.textVersion
    override fun screenEpoch() = stamp.screenEpoch
    override fun inputGeneration() = input
    override fun alternate() = stamp.alternate
    override fun historyDepth() = history
    override fun historyShift() = stamp.shift
    override fun historyGeneration() = stamp.historyGeneration
    override fun columns() = stamp.columns
    override fun terminalRows() = stamp.terminalRows
    override fun firstRow() = viewRow
    override fun rowCount() = viewRows
    override fun fraction() = viewFraction
    override fun reverse() = flags and 4 != 0
    override fun palette(index: Int) = colors[index]
    override fun cursorEnabled() = flags and 1 != 0
    override fun cursorShape() = shape
    override fun cursorRow() = cy
    override fun cursorColumn() = cx
    override fun cursorVisible() = cursorEnabled() && phase
    fun cursorAt(row: Int) = if (cursorEnabled() && row == cy) cx else -1
    override fun row(externalRow: Int): DrawSource.Row =
        scratch.bind(line(externalRow), cursorAt(externalRow), cursorShape() == DrawSource.BLOCK)
    override fun close() = scratch.release()

    fun accepts(old: VtFrame): Boolean =
        stamp.frameId > old.stamp.frameId && stamp.sessionId == old.stamp.sessionId &&
            binding() == old.binding() && stamp.windowId == old.stamp.windowId &&
            alternate() == old.alternate() && screenEpoch() == old.screenEpoch() &&
            stamp.layoutEpoch == old.stamp.layoutEpoch && historyGeneration() == old.historyGeneration() &&
            historyShift() >= old.historyShift() && columns() == old.columns() && terminalRows() == old.terminalRows() &&
            paletteVersion == old.paletteVersion && reverse() == old.reverse() && colors.contentEquals(old.colors)

    fun reuse(old: VtFrame, source: Int): VtLine {
        require(source in old.lines.indices)
        // Subtract nonnegative shifts first. Only small viewport coordinates are added.
        val y = stamp.firstRow + lines.size
        val oldY = old.stamp.firstRow + source
        require(historyShift() - old.historyShift() == (oldY - y).toLong())
        val cursor = cursorAt(y)
        require(cursor == old.cursorAt(oldY) && (cursor < 0 || shape == old.shape))
        return old.lines[source]
    }
}

/** Bounds checks precede all length arithmetic and allocations driven by wire data. */
internal class VtFrameReader {
    private val scratch = VtRowCursor()
    private val ranges = glyphRanges().toIntArray()

    private fun isGraphic(cp: Int): Boolean {
        if (cp < ranges[0]) return false
        var i = 0
        while (i < ranges.size && cp >= ranges[i]) {
            if (cp <= ranges[i + 1]) return true
            i += 2
        }
        return false
    }

    private var boundaries = BooleanArray(0)
    private var ends = IntArray(0)
    private lateinit var data: ByteArray
    private var offset = 0
    private var limit = 0

    private fun take(n: Int): Int {
        require(n >= 0 && n <= limit - offset)
        offset += n
        return offset - n
    }
    private fun byte() = data.u8(take(1))
    private fun int() = data.i32(take(4))
    private fun id(): Long {
        val low = int().toUInt().toLong()
        val high = int()
        require(high >= 0)
        return (high.toLong() shl 32) or low
    }
    private fun header(request: VtFrameRequest): VtFrame {
        val length = int()
        require(length in 1..4096)
        val start = take(length)
        val session = data.decodeToString(start, offset, throwOnInvalidSequence = true)
        val binding = id()
        val frame = id()
        val alt = byte()
        require(session == request.sessionId && binding == request.binding && binding > 0 && frame > 0 && alt <= 1)
        val stamp = VtFrameStamp(session, binding, frame, alt != 0, id(), id(), id(), id(), id(), id(), id(),
            int(), int(), int(), int())
        val sequence = id()
        val palette = id()
        val input = id()
        val encoding = id()
        val history = int()
        val y = int()
        val x = int()
        val shape = byte()
        val flags = byte()
        val colors = IntArray(259) { int() }
        val selection = VtFrame.Selection(id(), id(), byte(), IntArray(4) { int() })
        // The rows asked for by an earlier count of the history may have moved up since.
        val moved = request.shift?.let { maxOf(stamp.shift - it, 0L) } ?: 0L
        require(stamp.windowId == request.windowId &&
            stamp.firstRow.toLong() == maxOf(request.firstRow - moved, -history.toLong()) &&
            stamp.columns in 2..65535 &&
            stamp.terminalRows in 2..50000 && history in 0..(50000 - stamp.terminalRows) &&
            (!stamp.alternate || history == 0) && stamp.firstRow in -history..0 &&
            request.extraRows <= (-stamp.firstRow).toUInt() &&
            stamp.rowCount == stamp.terminalRows + request.extraRows.toInt() &&
            stamp.columns.toLong() * stamp.rowCount <= 1_048_576 &&
            y in 0 until stamp.terminalRows && x in 0 until stamp.columns && shape <= 2 && flags and 0xd0 == 16)
        val cells = selection.cells
        val rows = -history until stamp.terminalRows
        val columns = 0 until stamp.columns
        require(if (selection.id == 0L) {
            selection.revision == 0L && selection.kind == 0 && cells.all { it == 0 }
        } else {
            selection.revision > 0 && selection.kind in 1..3 && cells[0] in rows && cells[2] in rows &&
                cells[1] in columns && cells[3] in columns &&
                (cells[0] < cells[2] || (cells[0] == cells[2] && cells[1] <= cells[3]))
        })
        return VtFrame(stamp, sequence, palette, input, encoding, history, y, x, shape, flags, colors, selection, scratch)
    }

    inline fun read(request: VtFrameRequest, base: VtFrame?, fetch: (VtFrameRequest) -> ByteArray): VtFrame {
        try {
            return assemble(request, base, fetch)
        } finally {
            data = EMPTY
        }
    }

    private inline fun assemble(request: VtFrameRequest, base: VtFrame?, fetch: (VtFrameRequest) -> ByteArray): VtFrame {
        require(request.part == 0u && request.pendingId == 0L)
        var image: VtFrame? = null
        var parts = 1
        var part = 0
        var total = 0L
        var headerEnd = 0
        var firstPart = EMPTY
        var delta = false
        while (part < parts) {
            data = fetch(if (part == 0) request else request.copy(part = part.toUInt(), pendingId = checkNotNull(image).stamp.frameId))
            offset = 0
            limit = data.size
            require(limit <= MAX_PART && int() == 0x31465456 && int() == limit && int() == part)
            val count = int()
            val first = int()
            val n = int()
            if (part == 0) {
                firstPart = data
                val baseId = id()
                image = header(request)
                require(count in 1..image.stamp.rowCount && (base == null || image.stamp.frameId > base.stamp.frameId))
                parts = count
                headerEnd = offset
                delta = baseId != 0L
                if (delta) require(base != null && request.baseId == baseId && base.stamp.frameId == baseId && image.accepts(base))
            } else {
                require(count == parts && limit >= headerEnd)
                // Compare the base ID, stamp, all revisions, cursor and palette byte-for-byte.
                for (i in offset until headerEnd) require(data[i] == firstPart[i])
                offset = headerEnd
            }
            val f = checkNotNull(image)
            require(first == f.lines.size && n in 1..256 && n * f.columns() <= 65536 && first + n <= f.stamp.rowCount)
            total += headerEnd
            repeat(n) {
                val size = int()
                val line = if (size == 0) {
                    require(delta && base != null)
                    f.reuse(base, int())
                } else {
                    require(size in ROW_HEADER..(limit - offset) && total + size + 4 <= MAX_WINDOW)
                    row(size, f.columns(), f.cursorAt(f.stamp.firstRow + f.lines.size))
                }
                total += line.size + 4
                require(total <= MAX_WINDOW)
                f.lines.add(line)
            }
            require(offset == limit)
            part++
        }
        return checkNotNull(image).also { require(it.lines.size == it.stamp.rowCount) }
    }

    private fun row(size: Int, cols: Int, cursor: Int): VtLine {
        val begin = offset
        limit = begin + size
        val flags = byte()
        val units = int()
        val clusters = int()
        val runs = int()
        val overlays = int()
        val links = int()
        require(flags < 2 * SHADOWED && units in 0..(size / 2) && clusters in 1..cols && runs in 1..clusters &&
            overlays in 0..cols * 4 && links in 0..cols)
        val text = take(units * 2)
        if (boundaries.size <= cols) boundaries = BooleanArray(cols + 1)
        var x = 0
        var pos = 0
        val clusterStart = offset
        var adjacentBlank = false
        var oddIndicator = false
        var pendingFlag = false
        var hasFlags = false
        var graphics = false
        repeat(clusters) {
            require(int() == x)
            val start = int()
            val end = int()
            val width = byte()
            val attributes = byte()
            val borrow = attributes and BORROW_MASK
            val symbol = attributes and SYMBOL_FLAG != 0
            val kind = byte()
            val a = byte()
            val b = byte()
            val pad = flags and 2 != 0 && x == cols - 1
            require(start == pos && end in start..units && (start == end) == pad &&
                width in 1..2 && x + width <= cols && (attributes < 8 || attributes == (SYMBOL_FLAG or FLAG_START)) &&
                (!symbol || (width == 1 && kind == 0 && !pad && data.u16(text + 2 * start) >= 128)) &&
                (borrow == 0 || (symbol && x + 1 < cols)))
            if (adjacentBlank) require(width == 1 && (pad || (end == start + 1 && data.u16(text + start * 2) == 32)))
            adjacentBlank = borrow != 0
            var scalars = 0
            var cp = -1
            while (pos < end) {
                val c = data.u16(text + 2 * pos++)
                if (c in 0xd800..0xdfff) {
                    require(c < 0xdc00 && pos < end)
                    val low = data.u16(text + 2 * pos++)
                    require(low in 0xdc00..0xdfff)
                    cp = Character.toCodePoint(c.toChar(), low.toChar())
                } else cp = c
                scalars++
            }
            require(!symbol || scalars == 1)
            val custom = scalars == 1 && isGraphic(cp)
            require(a == 0 && b == 0 && kind == (if (custom) DrawSource.GLYPH else DrawSource.TEXT))
            graphics = graphics || custom
            val indicator = scalars == 1 && width == 1 && cp in 0x1f1e6..0x1f1ff
            require(!indicator || (symbol && borrow == 0))
            require(!pendingFlag || indicator)
            pendingFlag = attributes and FLAG_START != 0
            if (pendingFlag) {
                require(indicator && !oddIndicator && x + 1 < cols && cursor != x && cursor != x + 1)
                hasFlags = true
            }
            oddIndicator = indicator && !oddIndicator
            boundaries[x] = true
            if (width == 2) boundaries[x + 1] = false
            x += width
        }
        require(x == cols && pos == units && (flags and 2 == 0 || data.i32(offset - CLUSTER_BYTES + 4) == units))
        boundaries[cols] = true
        val runStart = offset
        x = 0
        repeat(runs) {
            require(int() == x)
            val end = int()
            require(end in (x + 1)..cols && boundaries[end])
            take(16)
            require(byte() < 32 && byte() <= 5)
            take(8)
            require(int() in -1 until links)
            x = end
        }
        require(x == cols)
        var hasFocus = false
        val marks = if (overlays == 0) null else {
            // Maximum end by start and kind keeps overlapping spans linear in input size.
            if (ends.size < cols * 4) ends = IntArray(cols * 4)
            ends.fill(0, 0, cols * 4)
            repeat(overlays) {
                val kind = byte()
                if (kind == 2) hasFocus = true
                val left = int()
                val right = int()
                require(kind <= 3 && left in 0 until right && right <= cols && boundaries[left] && boundaries[right])
                val index = kind * cols + left
                ends[index] = maxOf(ends[index], right)
            }
            val mask = ByteArray(cols)
            for (kind in 0..3) {
                var right = 0
                for (col in 0 until cols) {
                    right = maxOf(right, ends[kind * cols + col])
                    if (right > col) mask[col] = (mask[col].toInt() or (1 shl kind)).toByte()
                }
            }
            for (i in 0 until clusters) {
                val at = clusterStart + i * CLUSTER_BYTES
                if ((data.u8(at + 13) and BORROW_MASK) != 0) {
                    val col = data.i32(at)
                    require(mask[col].toInt() == 0 && mask[col + 1].toInt() == 0)
                }
            }
            mask
        }
        if (hasFlags) {
            var run = runStart
            for (i in 0 until clusters) {
                val at = clusterStart + i * CLUSTER_BYTES
                if (data.u8(at + 13) and FLAG_START == 0) continue
                val col = data.i32(at)
                while (data.i32(run + 4) <= col) run += RUN_BYTES
                require(data.i32(run + 4) > col + 1)
                if (marks != null) require(marks[col] == marks[col + 1] &&
                    marks[col].toInt() and (DrawSource.MATCH or DrawSource.FOCUS) == 0)
            }
        }
        repeat(links) {
            when (byte()) {
                0 -> Unit
                1 -> checkUtf8(int())
                else -> throw IllegalArgumentException("Invalid link tag")
            }
        }
        val end = offset
        val own = if (flags and SHADOWED == 0) null else take(limit - end).let { data.copyOfRange(it, limit) }
        require(offset == limit && (own == null || paired(own)))
        limit = data.size
        return VtLine(data.copyOfRange(begin, end), marks, graphics, hasFocus, own)
    }

    /** Whole UTF-16 units and no lone surrogate. */
    private fun paired(text: ByteArray): Boolean {
        if (text.size % 2 != 0) return false
        var p = 0
        while (p < text.size) {
            val c = text.u16(p)
            p += 2
            if (c !in 0xd800..0xdfff) continue
            if (c >= 0xdc00 || p == text.size || text.u16(p) !in 0xdc00..0xdfff) return false
            p += 2
        }
        return true
    }

    // Check link bytes without allocating per-link strings. Recognition uses the native table.
    private fun checkUtf8(size: Int) {
        require(size > 0)
        var p = take(size)
        while (p < offset) {
            val c = data.u8(p++)
            if (c < 0x80) continue
            require(c in 0xc2..0xf4)
            val n = if (c < 0xe0) 1 else if (c < 0xf0) 2 else 3
            require(offset - p >= n)
            val second = data.u8(p)
            require((c != 0xe0 || second >= 0xa0) && (c != 0xed || second < 0xa0) &&
                (c != 0xf0 || second >= 0x90) && (c != 0xf4 || second < 0x90))
            repeat(n) { require(data.u8(p++) in 0x80..0xbf) }
        }
    }

    companion object { val EMPTY = ByteArray(0) }
}
