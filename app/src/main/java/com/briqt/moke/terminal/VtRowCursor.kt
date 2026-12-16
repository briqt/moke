package com.briqt.moke.terminal

import com.termux.terminal.DrawSource

/** One scratch line and one run cursor per reader. No native calls or cell objects during draw. */
internal class VtRowCursor : DrawSource.Row, DrawSource.Run {
    private var buffer = CharArray(0)
    private var current: VtLine? = null
    private val line get() = checkNotNull(current)
    private var cursorX = -1
    private var block = false
    private var left = 0
    private var span = 0
    private var from = 0
    private var until = 0
    private var style = 0
    private var mark = 0
    private var graphic = 0
    private var borrow = 0
    private var atCursor = false
    private var symbol = false

    fun bind(row: VtLine, cursor: Int, block: Boolean): VtRowCursor {
        this.block = block
        current = row
        cursorX = cursor
        return this
    }
    fun release() { current = null }

    override fun text() = buffer
    override fun wraps() = line.bytes.u8(0) and 1 != 0
    override fun finalPad() = line.padded
    override fun column() = left
    override fun columns() = span
    override fun start() = from
    override fun end() = until
    override fun flags() = line.bytes.u8(style + 24)
    override fun foreground(showCursor: Boolean) = line.bytes.i32(style + if (showCursor && block) 16 else 8)
    override fun background(showCursor: Boolean) = line.bytes.i32(style + if (showCursor && block) 20 else 12)
    override fun underline() = line.bytes.u8(style + 25)
    override fun underlineColor(showCursor: Boolean) = line.bytes.i32(style + if (showCursor && block) 30 else 26)
    override fun cursor() = atCursor
    override fun overlays() = mark
    override fun searchColor() = when {
        mark and DrawSource.FOCUS != 0 -> 0xffe8a92b.toInt()
        mark and DrawSource.MATCH != 0 -> 0x5ce8a92b
        else -> 0
    }
    override fun primitive() = graphic
    override fun isolatedSymbol() = symbol
    override fun borrowMask() = borrow

    private fun cluster(start: Int): Int {
        val row = line
        var low = 0
        var high = row.bytes.i32(5)
        while (low < high) {
            val mid = (low + high) ushr 1
            val at = row.clusters + mid * CLUSTER_BYTES
            val index = row.bytes.i32(at + 4)
            if (index == start) return at
            if (index < start) low = mid + 1 else high = mid
        }
        error("Not a cluster boundary")
    }
    override fun clusterEnd(start: Int) = line.end(cluster(start))
    override fun clusterWidth(start: Int) = line.bytes.u8(cluster(start) + 12)

    // A cursor-only color split disappears during its hidden phase.
    private fun sameHiddenStyle(b: ByteArray, a: Int, c: Int) =
        b.i32(a + 8) == b.i32(c + 8) && b.i32(a + 12) == b.i32(c + 12) &&
            b.u16(a + 24) == b.u16(c + 24) && b.i32(a + 26) == b.i32(c + 26) &&
            b.i32(a + 34) == b.i32(c + 34)

    override fun visitRuns(backgrounds: Boolean, showCursor: Boolean, sink: DrawSource.Sink) {
        val row = line
        val bytes = row.bytes
        if (!backgrounds) {
            if (buffer.size <= row.units) buffer = CharArray(row.units + 1)
            for (i in 0 until row.units) buffer[i] = bytes.u16(ROW_HEADER + i * 2).toChar()
            if (row.padded) buffer[row.units] = ' '
        }
        var run = row.runs
        var previousOwn = false
        var at = row.clusters
        while (at < row.runs) {
            val x = bytes.i32(at)
            val width = bytes.u8(at + 12)
            val start = bytes.i32(at + 4)
            val end = row.end(at)
            if (x == bytes.i32(run + 4)) run += RUN_BYTES
            val cursor = showCursor && cursorX >= x && cursorX < x + width
            val overlays = row.overlays?.get(x)?.toInt() ?: 0
            val primitive = if (backgrounds) 0 else DrawSource.primitive(
                bytes.u8(at + 14), bytes.u8(at + 15), bytes.u8(at + 16),
            )
            val mask = bytes.u8(at + 13)
            val ink = !backgrounds && primitive == 0
            val flags = bytes.u8(run + 24)
            // Even a glyph with grid-aligned advance may need clipping when the
            // native borrow mask forbids using its neighbor.
            val isolate = ink && (mask != 0 || (width == 1 && buffer[start].code >= 128 &&
                sink.overhang(buffer, start, end - start, flags)))
            val own = isolate || (ink && !sink.gridAligned(buffer, start, end - start, width, flags))
            if (x == 0 || (run != style && (showCursor || !sameHiddenStyle(bytes, run, style))) ||
                cursor != atCursor || overlays != mark ||
                primitive != graphic || own || previousOwn) {
                if (x > 0) sink.drawRun(this, this)
                left = x
                from = start
                style = run
                atCursor = cursor
                mark = overlays
                graphic = primitive
                symbol = isolate
                borrow = mask
            }
            span = x + width - left
            until = end
            previousOwn = own
            at += CLUSTER_BYTES
        }
        sink.drawRun(this, this)
    }
}
