package com.briqt.moke.terminal

import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.util.LongSparseArray
import com.briqt.moke.core.uniffi.GlyphRequest
import com.briqt.moke.core.uniffi.glyphBatch
import com.termux.terminal.DrawSource
import com.termux.view.TerminalRenderer
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.roundToInt

/** Owned by one view. A metric generation has a finite repertoire and at most
 * two pixel widths for each logical span. Color and cursor phase are never cached. */
internal class TerminalGlyphs(private val options: Int = 0) : TerminalRenderer.GlyphPainter {
    private val cache = LongSparseArray<Ink>()
    private val missing = ArrayList<GlyphRequest>()
    private val axis = Paint(0)
    private val smooth = Paint(Paint.ANTI_ALIAS_FLAG)
    private val matrix = Matrix()
    private val transform = FloatArray(9)
    private var origin = 0f
    private var advance = 0f
    private var cellHeight = 0
    private var light = 0

    // Use the same absolute endpoints in both passes. The hardware canvas is
    // recorded in view-local coordinates; its matrix need not reflect the window.
    @Suppress("DEPRECATION")
    private fun originX(canvas: Canvas): Float {
        if (canvas.isHardwareAccelerated) return 0f
        canvas.getMatrix(matrix)
        matrix.getValues(transform)
        return transform[Matrix.MTRANS_X]
    }

    private fun edge(column: Int) = (origin + column * advance).roundToInt()
    private fun key(cp: Int, width: Int) = (width.toLong() shl 21) or cp.toLong()

    override fun prepare(source: DrawSource, canvas: Canvas, width: Float, height: Int, light: Int) {
        if (source !is VtFrame) return
        if (advance != width || cellHeight != height || this.light != light) {
            cache.clear()
            advance = width
            cellHeight = height
            this.light = light
        }
        origin = originX(canvas)
        for (index in source.lines.indices) {
            val line = source.lines[index]
            if (!line.hasGraphics) continue
            val bytes = line.bytes
            var at = line.clusters
            while (at < line.runs) {
                val graphic = bytes.u8(at + 14) == DrawSource.GLYPH
                if (graphic || (options and 32 != 0 && line.notchAt(at) != 0)) {
                    val i = ROW_HEADER + 2 * bytes.i32(at + 4)
                    val first = bytes.u16(i).toChar()
                    val cp = if (first.isHighSurrogate()) Character.toCodePoint(first, bytes.u16(i + 2).toChar()) else first.code
                    if (cp != 0x2588) {
                        val x = bytes.i32(at)
                        val w = edge(x + bytes.u8(at + 12)) - edge(x)
                        val key = key(cp, w)
                        if (cache.indexOfKey(key) < 0) {
                            cache.put(key, null)
                            missing.add(GlyphRequest(cp, w, height, light, options))
                        }
                    }
                }
                at += CLUSTER_BYTES
            }
        }
        if (missing.isEmpty()) return
        // Resolve all misses for this frame before the first draw call.
        try {
            val bytes = ByteBuffer.wrap(glyphBatch(missing)).order(ByteOrder.LITTLE_ENDIAN)
            for (request in missing) cache.put(key(request.codepoint, request.width), Ink(bytes))
            check(!bytes.hasRemaining())
        } finally {
            missing.clear()
        }
    }

    override fun draw(canvas: Canvas, run: DrawSource.Run, top: Float, color: Int): Boolean {
        val cp = run.glyphCodePoint()
        if (isNotch(cp) && options and 32 == 0) return false
        var x = run.column()
        val end = x + run.columns()
        axis.color = color
        if (cp == 0x2588) {
            canvas.drawRect(x * advance, top, end * advance, top + cellHeight, axis)
            return true
        }
        smooth.color = color
        val span = run.glyphColumns()
        while (x < end) {
            val left = edge(x)
            val w = edge(x + span) - left
            val ink = cache[key(cp, w)] ?: return false
            if (ink.empty) return cp == 0x2800
            val start = x * advance
            val stop = (x + span) * advance
            // Preserve the background's exact outer edges. Only interior divisions
            // use the integer grid. Vertical translation belongs to the renderer.
            val rects = ink.rects
            if (rects != null) {
                axis.alpha = ((color ushr 24) * ink.alpha + 127) / 255
                var i = 0
                while (i < rects.size) {
                    val a = rects[i++]
                    val b = rects[i++]
                    val c = rects[i++]
                    val d = rects[i++]
                    canvas.drawRect(if (a == 0) start else left - origin + a, top + b,
                        if (c == w) stop else left - origin + c, top + d, axis)
                }
            }
            ink.paths?.let { paths ->
                val save = canvas.save()
                canvas.translate(start, top)
                canvas.scale((stop - start) / w, 1f)
                val paint = if (ink.smooth) smooth else axis
                for (i in paths.indices) canvas.drawPath(paths[i], paint)
                canvas.restoreToCount(save)
            }
            x += span
        }
        return true
    }

    /** One entry per shape. Dense pixel patterns use a single non-AA winding path. */
    private class Ink(bytes: ByteBuffer) {
        val alpha: Int
        val rects: IntArray?
        val paths: List<Path>?
        val smooth: Boolean
        val empty get() = rects == null && paths == null

        init {
            var coverage = 255
            var boxes = IntArray(0)
            var used = 0
            var contour: Path? = null
            var fills: MutableList<Path>? = null
            while (true) {
                when (bytes.get().toInt()) {
                    0 -> break
                    1 -> {
                        coverage = bytes.get().toInt() and 255
                        if (used == boxes.size) boxes = boxes.copyOf(maxOf(4, used * 2))
                        repeat(4) { boxes[used++] = bytes.int }
                    }
                    2 -> contour = Path().apply { moveTo(bytes.float, bytes.float) }
                    3 -> checkNotNull(contour).lineTo(bytes.float, bytes.float)
                    4 -> checkNotNull(contour).cubicTo(bytes.float, bytes.float, bytes.float, bytes.float, bytes.float, bytes.float)
                    5 -> {
                        // Opposite winding of two independent fills must never punch a hole at a crossing.
                        checkNotNull(contour).close()
                        if (fills == null) fills = ArrayList()
                        fills.add(contour)
                        contour = null
                    }
                    else -> error("Invalid glyph command")
                }
            }
            alpha = coverage
            if (used > 64 && fills == null) {
                smooth = false
                rects = null
                paths = listOf(Path().apply {
                    for (i in 0 until used step 4) addRect(
                        boxes[i].toFloat(), boxes[i + 1].toFloat(),
                        boxes[i + 2].toFloat(), boxes[i + 3].toFloat(), Path.Direction.CW,
                    )
                })
            } else {
                smooth = true
                paths = fills
                rects = when (used) {
                    0 -> null
                    boxes.size -> boxes
                    else -> boxes.copyOf(used)
                }
            }
        }
    }
}
