package com.briqt.moke.terminal

import com.briqt.moke.core.uniffi.VtFrameRequest
import com.briqt.moke.core.uniffi.VtFrameStamp
import com.briqt.moke.core.uniffi.glyphRanges
import com.termux.terminal.DrawSource

private const val MAX_PART = 8 shl 20
private const val MAX_WINDOW = 64 shl 20
internal const val CLUSTER_BYTES = 17
internal const val BORROW_MASK = 3
internal const val SYMBOL_FLAG = 4
internal const val FLAG_START = 8
internal const val RUN_BYTES = 38
internal const val ROW_HEADER = 21
private const val OVERLAY_BYTES = 9

internal fun ByteArray.u8(i: Int) = this[i].toInt() and 255
internal fun ByteArray.u16(i: Int) = u8(i) or (u8(i + 1) shl 8)
internal fun ByteArray.i32(i: Int) = u16(i) or (u16(i + 2) shl 16)

/** Every retained row owns exactly its payload, including the row-local link table.
 * A single surviving row must never keep an old frame or a whole part alive. */
internal class VtLine(val bytes: ByteArray, val overlays: ByteArray?, val hasGraphics: Boolean) {
    val units = bytes.i32(1)
    val clusters = ROW_HEADER + 2 * units
    val runs = clusters + CLUSTER_BYTES * bytes.i32(5)
    val padded = bytes.u8(0) and 2 != 0

    fun end(cluster: Int): Int = if (padded && cluster + CLUSTER_BYTES == runs) units + 1 else bytes.i32(cluster + 8)

    /**
     * Whether columns [first]..[last] hold the same clusters, text and link targets, with the same wrap state.
     * Paint, cursor and overlay marks, which a selection itself changes, do not count.
     */
    fun sameCells(other: VtLine, first: Int, last: Int): Boolean =
        (bytes[0].toInt() xor other.bytes[0].toInt()) and 3 == 0 && cells(first, last) == other.cells(first, last)

    private fun cells(first: Int, last: Int): String {
        val out = StringBuilder()
        for (i in 0 until bytes.i32(5)) {
            val at = clusters + i * CLUSTER_BYTES
            val col = bytes.i32(at)
            if (col + bytes.u8(at + 12) <= first || col > last) continue
            out.append(col).append(',').append(bytes.u8(at + 12)).append(':')
            for (unit in bytes.i32(at + 4) until bytes.i32(at + 8)) out.append(bytes.u16(ROW_HEADER + 2 * unit).toChar())
            out.append('\u0000')
        }
        // Runs split wherever paint changes, so only the columns each link target covers count.
        val targets = linkTargets()
        var link = -1
        var from = 0
        fun flush(end: Int) {
            val a = maxOf(from, first)
            val b = minOf(end - 1, last)
            if (link >= 0 && a <= b) out.append('\u0001').append(a).append('-').append(b).append('=').append(targets[link])
        }
        for (i in 0 until bytes.i32(9)) {
            val at = runs + i * RUN_BYTES
            val next = bytes.i32(at + 34)
            if (next != link) {
                flush(bytes.i32(at))
                link = next
                from = bytes.i32(at)
            }
            if (i == bytes.i32(9) - 1) flush(bytes.i32(at + 4))
        }
        return out.toString()
    }

    private fun linkTargets(): List<String?> {
        var at = runs + RUN_BYTES * bytes.i32(9) + OVERLAY_BYTES * bytes.i32(13)
        return List(bytes.i32(17)) {
            if (bytes[at++].toInt() == 0) null else {
                val size = bytes.i32(at)
                at += 4 + size
                bytes.decodeToString(at - size, at)
            }
        }
    }
}

/** Columns [first]..[last] of [row], in the coordinates of some frame. */
internal class Cells(val row: Long, val first: Int, val last: Int)

internal class VtFrame(
    val stamp: VtFrameStamp, val sequence: Long, val paletteVersion: Long,
    private val input: Long, val encoding: Long, private val history: Int,
    private val cy: Int, private val cx: Int, val shape: Int, val flags: Int, val colors: IntArray,
    private val scratch: VtRowCursor,
) : DrawSource {
    val lines = ArrayList<VtLine>(stamp.rowCount)
    var phase = true
    var discarded = false
    override fun overlayDiscarded() = discarded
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
    override fun firstRow() = stamp.firstRow
    override fun rowCount() = stamp.rowCount
    override fun fraction() = stamp.fractionQ16.toInt() / 65536f
    override fun reverse() = flags and 4 != 0
    override fun palette(index: Int) = colors[index]
    override fun cursorEnabled() = flags and 1 != 0
    override fun cursorShape() = shape
    override fun cursorRow() = cy
    override fun cursorColumn() = cx
    override fun cursorVisible() = cursorEnabled() && phase
    fun cursorAt(row: Int) = if (cursorEnabled() && row == cy) cx else -1
    fun line(row: Long): VtLine? = lines.getOrNull((row - firstRow()).coerceIn(-1L, lines.size.toLong()).toInt())
    override fun row(externalRow: Int): DrawSource.Row =
        scratch.bind(lines[externalRow - firstRow()], cursorAt(externalRow), cursorShape() == DrawSource.BLOCK)
    override fun close() = scratch.release()

    fun accepts(old: VtFrame): Boolean =
        stamp.frameId > old.stamp.frameId && stamp.sessionId == old.stamp.sessionId &&
            binding() == old.binding() && stamp.windowId == old.stamp.windowId &&
            alternate() == old.alternate() && screenEpoch() == old.screenEpoch() &&
            stamp.layoutEpoch == old.stamp.layoutEpoch && historyGeneration() == old.historyGeneration() &&
            historyShift() >= old.historyShift() && rowCount() == old.rowCount() &&
            columns() == old.columns() && terminalRows() == old.terminalRows() &&
            paletteVersion == old.paletteVersion && reverse() == old.reverse() && colors.contentEquals(old.colors)

    /** Rows of scrolling since [old], when both show the same screen, layout and history generation. */
    fun scrolledSince(old: VtFrame): Long? {
        val a = old.stamp
        val b = stamp
        if (a.sessionId != b.sessionId || a.binding != b.binding || a.alternate != b.alternate ||
            a.screenEpoch != b.screenEpoch || a.layoutEpoch != b.layoutEpoch ||
            a.historyGeneration != b.historyGeneration || a.columns != b.columns ||
            a.terminalRows != b.terminalRows || b.shift < a.shift) return null
        return b.shift - a.shift
    }

    fun hasRow(row: Long) = row >= -history && row < terminalRows()

    /**
     * Whether [rows] of [old] hold the same cells here, [delta] rows of scrolling later. A row may be missing
     * from both. Rows already in the history of [old] no longer change within one history generation; the
     * others must be in both frames.
     */
    fun keeps(old: VtFrame, rows: LongRange, delta: Long): Boolean = rows.all { y ->
        val before = old.hasRow(y)
        before == hasRow(y - delta) && (!before || same(old, Cells(y, 0, Int.MAX_VALUE), delta))
    }

    /** Whether [cells] of [old], all of which exist there, are unchanged here [delta] rows of scrolling later. */
    fun keeps(old: VtFrame, cells: List<Cells>, delta: Long): Boolean =
        cells.all { old.hasRow(it.row) && hasRow(it.row - delta) && same(old, it, delta) }

    private fun same(old: VtFrame, cells: Cells, delta: Long): Boolean {
        if (cells.row < 0) return true
        val was = old.line(cells.row) ?: return false
        val now = line(cells.row - delta) ?: return false
        return was.sameCells(now, cells.first, cells.last)
    }

    fun reuse(old: VtFrame, source: Int): VtLine {
        require(source in old.lines.indices)
        // Subtract nonnegative shifts first. Only small viewport coordinates are added.
        val y = firstRow() + lines.size
        val oldY = old.firstRow() + source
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
            int(), int(), int(), int(), data.u16(take(2)).toUShort())
        val sequence = id()
        val palette = id()
        val input = id()
        val encoding = id()
        val history = int()
        val y = int()
        val x = int()
        val shape = byte()
        val flags = byte()
        require(stamp.windowId == request.windowId && stamp.firstRow == request.firstRow &&
            stamp.fractionQ16 == request.fractionQ16 && stamp.columns in 2..65535 &&
            stamp.terminalRows in 2..50000 && history in 0..(50000 - stamp.terminalRows) &&
            (!stamp.alternate || history == 0) && stamp.firstRow in -history..0 &&
            (stamp.firstRow < 0 || stamp.fractionQ16.toInt() == 0) &&
            stamp.rowCount == stamp.terminalRows + (if (stamp.fractionQ16.toInt() != 0) 1 else 0) &&
            stamp.columns.toLong() * stamp.rowCount <= 1_048_576 &&
            y in 0 until stamp.terminalRows && x in 0 until stamp.columns && shape <= 2 && flags in 16..31)
        return VtFrame(stamp, sequence, palette, input, encoding, history, y, x, shape, flags, IntArray(259) { int() }, scratch)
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
                require(count in 1..image.rowCount() && (base == null || image.stamp.frameId > base.stamp.frameId))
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
            require(first == f.lines.size && n in 1..256 && n * f.columns() <= 65536 && first + n <= f.rowCount())
            total += headerEnd
            repeat(n) {
                val size = int()
                val line = if (size == 0) {
                    require(delta && base != null)
                    f.reuse(base, int())
                } else {
                    require(size in ROW_HEADER..(limit - offset) && total + size + 4 <= MAX_WINDOW)
                    row(size, f.columns(), f.cursorAt(f.firstRow() + f.lines.size))
                }
                total += line.bytes.size + 4
                require(total <= MAX_WINDOW)
                f.lines.add(line)
            }
            require(offset == limit)
            part++
        }
        return checkNotNull(image).also { require(it.lines.size == it.rowCount()) }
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
        require(flags < 4 && units in 0..(size / 2) && clusters in 1..cols && runs in 1..clusters &&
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
        val marks = if (overlays == 0) null else {
            // Maximum end by start and kind keeps overlapping spans linear in input size.
            if (ends.size < cols * 4) ends = IntArray(cols * 4)
            ends.fill(0, 0, cols * 4)
            repeat(overlays) {
                val kind = byte()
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
        require(offset == limit)
        limit = data.size
        return VtLine(data.copyOfRange(begin, offset), marks, graphics)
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
