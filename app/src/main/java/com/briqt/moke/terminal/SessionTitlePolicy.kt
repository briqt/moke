package com.briqt.moke.terminal

import com.briqt.moke.core.uniffi.SessionTitleEntry
import com.briqt.moke.core.uniffi.sessionAutomaticPrefix
import com.briqt.moke.core.uniffi.sessionAutomaticTitle
import com.briqt.moke.core.uniffi.sessionDisplayTitle
import com.briqt.moke.core.uniffi.sessionDisplayTitles
import com.briqt.moke.core.uniffi.sessionInheritTitles
import com.briqt.moke.core.uniffi.sessionMainTitle
import com.briqt.moke.core.uniffi.sessionNextCopyMark
import com.briqt.moke.core.uniffi.sessionOscTitle
import com.briqt.moke.core.uniffi.sessionSameTarget
import com.briqt.moke.core.uniffi.sessionTitleFallback
import com.briqt.moke.core.uniffi.sessionTitlePreview
import com.briqt.moke.core.uniffi.sessionUserValue
import com.briqt.moke.core.uniffi.SessionTitleOverrides as CoreOverrides

// type: session title policy, decided in the core

internal data class SessionTitleOverrides(val prefix: String?, val title: String?)

internal object SessionTitlePolicy {
    fun userValue(value: String?): String? = sessionUserValue(value?.coreText())

    fun sameTarget(source: TmuxScope?, target: TmuxScope, sourceTargetChanged: Boolean = false): Boolean =
        sessionSameTarget(source?.core(), target.core(), sourceTargetChanged)

    fun inherit(source: SessionTitleOverrides?, sameTarget: Boolean): SessionTitleOverrides =
        sessionInheritTitles(source?.let { CoreOverrides(it.prefix?.coreText(), it.title?.coreText()) }, sameTarget)
            .let { SessionTitleOverrides(it.prefix, it.title) }

    /** A terminal title that is not well-formed UTF-16 is never safe. */
    fun oscTitle(useMosh: Boolean, raw: String): String =
        if (wellFormedUtf16(raw)) sessionOscTitle(useMosh, raw) else ""

    fun automaticPrefix(scope: TmuxScope, state: TmuxUiState, alive: Boolean): String =
        sessionAutomaticPrefix(scope.core(), state.core(), alive)

    fun fallback(hostLabel: String, directory: SessionDirectory?): String =
        sessionTitleFallback(hostLabel.coreText(), directory?.targetLabel?.coreText(), directory?.path?.coreText())

    fun automaticTitle(useMosh: Boolean, paneTitle: String?, osc: String, fallback: String): String {
        // Only the title that decides is checked; an unsafe one shows the fallback.
        if (!wellFormedUtf16(paneTitle ?: osc)) return fallback
        return sessionAutomaticTitle(useMosh, paneTitle, if (paneTitle == null) osc else "") ?: fallback
    }

    fun mainTitle(automatic: String, custom: String?, mark: String?, hasCollision: Boolean): String =
        sessionMainTitle(automatic.coreText(), custom?.coreText(), mark?.coreText(), hasCollision)

    fun display(prefix: String?, title: String?, automaticPrefix: String, automaticTitle: String,
                mark: String? = null, hasCollision: Boolean = false): String =
        sessionDisplayTitle(prefix?.coreText(), title?.coreText(), automaticPrefix.coreText(), automaticTitle.coreText(),
            mark?.coreText(), hasCollision)

    /** Display titles for all live sessions, in order; equal main titles of one target collide. */
    fun displayTitles(entries: List<SessionTitleEntry>): List<String> = sessionDisplayTitles(entries.map {
        SessionTitleEntry(it.targetStamp.coreText(), it.customPrefix?.coreText(), it.customTitle?.coreText(),
            it.automaticPrefix.coreText(), it.automaticTitle.coreText(), it.copyMark?.coreText())
    })

    /** The next free `(n)` copy mark among one host's sessions. */
    fun nextCopyMark(marks: List<String?>): String = sessionNextCopyMark(marks.map { it?.coreText() })

    /** The title editor preview, trimmed as saving does. */
    fun preview(prefix: String, title: String, automaticPrefix: String, automaticTitle: String): String =
        sessionTitlePreview(prefix.coreText(), title.coreText(), automaticPrefix.coreText(), automaticTitle.coreText())
}
