package com.briqt.moke.terminal

import com.briqt.moke.core.uniffi.DirectoryEvidence
import com.briqt.moke.core.uniffi.PaneLines
import com.briqt.moke.core.uniffi.SelectionStamp
import com.briqt.moke.core.uniffi.TextEdge
import com.briqt.moke.core.uniffi.TextRow
import com.briqt.moke.core.uniffi.TextSnapshot
import com.termux.terminal.TerminalTextSnapshot

/**
 * [directories] is the working directory evidence for relative paths, by screen rows; [paneLines] is a seam for
 * the pane's own logical lines (for example from the multiplexer), used only where it matches the screen.
 * Nothing supplies them yet.
 */
internal fun TerminalTextSnapshot.toCore(
    sessionId: String,
    binding: Long,
    directories: List<DirectoryEvidence> = emptyList(),
    paneLines: PaneLines? = null,
) = TextSnapshot(
    SelectionStamp(sessionId, binding, alternate, screenEpoch, generation, shift, version),
    columns, touchRow, touchCol, TextEdge.valueOf(left.name), TextEdge.valueOf(right.name),
    rows.map { it.toCore() }, null, grid.map { it.toCore() }, paneLines, directories,
)

private fun TerminalTextSnapshot.Row.toCore() = TextRow(row, startCol, wrapsNext, text, layout)
