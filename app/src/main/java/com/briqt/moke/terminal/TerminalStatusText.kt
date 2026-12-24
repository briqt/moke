package com.briqt.moke.terminal

import android.content.Context
import com.briqt.moke.R
import com.briqt.moke.localized

/**
 * Localized status lines written into the terminal screen.
 * Resolved on each call so in-app language changes take effect immediately.
 */
object TerminalStatusText {
    /** The lines a new terminal starts with: where it goes, then what it goes through. */
    fun connecting(context: Context, target: String, jump: String?, network: String?): String = listOfNotNull(
        target,
        jump?.let { context.localized(R.string.ssh_via_jump, it) },
        network?.let { context.localized(R.string.net_via, it) },
        // Names come from the settings and must not control the terminal.
    ).joinToString("\r\n") { line -> line.filterNot(Char::isISOControl) }

    /** Where a secure shell goes, also the one that starts mosh. */
    fun connectingTo(context: Context, username: String, host: String, port: Int): String =
        context.localized(R.string.ssh_connecting, buildString {
            if (username.isNotBlank()) append(username).append('@')
            append(host)
            if (port != 22) append(':').append(port)
        })

    fun connectFailed(context: Context, reason: String): String {
        val generic = context.localized(R.string.session_connect_failed)
        return if (reason.isBlank() || reason == generic) generic
        else context.localized(R.string.term_connect_failed, reason)
    }

    fun sessionEnded(context: Context, exitCode: Int): String =
        if (exitCode == 0) context.localized(R.string.term_session_ended)
        else context.localized(R.string.term_session_ended_code, exitCode)
}
