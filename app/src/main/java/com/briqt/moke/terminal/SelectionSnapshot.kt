package com.briqt.moke.terminal

import com.briqt.moke.core.uniffi.PaneLines
import com.briqt.moke.core.uniffi.SelectionStamp
import com.briqt.moke.core.uniffi.TextEdge
import com.briqt.moke.core.uniffi.TextRow
import com.briqt.moke.core.uniffi.TextSnapshot
import com.termux.terminal.TerminalTextSnapshot

/** [paneLines] is the pane's own logical lines (for example from the multiplexer), used only where it matches the screen. */
internal fun TerminalTextSnapshot.toCore(
    sessionId: String,
    binding: Long,
    paneLines: PaneLines? = null,
) = TextSnapshot(
    SelectionStamp(sessionId, binding, alternate, screenEpoch, generation, shift, version),
    columns, touchRow, touchCol, TextEdge.valueOf(left.name), TextEdge.valueOf(right.name),
    rows.map { it.toCore() }, null, grid.map { it.toCore() }, paneLines,
)

private fun TerminalTextSnapshot.Row.toCore() = TextRow(row, startCol, wrapsNext, text, layout)
