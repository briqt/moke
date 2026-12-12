package com.briqt.moke.terminal

import com.briqt.moke.core.uniffi.SelectionCaps
import com.briqt.moke.core.uniffi.TextHit
import com.briqt.moke.core.uniffi.recognizeSelection
import com.termux.terminal.TerminalEmulator

object TerminalLinks {
    /** 操作条上显示的链接超过这个长度就省略中段，首尾都留着（尾部常是区分链接的那部分）。 */
    private const val DISPLAY_MAX = 140
    private const val DISPLAY_HEAD = 88
    private const val DISPLAY_TAIL = 50

    /** 给操作条显示用的链接文本；复制、打开仍用完整链接。 */
    fun displayOf(url: String): String =
        if (url.length <= DISPLAY_MAX) url else url.take(DISPLAY_HEAD) + "…" + url.takeLast(DISPLAY_TAIL)

    /** 取触点周围的屏幕快照，识别该格的选区和可用动作。 */
    internal fun hit(emulator: TerminalEmulator, col: Int, row: Int, session: String, binding: Long, caps: SelectionCaps): TextHit? {
        val snapshot = emulator.textSnapshot(col, row) ?: return null
        return recognizeSelection(snapshot.toCore(session, binding), caps)
    }
}

/** 执行动作前按滚屏位移复核选区位置、目标和当前会话能力。 */
internal class ContentSelection(
    private val emulator: TerminalEmulator,
    private val col: Int,
    private var row: Int,
    initial: TextHit,
    private var caps: SelectionCaps,
) {
    var hit = initial
        private set

    private var consumed = false

    fun consume() { consumed = true }

    fun refresh(current: TerminalEmulator?, session: String?, binding: Long, capabilities: SelectionCaps): Boolean {
        val stamp = hit.stamp
        if (consumed || current !== emulator || session != stamp.sessionId || binding != stamp.binding ||
            emulator.screenEpoch != stamp.screenEpoch || emulator.isAlternateBufferActive != stamp.alternate ||
            emulator.screen.historyGeneration != stamp.generation) return false
        val delta = emulator.screen.historyShift - stamp.shift
        if (delta < 0 || delta > Int.MAX_VALUE) return false
        if (delta == 0L && emulator.contentVersion == stamp.version && caps == capabilities) return true
        val shifted = row.toLong() - delta
        if (shifted < -emulator.screen.activeTranscriptRows || shifted >= emulator.mRows) return false
        val next = TerminalLinks.hit(emulator, col, shifted.toInt(), session, binding, capabilities) ?: return false
        if (next.entity != hit.entity || next.path != hit.path || next.url != hit.url || next.copyText != hit.copyText || next.forward != hit.forward ||
            next.spans.size != hit.spans.size || hit.spans.zip(next.spans).any { (old, new) ->
                old.row.toLong() - delta != new.row.toLong() || old.startCol != new.startCol || old.endCol != new.endCol
            }) return false
        row = shifted.toInt()
        caps = capabilities
        hit = next
        return true
    }
}
