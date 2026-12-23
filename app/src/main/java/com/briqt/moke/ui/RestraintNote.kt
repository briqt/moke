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
import com.briqt.moke.terminal.BackgroundKeepalive

/** The only showing there is: one note at a time holds it, and gives it back if it was never seen. Main thread. */
private class Showing(context: Context) : RememberObserver {
    val held = holder == null && !BackgroundKeepalive.wasRestraintExplained(context)
    init { if (held) holder = this }

    override fun onRemembered() = Unit
    override fun onForgotten() { if (holder === this) holder = null }
    override fun onAbandoned() = onForgotten()

    private companion object { var holder: Showing? = null }
}

/** Why the system may have ended a session in the background. Said once per installation, counted when it is seen. */
@Composable
internal fun RestraintNote() {
    val context = LocalContext.current.applicationContext
    val showing = remember { Showing(context) }
    if (showing.held) Text(
        stringResource(R.string.session_restrained),
        modifier = Modifier
            .onGloballyPositioned {
                if (!it.boundsInWindow().isEmpty) BackgroundKeepalive.recordRestraintExplained(context)
            }
            .padding(top = 4.dp, end = 8.dp),
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}
