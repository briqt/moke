package com.briqt.moke.ui

import android.icu.text.RelativeDateTimeFormatter
import android.icu.text.RelativeDateTimeFormatter.Direction
import android.icu.text.RelativeDateTimeFormatter.RelativeUnit
import android.os.SystemClock
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import com.briqt.moke.R
import com.briqt.moke.core.uniffi.ProgramState
import com.briqt.moke.terminal.SessionDirectory
import com.briqt.moke.terminal.SessionMark
import com.briqt.moke.terminal.SessionTitlePolicy
import com.briqt.moke.terminal.TermSession
import com.briqt.moke.terminal.sessionNews
import java.text.NumberFormat
import java.util.Locale
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.transform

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

/** What a row shows of its session: how it ended, or else what goes on in it. */
internal data class RowStatus(val text: String?, val mark: SessionMark? = null)

@Composable
internal fun sessionStatus(ts: TermSession): RowStatus {
    val alive by ts.alive.collectAsState()
    val connectFailed by ts.connectFailed.collectAsState()
    val disconnected by ts.disconnected.collectAsState()
    val program by ts.transport.program.collectAsState()
    val percent by ts.transport.percent.collectAsState()
    val attention by ts.attention.collectAsState()
    if (connectFailed) return RowStatus(stringResource(R.string.session_connect_failed))
    if (disconnected) return RowStatus(stringResource(R.string.session_disconnected_short))
    if (!alive) return RowStatus(stringResource(R.string.session_ended_short))
    val news = sessionNews(program, percent, attention)
    val locale = LocalConfiguration.current.locales[0]
    val text = news.words
        ?: news.label?.let { listOfNotNull(stringResource(it), news.since?.let { since -> timeSince(since, locale) }).joinToString(" · ") }
        ?: news.percent?.let { NumberFormat.getPercentInstance(locale).format(it / 100.0) }
    return RowStatus(text, news.mark)
}

/** How long ago [since] was, kept up to date while it is on show. Null within the first minute. */
@Composable
private fun timeSince(since: Long, locale: Locale): String? {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    fun passed() = (SystemClock.elapsedRealtime() - since).coerceAtLeast(0)
    var minutes by remember(since) { mutableLongStateOf(passed() / 60_000) }
    LaunchedEffect(since, lifecycle) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            while (true) {
                minutes = passed() / 60_000
                delay(60_000 - passed() % 60_000)
            }
        }
    }
    return remember(minutes, locale) { ago(minutes, locale) }
}

internal fun ago(minutes: Long, locale: Locale): String? {
    val (count, unit) = when {
        minutes < 1 -> return null
        minutes < 60 -> minutes to RelativeUnit.MINUTES
        minutes < 24 * 60 -> minutes / 60 to RelativeUnit.HOURS
        else -> minutes / (24 * 60) to RelativeUnit.DAYS
    }
    return RelativeDateTimeFormatter.getInstance(locale).format(count.toDouble(), Direction.LAST, unit)
}

/** No more than one a second. A program may change its title several times in that. */
internal fun Flow<String>.paced(pause: suspend () -> Unit = { delay(1_000) }): Flow<String> = conflate().transform { emit(it); pause() }

/** Whether one of these wants the user. */
@Composable
internal fun List<TermSession>.wantAttention(): Boolean = map { ts ->
    key(ts.id) { ts.attention.collectAsState().value != null || ts.transport.program.collectAsState().value?.state == ProgramState.BLOCKED }
}.any { it }
