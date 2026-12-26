package com.briqt.moke.ui

import com.briqt.moke.move.openOtherApp
import android.content.Context
import android.content.Intent
import androidx.core.net.toUri
import android.os.Build
import android.provider.Settings
import android.text.format.Formatter
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.briqt.moke.R
import com.briqt.moke.update.ReleaseDetails
import com.briqt.moke.update.UpdateChecker
import com.briqt.moke.update.UpdateInstaller
import com.briqt.moke.update.UpdateRelease
import com.briqt.moke.update.WorkInUse
import java.text.NumberFormat
import kotlinx.coroutines.launch

/**
 * Notices the app coming back to the front, then starts the system installer if there is something for it. In
 * that order, so that one which was just started is not taken for one the user has come back from.
 */
@Composable
internal fun AtTheFront(installer: UpdateInstaller, state: UpdateInstaller.State, panelOpen: Boolean) {
    val context = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current
    var resumed by remember { mutableStateOf(false) }

    DisposableEffect(lifecycle, installer) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) installer.onForeground()
            resumed = lifecycle.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)
        }
        lifecycle.lifecycle.addObserver(observer)
        onDispose { lifecycle.lifecycle.removeObserver(observer) }
    }
    val confirm = (state as? UpdateInstaller.State.Installing)?.confirmIntent
    LaunchedEffect(confirm, resumed, panelOpen) {
        if (confirm == null || !resumed) return@LaunchedEffect
        if (!panelOpen) return@LaunchedEffect installer.declined()
        installer.consumeConfirmIntent(confirm)
        runCatching { context.startActivity(confirm) }.onFailure { installer.declined() }
    }
}

/**
 * The panel of an update, and what has to happen at the front whether it is open or not: the system installer
 * is started from here, and coming back from system settings is noticed.
 */
@Composable
internal fun AppUpdate(installer: UpdateInstaller, work: () -> WorkInUse) {
    val state by installer.state.collectAsState()
    val release by installer.panel.collectAsState()

    AtTheFront(installer, state, panelOpen = release != null)
    release?.let {
        var details by remember(it.tag) { mutableStateOf<ReleaseDetails?>(null) }
        LaunchedEffect(it.tag) { details = UpdateChecker.details(it.tag) }
        UpdateSheet(installer, it, state, work, details)
    }
}

/** What the version row of About says about an update that is on its way while its panel is closed. */
@Composable
internal fun updateStep(installer: UpdateInstaller): (String) -> String? {
    // Read here, whatever the release is by now: a row that never read the state would not be drawn again.
    val now = installer.state.collectAsState().value
    val install = stringResource(R.string.update_install)
    return { tag ->
        if (installer.release?.tag != tag) null else when (now) {
            is UpdateInstaller.State.Downloading -> now.totalBytes.takeIf { it > 0 }
                ?.let { NumberFormat.getPercentInstance().format(now.downloadedBytes.toDouble() / it) }
            is UpdateInstaller.State.Ready -> install
            else -> null
        }
    }
}

/** The panel as [state] and what could be read of the release make it. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun UpdateSheet(
    installer: UpdateInstaller,
    release: UpdateRelease,
    state: UpdateInstaller.State,
    work: () -> WorkInUse,
    details: ReleaseDetails?,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val current = remember {
        runCatching { context.packageManager.getPackageInfo(context.packageName, 0).versionName }.getOrNull().orEmpty()
    }
    val inBrowser = { openWebUrl(context, release.pageUrl) }
    val size = details?.packageBytes?.takeIf { it > 0 }?.let { Formatter.formatShortFileSize(context, it) }
    val versions = listOfNotNull("v$current → ${release.tag}", size).joinToString(" · ")

    if (state == UpdateInstaller.State.NeedsPermission) {
        MokeDialog(
            onDismissRequest = installer::closePanel,
            title = { Text(stringResource(R.string.update_permission_title)) },
            text = {
                val restarts = Build.VERSION.SDK_INT == Build.VERSION_CODES.R && work().any
                Text(
                    stringResource(R.string.update_permission_text) +
                        if (restarts) "\n\n" + stringResource(R.string.update_permission_restart) else "",
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    scope.launch {
                        installer.markOpeningPermissionSettings()
                        openInstallSettings(context)
                    }
                }) { Text(stringResource(R.string.update_open_settings), color = MaterialTheme.colorScheme.onSurface) }
            },
            dismissButton = {
                TextButton(onClick = {
                    installer.closePanel()
                    inBrowser()
                }) { Text(stringResource(R.string.update_browser)) }
                TextButton(onClick = installer::closePanel) { Text(stringResource(R.string.action_cancel)) }
            },
        )
        return
    }

    MokeSheet(onDismissRequest = installer::closePanel) {
        Column(
            Modifier.heightIn(max = LocalWindowInfo.current.containerDpSize.height * 0.85f)
                .verticalScroll(rememberScrollState())
                .navigationBarsPadding()
                .padding(start = 20.dp, end = 20.dp, bottom = 16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            val title = when (state) {
                UpdateInstaller.State.Installed -> R.string.update_other_installed_title
                is UpdateInstaller.State.Downloading -> R.string.update_downloading_title
                is UpdateInstaller.State.Failed ->
                    if (state.installing) R.string.update_install_failed_title else R.string.update_download_failed_title
                else -> R.string.new_version
            }
            val detail = when (state) {
                is UpdateInstaller.State.Downloading -> downloaded(context, state)
                UpdateInstaller.State.Installed -> release.tag
                else -> versions
            }
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(stringResource(title, release.tag), style = MaterialTheme.typography.titleMedium, modifier = Modifier.semantics { heading() })
                Text(detail, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            when (state) {
                UpdateInstaller.State.NeedsPermission -> Unit
                UpdateInstaller.State.Idle -> {
                    Highlights(details)
                    val offered = details?.hasPackage != false
                    if (!offered) InfoNote(stringResource(R.string.update_no_package))
                    if (offered) Primary(R.string.update_download_install) { installer.start(release) }
                    else Primary(R.string.update_browser, inBrowser)
                    Quiet(R.string.update_notes, inBrowser)
                }
                is UpdateInstaller.State.Downloading -> {
                    val bar = Modifier.fillMaxWidth()
                    val color = MaterialTheme.colorScheme.onSurface
                    if (state.totalBytes > 0) LinearProgressIndicator({ state.downloadedBytes.toFloat() / state.totalBytes }, bar, color)
                    else LinearProgressIndicator(bar, color)
                    Note(R.string.update_background_note)
                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        MokeButton(tonal = true, onClick = installer::cancel, modifier = Modifier.weight(1f).heightIn(min = 44.dp)) {
                            Text(stringResource(R.string.action_cancel))
                        }
                        MokeButton(onClick = installer::closePanel, modifier = Modifier.weight(1f).heightIn(min = 44.dp)) {
                            Text(stringResource(R.string.update_hide))
                        }
                    }
                    Quiet(R.string.update_browser, inBrowser)
                }
                UpdateInstaller.State.Verifying -> {
                    LinearProgressIndicator(Modifier.fillMaxWidth(), MaterialTheme.colorScheme.onSurface)
                    Note(R.string.update_verifying)
                }
                is UpdateInstaller.State.Ready -> {
                    Highlights(details)
                    if (state.replacesThisApp) Interruption(work())
                    Primary(R.string.update_install, installer::install)
                    Quiet(R.string.update_notes, inBrowser)
                }
                is UpdateInstaller.State.Installing -> {
                    Note(R.string.update_confirming)
                    Quiet(R.string.action_cancel, installer::declined)
                }
                UpdateInstaller.State.Installed -> {
                    Note(R.string.update_other_installed_text)
                    Primary(R.string.update_open_other) { context.openOtherApp() }
                    Quiet(R.string.action_close, installer::closePanel)
                }
                is UpdateInstaller.State.Failed -> {
                    val why = failureText(state)
                    val kept = if (state.reason.keepsDownload) "\n" + stringResource(R.string.update_kept) else ""
                    InfoNote(why + kept, error = true)
                    Primary(R.string.action_retry) { installer.start(release) }
                    TwoQuiet(R.string.action_close, installer::closePanel, R.string.update_browser, inBrowser)
                }
            }
        }
    }
}

/** Said before installing: it ends the process, and with it what is in use. */
@Composable
private fun Interruption(work: WorkInUse) {
    if (!work.any) return
    InfoNote(
        if (work.sessions > 0) pluralStringResource(R.plurals.update_interrupts_sessions, work.sessions, work.sessions)
        else stringResource(R.string.update_interrupts_transfers),
    )
}

@Composable
private fun Highlights(details: ReleaseDetails?) {
    val items = details?.highlights.orEmpty()
    if (items.isEmpty()) return
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        items.forEach {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("•", style = MaterialTheme.typography.bodyMedium)
                Text(it, style = MaterialTheme.typography.bodyMedium)
            }
        }
    }
}

@Composable
private fun Note(text: Int) =
    Text(stringResource(text), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)

@Composable
private fun Primary(label: Int, onClick: () -> Unit) {
    MokeButton(onClick = onClick, modifier = Modifier.fillMaxWidth().heightIn(min = 44.dp)) { Text(stringResource(label)) }
}

@Composable
private fun Quiet(label: Int, onClick: () -> Unit) {
    Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
        TextButton(onClick = onClick) { Text(stringResource(label), color = MaterialTheme.colorScheme.onSurface) }
    }
}

@Composable
private fun TwoQuiet(first: Int, onFirst: () -> Unit, second: Int, onSecond: () -> Unit) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly) {
        TextButton(onClick = onFirst) { Text(stringResource(first)) }
        TextButton(onClick = onSecond) { Text(stringResource(second), color = MaterialTheme.colorScheme.onSurface) }
    }
}

@Composable
internal fun downloaded(context: Context, state: UpdateInstaller.State.Downloading): String {
    val done = Formatter.formatShortFileSize(context, state.downloadedBytes)
    if (state.totalBytes <= 0) return stringResource(R.string.update_downloaded_unknown, done)
    val total = Formatter.formatShortFileSize(context, state.totalBytes)
    return stringResource(R.string.update_downloaded, done, total, (state.downloadedBytes * 100 / state.totalBytes).toInt())
}

/** Failures after which what was downloaded stays for the next try. */
private val UpdateInstaller.Failure.keepsDownload: Boolean
    get() = this == UpdateInstaller.Failure.NETWORK || this == UpdateInstaller.Failure.TIMEOUT

@Composable
internal fun failureText(state: UpdateInstaller.State.Failed): String = when (state.reason) {
    UpdateInstaller.Failure.NETWORK -> stringResource(R.string.sync_err_network)
    UpdateInstaller.Failure.TIMEOUT -> stringResource(R.string.update_timeout)
    UpdateInstaller.Failure.CERTIFICATE -> stringResource(R.string.sync_err_certificate)
    UpdateInstaller.Failure.HTTP ->
        if (state.code > 0) stringResource(R.string.sync_err_server, state.code) else stringResource(R.string.update_err_server)
    UpdateInstaller.Failure.MISSING -> stringResource(R.string.update_err_missing)
    UpdateInstaller.Failure.VERIFY -> stringResource(R.string.update_err_verify)
    UpdateInstaller.Failure.NO_SPACE -> stringResource(R.string.update_err_space)
    UpdateInstaller.Failure.OTHER -> stringResource(R.string.error_unexpected)
}

internal fun openInstallSettings(context: Context) {
    val own = Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, "package:${context.packageName}".toUri())
    runCatching { context.startActivity(own) }
        .onFailure { runCatching { context.startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES)) } }
}
