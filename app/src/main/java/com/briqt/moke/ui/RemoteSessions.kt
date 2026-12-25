package com.briqt.moke.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.Stable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.briqt.moke.R
import com.briqt.moke.terminal.TermSession
import com.briqt.moke.terminal.TmuxIntent
import com.briqt.moke.terminal.TmuxPhase
import com.briqt.moke.terminal.TmuxPresence
import com.briqt.moke.terminal.TmuxScope
import com.briqt.moke.terminal.TmuxSession
import com.briqt.moke.terminal.TmuxSessionRef
import com.briqt.moke.terminal.TmuxUiState
import com.briqt.moke.terminal.ref
import com.briqt.moke.terminal.sameInstance
import com.briqt.moke.ui.theme.MokeIcons
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/** A session that is open here, as far as the sessions that go on at its host are concerned. */
internal data class RemoteViewer(
    val id: String,
    val host: String,
    val scope: TmuxScope,
    val alive: Boolean,
    val state: TmuxUiState,
    /** When [state] was last read. */
    val readAt: Long,
    /** The one it was opened for. */
    val wanted: TmuxSessionRef? = null,
) {
    /** The one it is in. Until it has a list, which tells, it is taken to be on its way to the one it was opened for. */
    val inside: TmuxSessionRef? get() = state.currentBinding?.session
        ?: wanted.takeIf { state.snapshot == null && !state.targetChanged && state.presence !is TmuxPresence.Ended }

    /** It was not seen in any since it was opened for one. Its list may be older than its terminal, so that only another look tells. */
    val unseen: Boolean get() = alive && wanted != null && state.snapshot != null && state.lastBinding == null

    /** Whether it can tell what else goes on there. In a plain shell it is not asked to. */
    val knows: Boolean get() = alive && state.phase == TmuxPhase.READY && !state.targetChanged &&
        state.currentBinding != null && state.snapshot?.verified == true
}

private fun RemoteViewer.beside(other: RemoteViewer) =
    host == other.host && scope.targetStamp == other.scope.targetStamp && scope.networkEpoch == other.scope.networkEpoch

/** Whether a choice made in this one can turn to the other one, instead of connecting once more. */
private fun RemoteViewer.reaches(other: RemoteViewer) =
    id == other.id || other.alive && beside(other) && !state.targetChanged && !other.state.targetChanged

/** Those that are in [row] of the list that [source] has. Another session may have the same name. */
internal fun List<RemoteViewer>.inside(source: RemoteViewer, row: TmuxSession): List<RemoteViewer> {
    val server = source.state.snapshot?.observation?.server ?: return emptyList()
    val ref = row.ref(server)
    return filter { it.alive && source.reaches(it) && it.inside?.sameInstance(ref) == true }
}

/** The others to look at once when a list of the place that the one with this [id] is connected to comes up. */
internal fun List<RemoteViewer>.toLookAt(id: String): List<RemoteViewer> {
    val from = firstOrNull { it.id == id } ?: return emptyList()
    return filter { it.id != id && it.unseen && from.reaches(it) }
}

/** What goes on at a host without being open here. */
internal data class RemoteSessions(
    /** Whose connection tells. */
    val source: String,
    /** All that are connected to the same place. */
    val viewers: Set<String>,
    val unopened: List<TmuxSession>,
    /** Why the last thing that was asked of it did not work. */
    val problem: String? = null,
)

/** Whose list to go by for the place that [viewer] is connected to: its own, or else the one that was read last. */
internal fun List<RemoteViewer>.teller(viewer: RemoteViewer): RemoteViewer? =
    viewer.takeIf { it.knows } ?: filter { it.knows && it.beside(viewer) }.maxByOrNull { it.readAt }

/** For each place that sessions are connected to. That of the one in [front] is told by it, if it can. */
internal fun remoteSessions(viewers: List<RemoteViewer>, front: String?): List<RemoteSessions> {
    val left = viewers.filterTo(mutableListOf()) { it.alive }
    return buildList {
        while (left.isNotEmpty()) {
            val there = left.filter { it.beside(left.first()) }
            left -= there
            val source = there.filter { it.knows }.let { all -> all.firstOrNull { it.id == front } ?: all.maxByOrNull { it.readAt } } ?: continue
            val unopened = source.state.sessions.filter { there.inside(source, it).isEmpty() }
            if (unopened.isNotEmpty()) add(RemoteSessions(source.id, there.mapTo(mutableSetOf()) { it.id }, unopened, source.state.message))
        }
    }
}

/** Where a row of the list is open already. */
internal data class RemotePlace(
    val here: Boolean = false,
    /** In front of the user, where choosing it only closes the list. */
    val front: Boolean = false,
    /** How many others are in it. */
    val elsewhere: Int = 0,
)

internal fun List<RemoteViewer>.place(source: RemoteViewer?, row: TmuxSession, front: String?): RemotePlace {
    val here = if (source == null) emptyList() else inside(source, row)
    // One that is on its way is not counted there yet.
    return RemotePlace(here.isNotEmpty(), here.any { it.id == front }, (row.clients - here.count { it.state.currentBinding != null }).coerceAtLeast(0))
}

@Composable
internal fun remoteViewers(sessions: List<TermSession>): List<RemoteViewer> = sessions.map { ts ->
    key(ts.id) {
        val alive by ts.alive.collectAsState()
        val state by ts.tmuxShown.collectAsState()
        ts.viewer(alive, state)
    }
}

/** The same at this moment. */
internal fun List<TermSession>.viewers() = map { it.viewer(it.alive.value, it.tmuxShown.value) }

private fun TermSession.viewer(alive: Boolean, state: TmuxUiState) =
    RemoteViewer(id, host.id, scopeKey, alive, state, tmux.readAt, (tmuxIntent as? TmuxIntent.Open)?.target)

/** What the end of a host's group leads to. */
internal class RemoteActions(
    /** Shows all that goes on at the host of this session. */
    val onList: (id: String) -> Unit,
    /** Without it none are listed one by one. */
    val opener: RemoteOpener? = null,
)

/**
 * Opens what the rows offer. It outlasts them, because a row goes as soon as there is a session for it, which is before
 * that one is shown.
 */
@Stable
internal class RemoteOpener(private val scope: CoroutineScope, private val held: MutableState<Boolean>, private val request: suspend (id: String, session: TmuxSession) -> Boolean) {
    var opening by mutableStateOf<String?>(null)
        private set
    var failed by mutableStateOf<String?>(null)
        private set

    /** Opens [session] through the connection of [id], unless something is being opened already. */
    fun open(id: String, session: TmuxSession) {
        if (opening != null) return
        opening = session.key
        failed = null
        held.value = true
        scope.launch {
            try {
                if (!request(id, session)) failed = session.key
            } finally {
                opening = null
                held.value = false
            }
        }
    }
}

internal val TmuxSession.key get() = "$id:$created"

/** More than these take one row together. */
internal const val LISTED_REMOTES = 3

/** The last rows in the group of a host, for what goes on there without being open. */
@Composable
internal fun RemoteRows(there: List<RemoteSessions>, front: String?, actions: RemoteActions) = Column(verticalArrangement = Arrangement.spacedBy(SegmentGap)) {
    there.forEach { remote ->
        key(remote.viewers.min()) {
            val opener = actions.opener
            if (opener != null && front in remote.viewers && remote.unopened.size <= LISTED_REMOTES) RemoteOnes(remote, opener)
            else RestOfThem(remote.unopened.size) { actions.onList(remote.source) }
        }
    }
}

/** Smaller than the rows for what is open, but as easy to hit. */
@Composable
private fun RestOfThem(count: Int, onClick: () -> Unit) = Row(
    Modifier.fillMaxWidth().segment().clickable(onClick = onClick).heightIn(min = 48.dp).padding(start = RowPad + RowIcon + 14.dp),
    verticalAlignment = Alignment.CenterVertically,
) {
    Text(
        pluralStringResource(R.plurals.tmux_more, count, count), Modifier.weight(1f).padding(vertical = 6.dp),
        style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 2, overflow = TextOverflow.Ellipsis,
    )
    // Below the buttons of the rows above.
    Icon(MokeIcons.KeyboardArrowRight, contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(horizontal = 14.dp).size(RowIcon))
}

@Composable
private fun RemoteOnes(remote: RemoteSessions, opener: RemoteOpener) {
    val working = stringResource(R.string.action_working)
    remote.unopened.forEach { session ->
        val opening = opener.opening == session.key
        ListRow(
            mark = { StateDot(false) },
            title = session.name,
            subtitle = if (opener.failed == session.key) AnnotatedString(remote.problem ?: stringResource(R.string.tmux_action_failed), SpanStyle(MaterialTheme.colorScheme.error)) else session.doing,
            kept = remoteDetail(session).takeIf { opener.failed != session.key },
            cut = TextOverflow.MiddleEllipsis,
            modifier = Modifier.semantics { if (opening) stateDescription = working },
            onClick = { opener.open(remote.source, session) },
        ) {
            if (opening) Box(Modifier.size(48.dp), contentAlignment = Alignment.Center) {
                CircularProgressIndicator(Modifier.size(20.dp).clearAndSetSemantics {}, strokeWidth = 2.dp)
            }
        }
    }
}
