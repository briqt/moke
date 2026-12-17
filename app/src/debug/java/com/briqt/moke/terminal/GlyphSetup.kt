package com.briqt.moke.terminal

import android.Manifest
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Canvas
import android.view.View
import androidx.core.content.ContextCompat
import com.termux.terminal.DrawSource
import com.termux.terminal.LegacyGlyph
import com.termux.view.TerminalGraphics
import com.termux.view.TerminalRenderer
import com.termux.view.TerminalView

/** Only live debug views accept shell comparisons. Nothing is persisted. */
private data class Comparison(val mode: String = "new", val options: Int = 0, val flags: Boolean = true) {
    fun painter(): TerminalRenderer.GlyphPainter {
        val current = TerminalGlyphs(options)
        if (mode == "new" && flags) return current
        return object : TerminalRenderer.GlyphPainter {
            private var legacy: TerminalGraphics? = null
            private var fw = 0f
            private var h = 0

            override fun prepare(source: DrawSource, canvas: Canvas, width: Float, height: Int, light: Int) {
                if (mode == "new") current.prepare(source, canvas, width, height, light)
                if (mode == "old" && (fw != width || h != height)) {
                    fw = width
                    h = height
                    legacy = TerminalGraphics(width, height)
                }
            }

            override fun combineFlags() = flags

            override fun draw(canvas: Canvas, run: DrawSource.Run, top: Float, color: Int): Boolean {
                if (mode == "new") return current.draw(canvas, run, top, color)
                val renderer = legacy ?: return false
                val primitive = LegacyGlyph.primitive(run.glyphCodePoint())
                return renderer.drawRepeated(canvas, primitive, run.column() * fw, top, color, run.columns())
            }
        }
    }
}

private var comparison = Comparison()

internal fun installGlyphs(view: TerminalView) {
    view.setGlyphPainter(comparison.painter())
    val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val mode = intent.getStringExtra("mode") ?: "new"
            if (mode !in setOf("font", "old", "new")) return
            var options = when (intent.getStringExtra("shade")) {
                "dither" -> 1
                "stipple" -> 2
                else -> 0
            }
            if (intent.getStringExtra("weight") == "width") options = options or 4
            if (intent.getStringExtra("arc") == "circle") options = options or 8
            if (intent.getStringExtra("dots") == "round") options = options or 16
            if (intent.getBooleanExtra("notches", false)) options = options or 32
            comparison = Comparison(mode, options, intent.getBooleanExtra("flags", mode == "new"))
            view.setGlyphPainter(comparison.painter())
        }
    }
    view.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
        override fun onViewAttachedToWindow(v: View) {
            view.setGlyphPainter(comparison.painter())
            ContextCompat.registerReceiver(v.context, receiver, IntentFilter(v.context.packageName + ".GLYPHS"),
                Manifest.permission.DUMP, null, ContextCompat.RECEIVER_EXPORTED)
        }

        override fun onViewDetachedFromWindow(v: View) {
            v.context.unregisterReceiver(receiver)
        }
    })
}
