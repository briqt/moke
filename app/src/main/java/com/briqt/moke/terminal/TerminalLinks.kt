package com.briqt.moke.terminal

import com.briqt.moke.core.uniffi.DirectoryEvidence
import com.briqt.moke.core.uniffi.ForwardEndpoint
import com.briqt.moke.core.uniffi.GridSpan
import com.briqt.moke.core.uniffi.PaneLines
import com.briqt.moke.core.uniffi.SelectionCaps
import com.briqt.moke.core.uniffi.TextAction
import com.briqt.moke.core.uniffi.TextHit
import com.briqt.moke.core.uniffi.VtEvidence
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
) {
    /** The anchor's current row, or null once the screen it was taken on is gone or rebuilt. */
    fun row(current: TerminalEngine): Int? {
        if (current !== emulator || current.isAlternateBufferActive != alternate ||
            current.screen.historyGeneration != generation) return null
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

    fun barrier() = DirectoryAnchor(null, emulator, row, shift, generation, alternate)

    companion object {
        fun at(key: String?, emulator: TerminalEngine) = DirectoryAnchor(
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
        if (emulator is KernelScreen) {
            if (emulator.id != session || (recheck != null && recheck() != evidence)) return null
            return emulator.cached(col,row,caps,evidence)?.takeIf { it.stamp.binding == binding }
        }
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
    private val emulator: TerminalEngine,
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
        current: TerminalEngine?, session: String?, binding: Long, capabilities: SelectionCaps,
        currentEvidence: SelectionEvidence = SelectionEvidence(),
        recheck: (() -> SelectionEvidence?)? = null,
    ): Boolean {
        val stamp = hit.stamp
        if (consumed || current !== emulator || session != stamp.sessionId || binding != stamp.binding ||
            emulator.screenEpoch != stamp.screenEpoch || emulator.isAlternateBufferActive != stamp.alternate ||
            emulator.screen.historyGeneration != stamp.generation) return false
        val delta = emulator.screen.historyShift - stamp.shift
        if (delta < 0 || delta > Int.MAX_VALUE) return false
        val shifted = row.toLong() - delta
        if (shifted < -emulator.screen.activeTranscriptRows || shifted >= emulator.rows) return false
        val next = TerminalLinks.hit(emulator, col, shifted.toInt(), session, binding, capabilities, currentEvidence, recheck) ?: return false
        if (!hit.sameTarget(next, delta)) return false
        row = shifted.toInt()
        caps = capabilities
        evidence = currentEvidence
        hit = next
        return true
    }
}

/** Whether [next], recognized [delta] rows of scrolling later, names the same target at the same cells. */
internal fun TextHit.sameTarget(next: TextHit, delta: Long): Boolean {
    fun shifted(old: List<GridSpan>, new: List<GridSpan>): Boolean =
        old.size == new.size && old.zip(new).all { (a, b) ->
            a.row.toLong() - delta == b.row.toLong() && a.startCol == b.startCol && a.endCol == b.endCol
        }
    return next.entity == entity && next.path == path && next.url == url && next.copyText == copyText &&
        next.forward == forward && next.actions == actions && next.inferred == inferred &&
        next.mayBeCut == mayBeCut && next.needsConfirm == needsConfirm && next.joins == joins &&
        next.candidates.size == candidates.size &&
        candidates.zip(next.candidates).all { (a, b) ->
            a.url == b.url && a.forward == b.forward && a.actions == b.actions && shifted(a.spans, b.spans)
        } &&
        shifted(spans, next.spans)
}

private fun Int.up(delta: Long): Int =
    if (this == Int.MAX_VALUE || this == Int.MIN_VALUE) this else (this - delta).toInt()

/** The same hit described [delta] rows of scrolling later. */
internal fun TextHit.translated(delta: Long, version: Long = stamp.version): TextHit {
    if (delta == 0L && version == stamp.version) return this
    fun List<GridSpan>.up() = map { it.copy(row = it.row.up(delta)) }
    return copy(
        stamp = stamp.copy(shift = stamp.shift + delta, version = version),
        spans = spans.up(),
        candidates = candidates.map { it.copy(spans = it.spans.up()) },
    )
}

/** The same evidence described [delta] rows of scrolling later. Open bounds stay open. */
internal fun SelectionEvidence.translated(delta: Long): SelectionEvidence =
    if (delta == 0L) this else copy(
        directories = directories.map { it.copy(fromRow = it.fromRow.up(delta), untilRow = it.untilRow.up(delta)) },
        paneLines = paneLines?.let { it.copy(topRow = it.topRow.up(delta)) },
    )

/** How a hit recognized on one confirmed frame carries over to a later one. */
internal sealed interface HitFollow {
    /** Proven unchanged on the later frame, described in its coordinates. */
    class Same(val hit: TextHit) : HitFollow
    /** The text around it may have changed. Only a new recognition [delta] rows further on can tell. */
    class Recheck(val delta: Long) : HitFollow
    /** Not the same object: another screen or layout, or its cells have left the history. */
    data object Lost : HitFollow
}

/**
 * Carries [hit], recognized on [from], over to the later frame [to]. Coordinates follow the scroll
 * offset only within one screen, layout and history generation, where rows already in the history no
 * longer change. A target is proven unchanged when its rows and the row on either side, which decide
 * where it starts and ends, hold the same cells and links. An address that continues by inference or
 * may be cut at its end depends on rows further away and always needs a new recognition, as does any
 * target whose surroundings changed or are out of either frame.
 */
internal fun followHit(hit: TextHit, from: VtFrame, to: VtFrame): HitFollow {
    val delta = to.scrolledSince(from) ?: return HitFollow.Lost
    if (hit.spans.isEmpty() || hit.spans.any { !to.hasRow(it.row - delta) }) return HitFollow.Lost
    val same = from.stamp.textVersion == to.stamp.textVersion || !hit.inferred && !hit.mayBeCut &&
        to.keeps(from, hit.spans.minOf { it.row } - 1L..hit.spans.maxOf { it.row } + 1L, delta)
    return if (same) HitFollow.Same(hit.translated(delta, to.stamp.textVersion)) else HitFollow.Recheck(delta)
}
