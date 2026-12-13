package com.briqt.moke.terminal.attach

import com.briqt.moke.terminal.TermSession
import com.briqt.moke.terminal.TmuxBinding
import com.briqt.moke.terminal.TmuxIntent
import com.briqt.moke.terminal.TmuxPaneSnapshot

/** Repeated observations of the same pane are fine. Losing it and coming back is a new input context. */
internal class AttachmentPanes {
    private var current: Pair<TmuxBinding, String>? = null
    private var revision = 0L

    @Synchronized
    fun observe(pane: TmuxPaneSnapshot?): Long {
        val next = pane?.let { it.binding to it.pane.id }
        if (current != next) {
            current = next
            revision++
        }
        return revision
    }
}

internal data class AttachmentInput(val count: Long, val paneRevision: Long, val managed: Boolean)

internal fun TermSession.attachmentInput(): AttachmentInput? {
    val state = tmuxState.value
    val pane = state.currentPane?.takeIf { it.binding.scope == scopeKey }
    val managed = tmuxIntent != TmuxIntent.None || state.lastBinding != null || state.currentBinding != null
    if (state.targetChanged || (managed && pane == null)) return null
    return AttachmentInput(userInputCount, attachmentPanes.observe(pane), managed)
}
