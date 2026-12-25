package com.briqt.moke.ui

import android.content.Context
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.RememberObserver
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.briqt.moke.R
import com.briqt.moke.data.HostSummary
import com.briqt.moke.data.ListState
import com.briqt.moke.data.SessionPersistence
import com.briqt.moke.terminal.BackgroundKeepalive

/** A note that is made once per installation, counted when it is seen. One at a time holds it, and gives it back if it was never seen. Main thread. */
internal class OneTimeSlot(
    private val wasSeen: (Context) -> Boolean,
    private val markSeen: (Context) -> Unit,
) {
    private var holder: Showing? = null

    inner class Showing(private val context: Context) : RememberObserver {
        val held = holder == null && !wasSeen(context)
        init { if (held) holder = this }

        fun seen() {
            if (held) markSeen(context)
        }

        override fun onRemembered() = Unit
        override fun onForgotten() { if (holder === this) holder = null }
        override fun onAbandoned() = onForgotten()
    }
}

/** Why the system may have ended a session in the background. */
internal val RestraintSlot = OneTimeSlot(
    wasSeen = BackgroundKeepalive::wasRestraintExplained,
    markSeen = BackgroundKeepalive::recordRestraintExplained,
)

/** That tmux would have kept the programs of a session running. */
internal val TmuxHintSlot = OneTimeSlot(
    wasSeen = BackgroundKeepalive::wasTmuxHintExplained,
    markSeen = BackgroundKeepalive::recordTmuxHintExplained,
)

@Composable
internal fun rememberOneTimeShowing(slot: OneTimeSlot, key: Any = Unit): OneTimeSlot.Showing {
    val context = LocalContext.current.applicationContext
    return remember(slot, key) { slot.Showing(context) }
}

@Composable
internal fun OneTimeNoteText(textRes: Int, showing: OneTimeSlot.Showing) {
    if (showing.held) Text(
        stringResource(textRes),
        modifier = Modifier
            .onGloballyPositioned {
                if (!it.boundsInWindow().isEmpty) showing.seen()
            }
            .padding(top = 4.dp, end = 8.dp),
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

internal fun hostEligibleForTmuxHint(hostsState: ListState<HostSummary>, hostId: String): Boolean {
    val host = (hostsState as? ListState.Ready)?.items?.firstOrNull { it.id == hostId } ?: return false
    return !host.isTelnet && host.persistence == SessionPersistence.NONE
}

internal fun shouldOfferTmuxHint(
    notice: TerminalEndNotice,
    endedInBackground: Boolean,
    hostEligible: Boolean,
): Boolean = notice == TerminalEndNotice.DISCONNECTED && endedInBackground && hostEligible
