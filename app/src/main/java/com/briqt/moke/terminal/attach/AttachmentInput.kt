package com.briqt.moke.terminal.attach

import com.briqt.moke.terminal.TermSession
import com.briqt.moke.terminal.TmuxBinding
import com.briqt.moke.terminal.TmuxIntent
import com.briqt.moke.terminal.TmuxPaneSnapshot

/** Repeated observations of the same pane are fine. Losing it and coming back is a new input context. */
internal class AttachmentInputTracker(intended: Boolean = false, private val changed: (Long) -> Unit = {}) {
    private var current: Pair<TmuxBinding, String>? = null
    private var revision = 0L
    private var missing = intended
    private var changedTarget = false
    private var blocked = false

    private inline fun <T> update(block: () -> T): T {
        val (result, notify) = synchronized(this) {
            val before = revision
            val result = block()
            result to revision.takeIf { it != before }
        }
        notify?.let(changed)
        return result
    }

    fun setBlocked(value: Boolean) = update {
        if (value && !blocked) revision++
        blocked = value
    }

    fun capture(count: Long, pane: TmuxPaneSnapshot?): AttachmentInput? = update {
        if (blocked) null else AttachmentInput(count, observeLocked(pane), pane != null)
    }

    fun observe(pane: TmuxPaneSnapshot?, managed: Boolean = false, targetChanged: Boolean = false): Long =
        update { observeLocked(pane, managed && pane == null, targetChanged) }

    private fun observeLocked(pane: TmuxPaneSnapshot?, absent: Boolean = false, targetChanged: Boolean = false): Long {
        val next = pane?.let { it.binding to it.pane.id }
        if (current != next || missing != absent || changedTarget != targetChanged) {
            current = next
            missing = absent
            changedTarget = targetChanged
            revision++
        }
        return revision
    }
}

internal data class AttachmentInput(val count: Long, val revision: Long, val managed: Boolean)

internal fun TermSession.attachmentInput(): AttachmentInput? {
    val state = tmuxState.value
    val pane = state.currentPane?.takeIf { it.binding.scope == scopeKey }
    val managed = tmuxIntent != TmuxIntent.None || state.lastBinding != null || state.currentBinding != null
    if (state.targetChanged || (managed && pane == null)) return null
    return attachmentInputTracker.capture(userInputCount, pane)
}
