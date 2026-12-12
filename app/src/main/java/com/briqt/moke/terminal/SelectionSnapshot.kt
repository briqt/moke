package com.briqt.moke.terminal

import com.briqt.moke.core.uniffi.SelectionStamp
import com.briqt.moke.core.uniffi.TextEdge
import com.briqt.moke.core.uniffi.TextRow
import com.briqt.moke.core.uniffi.TextSnapshot
import com.termux.terminal.TerminalTextSnapshot

internal fun TerminalTextSnapshot.toCore(sessionId: String, binding: Long) = TextSnapshot(
    SelectionStamp(sessionId, binding, alternate, screenEpoch, generation, shift, version),
    columns, touchRow, touchCol, TextEdge.valueOf(left.name), TextEdge.valueOf(right.name),
    rows.map { TextRow(it.row, it.startCol, it.wrapsNext, it.text, it.layout) }, null,
)
