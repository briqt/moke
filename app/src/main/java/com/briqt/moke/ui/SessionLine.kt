package com.briqt.moke.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.ui.res.stringResource
import com.briqt.moke.R
import com.briqt.moke.terminal.SessionDirectory
import com.briqt.moke.terminal.SessionTitlePolicy
import com.briqt.moke.terminal.TermSession

/**
 * The second line of a session's row: its host, what it has to say or else where it is, and how it is connected if not
 * over SSH. What the [header] of its group or the [title] says already is left out. Null when nothing is left to say.
 */
internal fun sessionLine(
    host: String,
    title: String,
    header: String?,
    directory: SessionDirectory?,
    status: String?,
    protocol: String?,
): String? {
    // How a header and a title that nobody set name the directory.
    val place = SessionTitlePolicy.fallback(host, directory)
    val titled = title == host || title == place && directory?.targetLabel == host
    return listOfNotNull(
        host.takeUnless { titled || header == host },
        status ?: directory?.path?.takeUnless { place == header || place == title },
        protocol,
    ).joinToString(" · ").ifEmpty { null }
}

/** What a row says of its session, if anything: how it ended, or else what its program wants. */
@Composable
internal fun sessionStatus(ts: TermSession): String? {
    val alive by ts.alive.collectAsState()
    val connectFailed by ts.connectFailed.collectAsState()
    val disconnected by ts.disconnected.collectAsState()
    val attention by ts.attention.collectAsState()
    return when {
        connectFailed -> stringResource(R.string.session_connect_failed)
        disconnected -> stringResource(R.string.session_disconnected_short)
        !alive -> stringResource(R.string.session_ended_short)
        else -> attention?.let { it.words ?: stringResource(R.string.session_bell) }
    }
}

/** Whether one of these wants the user. */
@Composable
internal fun List<TermSession>.wantAttention(): Boolean =
    map { ts -> key(ts.id) { ts.attention.collectAsState().value } }.any { it != null }
