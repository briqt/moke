package com.briqt.moke.terminal

import com.termux.view.TerminalView

internal fun installGlyphs(view: TerminalView) {
    view.setGlyphPainter(TerminalGlyphs())
}
