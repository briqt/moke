package com.briqt.moke.terminal

/** Where the view's coordinates stand. A scroll offset relates two of them only within one screen and layout. */
internal data class Basis(val shift: Long, val generation: Long, val screen: Long, val layout: Long, val alternate: Boolean)

/** A selected range or highlighted row spans (`[row, first, last, ...]`) in the view's coordinates [at]. */
internal data class Region(
    val y1: Int, val y2: Int, val x1: Int, val x2: Int, val spans: List<Int>?, val tap: Boolean, val at: Basis,
) {
    /** The same cells in the coordinates [to], or null when no scroll offset relates the two. */
    fun moved(to: Basis): Region? {
        val d = to.shift - at.shift
        if (to.copy(shift = at.shift) != at || d !in 0..Int.MAX_VALUE.toLong()) return null
        if (d == 0L) return this
        val n = d.toInt()
        return Region(y1 - n, y2 - n, x1, x2, spans?.mapIndexed { i, v -> if (i % 3 == 0) v - n else v }, tap, to)
    }

    /** The cells it covers in the coordinates of [frame], or null when the frame shows another screen or layout. */
    fun cells(frame: VtFrame): List<Cells>? {
        val s = frame.stamp
        if (s.historyGeneration != at.generation || s.screenEpoch != at.screen || s.layoutEpoch != at.layout ||
            s.alternate != at.alternate) return null
        val d = s.shift - at.shift
        return spans?.chunked(3)?.map { Cells(it[0] - d, it[1], it[2]) }
            ?: (y1..y2).map { Cells(it - d, if (it == y1) x1 else 0, if (it == y2) x2 else Int.MAX_VALUE) }
    }
}

/** Whether [a] and [b] cover the same cells, possibly described before and after scrolling. */
internal fun same(a: Region?, b: Region?) = if (a == null || b == null) a === b else b.moved(a.at) == a

/**
 * The selection or highlight a view asks for, and what the session holds for it. Main thread only.
 *
 * A region belongs to the frame drawn when the view asked for it. It stays wanted only while every later
 * confirmed frame shows the same cells, so it is never applied to, copied from or kept on text that
 * replaced them. Its copy text is read once on a frame that proves it and is kept by the same proof.
 */
internal class SelectionTrack {
    /** What the view asks for, in its coordinates. */
    var wanted: Region? = null
        private set
    /** The newest confirmed frame proven to show [wanted]'s original cells, or null when that is unproven. */
    private var proof: VtFrame? = null
    /** What the session holds, as far as it has acknowledged. Overlays it never acknowledged remain until replaced. */
    var held: Region? = null
        private set
    /** An overlay request is in flight. */
    var sending = false
    private var text: String? = null

    private fun carries(region: Region, from: VtFrame, to: VtFrame): Boolean {
        val delta = to.scrolledSince(from) ?: return false
        val cells = region.cells(from) ?: return false
        return to.keeps(from, cells, delta)
    }

    /**
     * The view asks for [region], made on the drawn frame [shown] while [base] is the newest confirmed
     * frame. False when a new region cannot be proven on [base].
     */
    fun want(region: Region?, shown: VtFrame?, base: VtFrame?): Boolean {
        if (same(region, wanted)) return true
        wanted = region
        // Text read for an earlier request belongs to its own proof, even over the same cells.
        text = null
        val from = shown ?: base
        proof = if (region == null || from == null || base == null) null
            else base.takeIf { from === base || carries(region, from, base) }
        return region == null || proof != null
    }

    /** [image] replaces [prior] as the confirmed frame. False when the wanted cells are lost on it. */
    fun publish(prior: VtFrame?, image: VtFrame): Boolean {
        val region = wanted ?: return true
        val from = proof ?: return true
        proof = image.takeIf { from === prior && carries(region, from, image) }
        return proof != null
    }

    /** The session refused [wanted]: it is not offered again until the view asks for another region. */
    fun refuse() {
        proof = null
    }

    /** The overlay the session should hold: the wanted region while it is proven, otherwise none. */
    fun desired(): Region? = wanted?.takeIf { proof != null }
    fun due() = !sending && !same(desired(), held)
    fun applied(region: Region?) {
        if (!same(region, held)) text = null
        held = region
    }

    /** A held range proven on [frame] still lacks its copy text. */
    fun needsText(frame: VtFrame?): Region? =
        desired()?.takeIf { it.spans == null && text == null && proof === frame && same(it, held) }

    /** [text] was read for [region] on [frame], the newest proven frame. */
    fun read(region: Region, text: String, frame: VtFrame) {
        if (proof === frame && same(region, desired()) && same(region, held)) this.text = text
    }

    /** The copy text of [asked], while it is the proven region the session holds. */
    fun text(asked: Region): String = if (same(asked, desired()) && same(asked, held)) text.orEmpty() else ""

    /** The session dropped every overlay of this view. */
    fun detached() {
        wanted = null
        proof = null
        held = null
        text = null
        sending = false
    }
}
