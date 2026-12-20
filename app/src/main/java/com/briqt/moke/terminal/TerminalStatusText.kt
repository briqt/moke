package com.briqt.moke.terminal

import android.content.Context
import com.briqt.moke.R
import com.briqt.moke.localized

/**
 * Localized status lines written into the terminal screen.
 * Resolved on each call so in-app language changes take effect immediately.
 */
object TerminalStatusText {
    fun connectFailed(context: Context, reason: String): String {
        val generic = context.localized(R.string.session_connect_failed)
        return if (reason.isBlank() || reason == generic) generic
        else context.localized(R.string.term_connect_failed, reason)
    }

    fun sessionEnded(context: Context, exitCode: Int): String = when {
        exitCode > 0 -> context.localized(R.string.term_session_ended_code, exitCode)
        exitCode < 0 -> context.localized(R.string.term_session_ended_signal, -exitCode)
        else -> context.localized(R.string.term_session_ended)
    }
}
