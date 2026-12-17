package com.briqt.moke.terminal

import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PorterDuff
import android.graphics.PorterDuffColorFilter
import android.graphics.Shader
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
internal class TerminalGlyphs(
    private val options: Int = 0,
    private val fetch: (List<GlyphRequest>) -> ByteArray = ::glyphBatch,
) : TerminalRenderer.GlyphPainter {
    private val cache = LongSparseArray<Ink>()
    private val missing = LinkedHashMap<Long, GlyphRequest>()
    private var ready = false
    private val axis = Paint(0)
    private val smooth = Paint(Paint.ANTI_ALIAS_FLAG)
    private val matrix = Matrix()
    private val transform = FloatArray(9)
    private var origin = 0f
    private var sampleOffsetY = 0f
    private var advance = 0f
    private var cellHeight = 0
    private var light = 0

    // Use the same absolute endpoints in both passes. The hardware canvas is
    // recorded in view-local coordinates; its matrix need not reflect the window.
    @Suppress("DEPRECATION")
    private fun updateOrigin(canvas: Canvas, scrollY: Float) {
        var y = scrollY
        origin = 0f
        if (!canvas.isHardwareAccelerated) {
            canvas.getMatrix(matrix)
            matrix.getValues(transform)
            origin = transform[Matrix.MTRANS_X]
            y += transform[Matrix.MTRANS_Y]
        }
        sampleOffsetY = y - y.roundToInt()
    }

    private fun edge(column: Int) = (origin + column * advance).roundToInt()
    private fun key(cp: Int, width: Int) = (width.toLong() shl 21) or cp.toLong()

    override fun prepare(source: DrawSource, canvas: Canvas, width: Float, height: Int, light: Int) {
        ready = false
        if (source !is VtFrame) return
        if (advance != width || cellHeight != height || this.light != light) {
            cache.clear()
            advance = width
            cellHeight = height
            this.light = light
        }
        updateOrigin(canvas, -source.fraction() * height)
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
                        if (cache.indexOfKey(key) < 0 && !missing.containsKey(key)) {
                            missing[key] = GlyphRequest(cp, w, height, light, options)
                        }
                    }
                }
                at += CLUSTER_BYTES
            }
        }
        ready = missing.isEmpty() || loadBatch()
    }

    // Publish a complete batch only. A failed batch leaves no reservations and
    // falls back for the entire frame, including runs spanning two pixel widths.
    private fun loadBatch(): Boolean {
        try {
            val requests = missing.values.toList()
            val bytes = ByteBuffer.wrap(fetch(requests)).order(ByteOrder.LITTLE_ENDIAN)
            val decoded = requests.map { request ->
                Ink(bytes).also { check(!it.empty || request.codepoint == 0x2800) }
            }
            check(!bytes.hasRemaining())
            for ((index, key) in missing.keys.withIndex()) cache.put(key, decoded[index])
            return true
        } catch (_: Exception) {
            return false
        } catch (_: LinkageError) {
            return false
        } finally {
            missing.clear()
        }
    }

    override fun draw(canvas: Canvas, run: DrawSource.Run, top: Float, color: Int): Boolean {
        if (!ready) return false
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
            ink.tile?.let { tile ->
                // One grid phase across odd-width cells. The shader is never stretched.
                val save = canvas.save()
                // Move only the sampling grid. Compensate both rectangle edges
                // so they still track the same fractional scroll as the background.
                canvas.translate(-origin, -sampleOffsetY)
                val y = top + sampleOffsetY
                canvas.drawRect(origin + x * advance, y, origin + end * advance, y + cellHeight, tile.tinted(color))
                canvas.restoreToCount(save)
                return true
            }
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
                // Only diagonals and separators reach the floating side edges.
                if (cp in 0x2571..0x2573 || cp in 0xe0b0..0xe0bf || isNotch(cp)) {
                    canvas.translate(start, top)
                    canvas.scale((stop - start) / w, 1f)
                } else {
                    canvas.translate(left - origin, top)
                }
                val paint = if (ink.smooth) smooth else axis
                for (i in paths.indices) canvas.drawPath(paths[i], paint)
                canvas.restoreToCount(save)
            }
            x += span
        }
        return true
    }

    private class RepeatTile(width: Int, height: Int, boxes: IntArray, used: Int) {
        private val paint = Paint(0)
        private var tint = Color.TRANSPARENT

        init {
            val pixels = IntArray(width * height)
            for (i in 0 until used step 4) {
                for (y in boxes[i + 1] until boxes[i + 3]) {
                    for (x in boxes[i] until boxes[i + 2]) pixels[y * width + x] = Color.WHITE
                }
            }
            val mask = Bitmap.createBitmap(pixels, width, height, Bitmap.Config.ARGB_8888)
            paint.shader = BitmapShader(mask, Shader.TileMode.REPEAT, Shader.TileMode.REPEAT)
            paint.isFilterBitmap = false
        }

        fun tinted(color: Int): Paint {
            // Use the same sampling pipeline even on the first white run. At a
            // half-pixel translation adding a filter can change nearest-neighbor ties.
            if (color != tint || paint.colorFilter == null) {
                paint.colorFilter = PorterDuffColorFilter(color, PorterDuff.Mode.SRC_IN)
                tint = color
            }
            return paint
        }
    }

    /** One entry per shape. Dense stipples use a single non-AA winding path. */
    private class Ink(bytes: ByteBuffer) {
        val alpha: Int
        val rects: IntArray?
        val paths: List<Path>?
        val smooth: Boolean
        val tile: RepeatTile?
        val empty get() = rects == null && paths == null && tile == null

        init {
            var tileWidth = 0
            var tileHeight = 0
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
                    6 -> {
                        check(used == 0 && contour == null && fills == null && tileWidth == 0)
                        tileWidth = bytes.get().toInt()
                        tileHeight = bytes.get().toInt()
                        check(tileWidth in 1..2 && tileHeight in 1..2)
                    }
                    else -> error("Invalid glyph command")
                }
            }
            check(contour == null)
            alpha = coverage
            tile = if (tileWidth == 0) null else {
                check(fills == null && used > 0)
                RepeatTile(tileWidth, tileHeight, boxes, used)
            }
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
                rects = when {
                    used == 0 || tile != null -> null
                    used == boxes.size -> boxes
                    else -> boxes.copyOf(used)
                }
            }
        }
    }
}
