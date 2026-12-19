package com.briqt.moke.terminal

import com.briqt.moke.core.uniffi.DirectoryEvidence
import com.briqt.moke.core.uniffi.ForwardEndpoint
import com.briqt.moke.core.uniffi.GridSpan
import com.briqt.moke.core.uniffi.PaneLines
import com.briqt.moke.core.uniffi.SelectionCaps
import com.briqt.moke.core.uniffi.TextAction
import com.briqt.moke.core.uniffi.TextHit
import com.briqt.moke.core.uniffi.VtBasis
import com.briqt.moke.core.uniffi.VtEvidence
import com.briqt.moke.core.uniffi.VtGridAnchor
import com.briqt.moke.core.uniffi.VtLink
import com.termux.terminal.TerminalEngine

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
    /** The grid basis the rows of [directories] and [paneLines] were computed in, for engine-held selections. */
    val basis: VtBasis? = null,
)

/**
 * Where on screen output under a directory begins: the cursor position when the directory was seen. A null
 * [key] marks a report from another machine: it vouches for nothing, not even for the output before it.
 */
internal class DirectoryAnchor(
    val key: String?,
    private val emulator: TerminalEngine,
    private val row: Int,
    private val shift: Long,
    private val generation: Long,
    val alternate: Boolean,
    private val screenEpoch: Long,
) {
    /** The anchor's current row, or null once the screen it was taken on is gone or rebuilt. */
    fun row(current: TerminalEngine): Int? {
        if (current !== emulator || current.isAlternateBufferActive != alternate ||
            current.screen.historyGeneration != generation || current.screenEpoch != screenEpoch) return null
        val moved = current.screen.historyShift - shift
        if (moved < 0 || moved > Int.MAX_VALUE) return null
        val translated = row - moved
        if (translated < -current.screen.activeTranscriptRows) return null
        return translated.toInt()
    }

    fun atReport(other: DirectoryAnchor): Int? {
        if (emulator !== other.emulator || alternate != other.alternate || generation != other.generation) return null
        val delta = other.shift - shift
        return if (delta in 0..Int.MAX_VALUE.toLong()) (row - delta).toInt() else null
    }

    fun barrier() = DirectoryAnchor(null, emulator, row, shift, generation, alternate, screenEpoch)

    companion object {
        fun at(key: String?, emulator: TerminalEngine) = DirectoryAnchor(
            key, emulator, emulator.cursorRow, emulator.screen.historyShift, emulator.screen.historyGeneration,
            emulator.isAlternateBufferActive, emulator.screenEpoch,
        )

        /**
         * Whether a sample requested on screen ([alternate], [screenEpoch], [generation]) may anchor: taken on that
         * screen, which is still the one shown. Scrolling in between is allowed.
         */
        fun sampleHolds(alternate: Boolean, screenEpoch: Long, generation: Long, sample: VtGridAnchor,
                        current: TerminalEngine): Boolean {
            val basis = sample.basis
            return basis.alternate == alternate && basis.screenEpoch == screenEpoch &&
                basis.historyGeneration == generation && current.isAlternateBufferActive == alternate &&
                current.screenEpoch == screenEpoch && current.screen.historyGeneration == generation
        }

        /** An anchor whose row and basis the engine sampled together. */
        fun sampled(key: String, emulator: TerminalEngine, sample: VtGridAnchor) = DirectoryAnchor(
            key, emulator, sample.row, sample.basis.shift, sample.basis.historyGeneration, sample.basis.alternate,
            sample.basis.screenEpoch,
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
 * Index `0` is always the primary recognized address used by the unified link action card; any shorter
 * inferred row-boundary prefixes returned by the recognizer follow for refresh equality and diagnostics.
 */
internal val TextHit.linkChoices: List<LinkChoice>
    get() {
        val whole = url ?: return emptyList()
        return listOf(LinkChoice(whole, forward, actions, spans)) +
            candidates.map { LinkChoice(it.url, it.forward, it.actions, it.spans) }
    }

object TerminalLinks {
    /** 取触点周围的屏幕快照，识别该格的选区和可用动作。 */
    internal fun hit(
        emulator: TerminalEngine, col: Int, row: Int, session: String, binding: Long, caps: SelectionCaps,
        evidence: SelectionEvidence = SelectionEvidence(),
        recheck: (() -> SelectionEvidence?)? = null,
    ): TextHit? {
        if (emulator !is VtEngine) return null
        return emulator.recognizeAt(col, row) { native, stamp, point ->
            if (session != stamp.sessionId || binding != stamp.binding) return@recognizeAt null
            val current = if (recheck == null) evidence else recheck() ?: return@recognizeAt null
            if (current != evidence) return@recognizeAt null
            val result = native.recognizeAt(stamp, point, caps, VtEvidence(current.directories, current.paneLines))
            val hit = result.hit ?: return@recognizeAt null
            when (val link = result.link) {
                VtLink.None -> hit
                VtLink.Unavailable -> hit.takeIf { it.url == null && it.actions == listOf(TextAction.COPY) }
                is VtLink.Complete -> hit.takeIf { it.url == link.target }
            }
        }
    }
}

/** 执行动作前按滚屏位移复核选区位置、目标和当前会话能力。 */
internal class ContentSelection(
    internal val emulator: TerminalEngine,
    private val col: Int,
    private var row: Int,
    initial: TextHit,
    private var caps: SelectionCaps,
    evidence: SelectionEvidence = SelectionEvidence(),
) {
    /** Set when the engine holds this selection: validity follows drawn frames, not new recognition. */
    internal var held: HeldSelection? = null
    /** The outside evidence this selection was recognized with. */
    var evidence = evidence
        private set

    var hit = initial
        private set

    private var consumed = false

    fun consume() { consumed = true }

    fun refresh(
        current: TerminalEngine?, session: String?, binding: Long, capabilities: SelectionCaps,
        currentEvidence: SelectionEvidence = SelectionEvidence(),
        recheck: (() -> SelectionEvidence?)? = null,
    ): Boolean {
        held?.let { return !consumed && current === emulator && binding == it.binding && !it.ended }
        val stamp = hit.stamp
        if (consumed || current !== emulator || session != stamp.sessionId || binding != stamp.binding ||
            emulator.screenEpoch != stamp.screenEpoch || emulator.isAlternateBufferActive != stamp.alternate ||
            emulator.screen.historyGeneration != stamp.generation) return false
        val delta = emulator.screen.historyShift - stamp.shift
        if (delta < 0 || delta > Int.MAX_VALUE) return false
        val shifted = row.toLong() - delta
        if (shifted < -emulator.screen.activeTranscriptRows || shifted >= emulator.rows) return false
        val next = TerminalLinks.hit(emulator, col, shifted.toInt(), session, binding, capabilities, currentEvidence, recheck) ?: return false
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

/** One engine sample for a pane observation ([key], [generation], [invalidation]) requested on a screen. */
internal data class PaneSampling(val key: String, val generation: Long, val invalidation: Long, val alternate: Boolean,
                                 val screenEpoch: Long, val history: Long)

internal enum class PaneStep { START, WAIT, SPENT }

/**
 * What republishing an observation does while [pending] is in flight: the same observation on the same screen waits
 * for it; on another screen the observation is spent, so it is never sampled again on a new basis; any other
 * observation starts its own sample.
 */
internal fun paneStep(pending: PaneSampling?, next: PaneSampling): PaneStep = when {
    pending == null || pending.key != next.key || pending.generation != next.generation ||
        pending.invalidation != next.invalidation -> PaneStep.START
    pending.alternate == next.alternate && pending.screenEpoch == next.screenEpoch && pending.history == next.history ->
        PaneStep.WAIT
    else -> PaneStep.SPENT
}
