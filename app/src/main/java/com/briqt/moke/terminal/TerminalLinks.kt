package com.briqt.moke.terminal

import com.briqt.moke.core.uniffi.DirectoryEvidence
import com.briqt.moke.core.uniffi.ForwardEndpoint
import com.briqt.moke.core.uniffi.GridSpan
import com.briqt.moke.core.uniffi.PaneLines
import com.briqt.moke.core.uniffi.SelectionCaps
import com.briqt.moke.core.uniffi.TextAction
import com.briqt.moke.core.uniffi.TextHit
import com.briqt.moke.core.uniffi.recognizeSelection
import com.termux.terminal.TerminalEmulator

/**
 * A working directory the session can vouch for. [pane] marks a multiplexer pane's directory; [key] changes
 * whenever the directory or the pane it belongs to changes, including the server, session and client it was
 * observed through. [ready] is false while the pane's directory is known but cannot vouch for the screen right
 * now: the window has other panes, the pane shows a mode such as scrollback, or a program other than a shell
 * (possibly a login elsewhere) runs in it. [observed] is the observation a pane directory comes from, kept for
 * checking it again with a new read before acting.
 */
data class TerminalDirectory(
    val path: String,
    val pane: Boolean,
    val key: String = path,
    val ready: Boolean = true,
    val observed: TmuxPaneSnapshot? = null,
) {
    companion object {
        /**
         * The session's own shell reports its directory at each prompt; the paths come from those reports, so
         * this only says that the reports may be used.
         */
        fun reports(path: String) = TerminalDirectory(path, pane = false, key = REPORTS_KEY)
        private const val REPORTS_KEY = "\u0000reports"

        /** The directory of an observed pane, or null when it reports none that is absolute. */
        fun pane(observed: TmuxPaneSnapshot): TerminalDirectory? {
            val path = observed.pane.path?.takeIf { it.startsWith('/') && !it.startsWith("//") } ?: return null
            return TerminalDirectory(path, pane = true, key = paneKey(observed, path), ready = observed.pane.vouchesForOutput,
                observed = observed)
        }

        /**
         * The key a pane directory may anchor output under, or null when the observation cannot vouch for the
         * screen. Computed the same way wherever the observation is seen.
         */
        fun usablePaneKey(observed: TmuxPaneSnapshot?): String? = observed?.let(::pane)?.takeIf { it.ready }?.key

        private fun paneKey(observed: TmuxPaneSnapshot, path: String): String {
            val binding = observed.binding
            return listOf(binding.scope, binding.server, binding.session.id, binding.session.created, binding.owner,
                binding.client, observed.pane.id, path).joinToString("\u0000")
        }
    }
}

/** Evidence from outside the screen grid that a recognition may use. */
internal data class SelectionEvidence(
    val directories: List<DirectoryEvidence> = emptyList(),
    /** Reserved for a pane's own logical lines; nothing supplies them yet. */
    val paneLines: PaneLines? = null,
    /** Where [directories] came from, for confirming it again before acting. */
    val source: TerminalDirectory? = null,
    /** The pane anchor [directories] were measured from, which must still hold when acting. */
    val anchor: Any? = null,
)

/**
 * Where on screen output under a directory begins: the cursor position when the directory was seen. A null
 * [key] marks a report from another machine: it vouches for nothing, not even for the output before it.
 */
internal class DirectoryAnchor(
    val key: String?,
    private val emulator: TerminalEmulator,
    private val row: Int,
    private val shift: Long,
    private val generation: Long,
    private val alternate: Boolean,
) {
    /** The anchor's current row, or null once the screen it was taken on is gone or rebuilt. */
    fun row(current: TerminalEmulator): Int? {
        if (current !== emulator || current.isAlternateBufferActive != alternate ||
            current.screen.historyGeneration != generation) return null
        val moved = current.screen.historyShift - shift
        return if (moved < 0 || moved > Int.MAX_VALUE) null else (row - moved).toInt()
    }

    companion object {
        fun at(key: String?, emulator: TerminalEmulator) = DirectoryAnchor(
            key, emulator, emulator.cursorRow, emulator.screen.historyShift, emulator.screen.historyGeneration,
            emulator.isAlternateBufferActive,
        )
    }
}

/** One address the link menu can act on, including its exact per-row grid spans. */
internal data class LinkChoice(
    val url: String,
    val forward: ForwardEndpoint?,
    val actions: List<TextAction>,
    val spans: List<GridSpan>,
)

/** Flat triples `[row, startCol, endColInclusive, ...]` for [com.termux.view.TerminalRenderer]. */
internal fun List<GridSpan>.toRowSpans(): IntArray {
    val out = IntArray(size * 3)
    forEachIndexed { index, span ->
        val base = index * 3
        out[base] = span.row
        out[base + 1] = span.startCol
        out[base + 2] = (span.endCol - 1).coerceAtLeast(span.startCol)
    }
    return out
}

/**
 * The whole recognized address first; when its rows were joined by inference, also at most two shorter ones (up
 * to the last row filled to the edge, then the first row), so the user picks with the full text in view.
 */
internal val TextHit.linkChoices: List<LinkChoice>
    get() {
        val whole = url ?: return emptyList()
        return listOf(LinkChoice(whole, forward, actions, spans)) +
            candidates.map { LinkChoice(it.url, it.forward, it.actions, it.spans) }
    }

/** Whether the user must explicitly confirm or choose before external open/share. */
internal val TextHit.needsChoice: Boolean get() = url != null && (inferred || mayBeCut || needsConfirm)

object TerminalLinks {
    /** 取触点周围的屏幕快照，识别该格的选区和可用动作。 */
    internal fun hit(
        emulator: TerminalEmulator, col: Int, row: Int, session: String, binding: Long, caps: SelectionCaps,
        evidence: SelectionEvidence = SelectionEvidence(),
    ): TextHit? {
        val snapshot = emulator.textSnapshot(col, row) ?: return null
        return recognizeSelection(snapshot.toCore(session, binding, evidence.directories, evidence.paneLines), caps)
    }
}

/** 执行动作前按滚屏位移复核选区位置、目标和当前会话能力。 */
internal class ContentSelection(
    private val emulator: TerminalEmulator,
    private val col: Int,
    private var row: Int,
    initial: TextHit,
    private var caps: SelectionCaps,
    evidence: SelectionEvidence = SelectionEvidence(),
) {
    /** The outside evidence this selection was recognized with. */
    var evidence = evidence
        private set

    var hit = initial
        private set

    private var consumed = false

    fun consume() { consumed = true }

    fun refresh(
        current: TerminalEmulator?, session: String?, binding: Long, capabilities: SelectionCaps,
        currentEvidence: SelectionEvidence = SelectionEvidence(),
    ): Boolean {
        val stamp = hit.stamp
        if (consumed || current !== emulator || session != stamp.sessionId || binding != stamp.binding ||
            emulator.screenEpoch != stamp.screenEpoch || emulator.isAlternateBufferActive != stamp.alternate ||
            emulator.screen.historyGeneration != stamp.generation) return false
        val delta = emulator.screen.historyShift - stamp.shift
        if (delta < 0 || delta > Int.MAX_VALUE) return false
        if (delta == 0L && emulator.contentVersion == stamp.version && caps == capabilities && evidence == currentEvidence) return true
        val shifted = row.toLong() - delta
        if (shifted < -emulator.screen.activeTranscriptRows || shifted >= emulator.mRows) return false
        val next = TerminalLinks.hit(emulator, col, shifted.toInt(), session, binding, capabilities, currentEvidence) ?: return false
        fun spansShifted(oldSpans: List<GridSpan>, newSpans: List<GridSpan>): Boolean =
            oldSpans.size == newSpans.size && oldSpans.zip(newSpans).all { (old, new) ->
                old.row.toLong() - delta == new.row.toLong() && old.startCol == new.startCol && old.endCol == new.endCol
            }
        if (next.entity != hit.entity || next.path != hit.path || next.url != hit.url || next.copyText != hit.copyText || next.forward != hit.forward ||
            next.actions != hit.actions ||
            next.inferred != hit.inferred || next.mayBeCut != hit.mayBeCut || next.needsConfirm != hit.needsConfirm ||
            next.joins != hit.joins ||
            next.candidates.size != hit.candidates.size ||
            hit.candidates.zip(next.candidates).any { (old, new) ->
                old.url != new.url || old.forward != new.forward || old.actions != new.actions || !spansShifted(old.spans, new.spans)
            } ||
            !spansShifted(hit.spans, next.spans)) return false
        row = shifted.toInt()
        caps = capabilities
        evidence = currentEvidence
        hit = next
        return true
    }
}
