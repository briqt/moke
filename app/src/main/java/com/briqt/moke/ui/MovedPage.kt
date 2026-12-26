package com.briqt.moke.ui

import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.briqt.moke.R
import com.briqt.moke.move.Leaving
import com.briqt.moke.move.openOtherApp
import com.briqt.moke.move.otherAppInstalled
import com.briqt.moke.update.UpdateChecker

/**
 * In place of what the app with the other package name takes over. Sessions and files go on beside it. Only that app knows
 * what it has, so only there the user is offered to remove this one.
 */
@Composable
internal fun MovedPage(vm: MokeViewModel, leaving: Leaving, padding: PaddingValues) {
    val context = LocalContext.current
    val sessions by vm.sessions.sessions.collectAsState()
    val live = sessions.count { key(it.id) { it.alive.collectAsState().value } }
    val transfers by vm.transfers.tasks.collectAsState()
    val running = transfers.count { it.active }
    val installed = rememberSystemState { it.otherAppInstalled() }
    LaunchedEffect(installed, leaving) { if (!installed) vm.recoverIfAlone() }
    Box(Modifier.fillMaxSize().padding(padding).padding(horizontal = 24.dp), contentAlignment = Alignment.Center) {
        Column(
            Modifier.widthIn(max = 420.dp).verticalScroll(rememberScrollState()).padding(vertical = 16.dp),
            horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            @Composable fun Say(@StringRes title: Int, @StringRes body: Int) {
                Text(stringResource(title), style = MaterialTheme.typography.titleMedium, textAlign = TextAlign.Center)
                Text(stringResource(body), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, textAlign = TextAlign.Center)
            }
            when {
                leaving == Leaving.DECIDING -> {
                    Text(stringResource(R.string.move_importing_title), style = MaterialTheme.typography.titleMedium, textAlign = TextAlign.Center)
                    LinearProgressIndicator(Modifier.fillMaxWidth())
                    return@Column
                }
                !installed -> Say(R.string.move_reinstall_title, R.string.move_reinstall_body)
                leaving == Leaving.HANDED_OVER -> Say(R.string.move_handed_title, R.string.move_handed_body)
                else -> Say(R.string.move_moved_title, R.string.move_moved_body)
            }
            if (live > 0) InfoNote(pluralStringResource(R.plurals.move_moved_sessions, live, live))
            if (running > 0) InfoNote(pluralStringResource(R.plurals.move_moved_transfers, running, running))
            if (installed) MokeButton(onClick = { context.openOtherApp() }) {
                Text(stringResource(R.string.move_action_open_new))
            } else MokeButton(onClick = { openWebUrl(context, "${UpdateChecker.REPO_URL}/releases/latest") }) {
                Text(stringResource(R.string.move_action_download))
            }
        }
    }
}
