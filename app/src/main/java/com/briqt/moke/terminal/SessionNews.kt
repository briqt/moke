package com.briqt.moke.terminal

import androidx.annotation.StringRes
import com.briqt.moke.R
import com.briqt.moke.core.uniffi.ProgramNeed
import com.briqt.moke.core.uniffi.ProgramState
import com.briqt.moke.core.uniffi.ProgramStatus

enum class SessionMark { WANTED, WORKING, DONE, FAILED }

/** What the programs in a session have to say, in their own [words] or else as a [label]. */
internal data class SessionNews(
    val mark: SessionMark? = null,
    val words: String? = null,
    @StringRes val label: Int? = null,
    /** When it began, by the clock that also runs while the device sleeps, if that is worth telling. */
    val since: Long? = null,
    val percent: Int? = null,
)

/**
 * A program that reports its state is the only one listened to: then a bell adds nothing. What goes away and when is
 * decided by the kernel for a report, and by [SessionManager.seen] for a bell.
 */
internal fun sessionNews(program: ProgramStatus?, percent: UByte?, attention: Attention?): SessionNews {
    val words = program?.message?.ifEmpty { null }
    return when (program?.state) {
        ProgramState.BLOCKED -> SessionNews(SessionMark.WANTED, words, when (program.need) {
            ProgramNeed.PERMISSION -> R.string.session_waits_permission
            ProgramNeed.ANSWER -> R.string.session_waits_answer
            ProgramNeed.LOGIN -> R.string.session_waits_login
            null -> R.string.session_needs_you
        })
        ProgramState.WORKING -> SessionNews(SessionMark.WORKING, percent = percent?.toInt())
        ProgramState.DONE -> SessionNews(SessionMark.DONE, label = R.string.session_done, since = program.sinceMs.toLong())
        ProgramState.FAILED -> SessionNews(SessionMark.FAILED, words, R.string.session_failed, program.sinceMs.toLong())
        // How far something is says nothing of whether it goes on.
        ProgramState.IDLE -> SessionNews(percent = percent?.toInt())
        null -> if (attention != null) SessionNews(SessionMark.WANTED, attention.words, R.string.session_bell)
        else SessionNews(percent = percent?.toInt())
    }
}
