// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later
package com.briqt.moke.terminal

import android.os.Trace
import com.briqt.moke.core.uniffi.VtSession
import com.termux.terminal.TerminalEmulator
import com.termux.terminal.TerminalRow
import com.termux.terminal.TextStyle
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** One acknowledged window per session. Rows own their arrays after decoding. */
internal class WindowProjection {
    private var version = -1L
    private var first = 0
    private var previous = emptyArray<TerminalRow>()
    private val pendingColors = IntArray(TextStyle.NUM_INDEXED_COLORS)
    private var indices = ShortArray(0)

    fun clear() {
        previous = emptyArray()
        version = -1
    }

    fun read(vt: VtSession, emulator: TerminalEmulator, current: Long, start: Int, count: Int): Array<TerminalRow> {
        val base = if (start == first && count == previous.size) version else -1L
        Trace.beginSection("Terminal.readRows")
        val data = try {
            vt.readRows(current, start, count, base)
        } finally {
            Trace.endSection()
        }
        Trace.beginSection("Terminal.projectRows")
        return try {
            decode(data, current, start, count, emulator.mColumns, emulator.mColors.mCurrentColors)
        } finally {
            Trace.endSection()
        }
    }

    private fun ByteBuffer.ints(target: IntArray) {
        asIntBuffer().get(target)
        position(position() + target.size * 4)
    }

    internal fun decode(
        data: ByteArray, current: Long, start: Int, count: Int, columns: Int, colors: IntArray,
    ): Array<TerminalRow> {
        val buf = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN)
        check(buf.int == 0x31575456 && buf.long == current) // VTW1
        val base = buf.long
        check(base == -1L || (base == version && first == start && count == previous.size))
        check(buf.int == start && buf.int == count && buf.int == columns)
        val tables = buf.int
        check(colors.size == pendingColors.size)
        buf.ints(pendingColors)
        val rowsStart = buf.position()
        check(tables in rowsStart..data.size)
        buf.position(tables)
        val styleCount = buf.int
        check(styleCount in 0..count * columns)
        val styles = LongArray(styleCount) { TerminalRow.projectedStyle(buf.int, buf.int, buf.int) }
        val linkCount = buf.int
        check(linkCount in 0..count * columns)
        val links = Array(linkCount) {
            val n = buf.int
            check(n in 1..buf.remaining())
            ByteArray(n).also { buf.get(it) }
        }
        check(!buf.hasRemaining())
        buf.position(rowsStart)
        buf.limit(tables)
        if (indices.size < columns) indices = ShortArray(columns)
        val rows = Array(count) { row ->
            val tag = buf.int
            if (tag == 0) {
                check(base >= 0)
                return@Array previous[row]
            }
            check(tag and 1 != 0)
            val widths = ByteArray(columns)
            buf.get(widths)
            val ends = IntArray(columns)
            buf.ints(ends)
            buf.asShortBuffer().get(indices, 0, columns)
            buf.position(buf.position() + columns * 2)
            val refs = if (tag and 8 != 0) IntArray(columns).also { buf.ints(it) } else null
            val units = tag ushr 4
            check(units <= buf.remaining() / 2)
            val text = CharArray(units)
            buf.asCharBuffer().get(text)
            buf.position(buf.position() + units * 2)
            val style = LongArray(columns)
            var offset = 0
            var tail = false
            for (x in 0 until columns) {
                val width = widths[x].toInt()
                val end = ends[x]
                if (tail) check(width == 0 && end == offset)
                else check(width in 1..2 && end > offset && end <= units)
                tail = width == 2
                offset = end
                val styleIndex = indices[x].toInt() and 0xffff
                check(styleIndex in styles.indices)
                style[x] = styles[styleIndex]
                if (refs != null) check(refs[x] in -1 until linkCount)
            }
            check(!tail && offset == units)
            TerminalRow(text, widths, ends, style, tag and 2 != 0, tag and 4 != 0, refs, if (refs == null) null else links)
        }
        check(!buf.hasRemaining())
        pendingColors.copyInto(colors)
        previous = rows
        first = start
        version = current
        return rows
    }
}
