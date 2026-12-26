package com.briqt.moke.ui

import android.Manifest
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.SystemClock
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ProvideTextStyle
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import androidx.core.app.ActivityCompat
import androidx.lifecycle.compose.LifecycleResumeEffect
import com.briqt.moke.BuildConfig
import com.briqt.moke.MokeApplication
import com.briqt.moke.R
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.withResumed
import androidx.lifecycle.repeatOnLifecycle
import com.briqt.moke.update.UpdateRelease
import com.briqt.moke.update.UpdateInstaller
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.rememberCoroutineScope
import com.briqt.moke.data.ListState
import com.briqt.moke.move.Exchange
import com.briqt.moke.move.Leaving
import com.briqt.moke.move.Moved
import com.briqt.moke.move.Mover
import com.briqt.moke.move.Part
import com.briqt.moke.move.openOtherApp
import com.briqt.moke.move.otherAppInstalled
import com.briqt.moke.move.uninstall
import com.briqt.moke.terminal.BackgroundKeepalive
import com.briqt.moke.terminal.MokeSessionService
import com.briqt.moke.terminal.TailscaleSshAuth
import com.briqt.moke.terminal.sftp.busy
import com.briqt.moke.ui.theme.MokeIcons
import com.briqt.moke.update.UpdateChecker
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** The release that is offered when the earlier app is too old to pass its data on. */
internal val lastLegacyRelease: UpdateRelease =
    "v${BuildConfig.LAST_LEGACY_VERSION}".let { UpdateRelease(it, "${UpdateChecker.REPO_URL}/releases/tag/$it") }

private const val SILENT_PERM_DENY_MS = 300L

internal enum class NewSettingsEntryKind { NONE, IMPORT, UNINSTALL }

internal data class MissingMovedPermissions(
    val battery: Boolean,
    val notifications: Boolean,
) {
    val any: Boolean get() = battery || notifications
}

@StringRes
internal fun moverFailureMessageRes(reason: Mover.Failure): Int = when (reason) {
    Mover.Failure.BUSY -> R.string.move_err_tailscale_busy
    Mover.Failure.CHANGING -> R.string.move_err_changed
    Mover.Failure.UNREADABLE -> R.string.move_err_read_old
    Mover.Failure.NO_SPACE -> R.string.store_failure_io
    Mover.Failure.NEWER -> R.string.move_err_newer
    Mover.Failure.UNREACHABLE -> R.string.move_wake_failed_body
}

@StringRes
internal fun partLabelRes(part: Part): Int = when (part) {
    Part.HOSTS -> R.string.sync_cat_hosts
    Part.KEYS -> R.string.sync_cat_keys
    Part.NETWORKS -> R.string.sync_cat_networks
    Part.TRUST -> R.string.sync_cat_fingerprints
    Part.SETTINGS -> R.string.sync_cat_settings
    Part.FONTS -> R.string.fonts_title
    Part.SYNC -> R.string.menu_sync
    Part.LANGUAGE -> R.string.menu_language
    Part.TAILNETS -> R.string.move_cat_tailscale_login
}

internal fun missingMovedPermissions(
    allowed: Set<String>,
    ignoringBattery: Boolean,
    notificationsAllowed: Boolean,
): MissingMovedPermissions = MissingMovedPermissions(
    battery = Exchange.BATTERY in allowed && !ignoringBattery,
    notifications = Exchange.NOTIFICATIONS in allowed && !notificationsAllowed,
)

/** The old app is only to go if it has nothing that is not here, see [Mover.allHere]. */
internal fun chooseNewSettingsEntry(other: Mover.Other, moved: Moved?, allHere: Boolean?): NewSettingsEntryKind = when {
    other == Mover.Other.NONE -> NewSettingsEntryKind.NONE
    moved == null || moved.unreadable.isNotEmpty() || allHere == false -> NewSettingsEntryKind.IMPORT
    // It was not asked yet.
    allHere == null -> NewSettingsEntryKind.NONE
    else -> NewSettingsEntryKind.UNINSTALL
}

private enum class NewQuestion { REPLACE, END_SESSIONS }

/** The entry at the top of the settings for getting the data over, or for removing the app it came from. */
@Composable
internal fun MoveSettingsEntry() {
    val context = LocalContext.current
    val app = context.applicationContext as? MokeApplication ?: return
    if (app.legacy) return
    val mover = app.mover
    val other = rememberSystemState { mover.other() }
    val allHere by mover.allHere.collectAsState()
    LifecycleResumeEffect(mover) {
        mover.look()
        onPauseOrDispose {}
    }
    when (chooseNewSettingsEntry(other, mover.moved, allHere)) {
        NewSettingsEntryKind.NONE -> Unit
        NewSettingsEntryKind.IMPORT -> SettingsGroup(Modifier.padding(top = 12.dp)) {
            NavRow(
                icon = MokeIcons.SwapHoriz,
                title = stringResource(R.string.move_new_entry_import),
                subtitle = stringResource(R.string.move_new_entry_subtitle),
                onClick = { mover.offer() },
            )
        }
        NewSettingsEntryKind.UNINSTALL -> SettingsGroup(Modifier.padding(top = 12.dp)) {
            NavRow(
                icon = MokeIcons.Delete,
                title = stringResource(R.string.move_action_uninstall_old),
                onClick = { mover.ifAllHere { context.uninstall(BuildConfig.OTHER_PACKAGE) } },
            )
        }
    }
}

/** Hosts all package-move dialogs; called once from [AppDialogs]. */
@Composable
internal fun MoveDialogs(app: AppPages) {
    val application = LocalContext.current.applicationContext as? MokeApplication ?: return
    if (application.legacy) OfferNewApp(app, application) else NewMoveDialogs(app, application)
}

/** Under the earlier package name: once the new app is there, the user is led to it, once. */
@Composable
private fun OfferNewApp(app: AppPages, application: MokeApplication) {
    val context = LocalContext.current
    val vm = app.vm
    val leaving by application.movedOut.state.collectAsState()
    val installed = rememberSystemState { it.otherAppInstalled() }
    val scope = rememberCoroutineScope()
    var due by remember { mutableStateOf(false) }
    // Looked at only once the new app is there, and off the main thread.
    fun answered() = File(application.noBackupFilesDir, "move-remind")
    LaunchedEffect(installed) { due = installed && withContext(Dispatchers.IO) { !answered().exists() } }

    val hostKeyRequest by vm.hostKeyRequest.collectAsState()
    val hostKeyChange by vm.hostKeyChange.collectAsState()
    val sshAuthRequests by TailscaleSshAuth.pending.collectAsState()
    val pendingExitPrompt by vm.pendingExitPrompt.collectAsState()
    val asking = hostKeyRequest != null || hostKeyChange != null || sshAuthRequests.isNotEmpty() || pendingExitPrompt != null
    val onHome = app.nav.screen is Screen.Home && app.networkOver == null

    if (!due || !installed || leaving != Leaving.NOT || asking || !onHome) return
    fun answer() {
        due = false
        scope.launch(Dispatchers.IO) { runCatching { answered().createNewFile() } }
    }
    OpenNewAppDialog(onOpen = { answer(); context.openOtherApp() }, onLater = ::answer)
}

@Composable
internal fun OpenNewAppDialog(onOpen: () -> Unit, onLater: () -> Unit) {
    MokeDialog(
        onDismissRequest = onLater,
        title = { Text(stringResource(R.string.move_old_title)) },
        text = { Text(stringResource(R.string.move_old_installed_body), Modifier.verticalScroll(rememberScrollState())) },
        dismissButton = { TextButton(onClick = onLater) { Text(stringResource(R.string.move_action_later)) } },
        confirmButton = { TextButton(onClick = onOpen) { Text(stringResource(R.string.move_action_open_new)) } },
    )
}

@Composable
private fun NewMoveDialogs(app: AppPages, application: MokeApplication) {
    val context = LocalContext.current
    val vm = app.vm
    val mover = application.mover

    val moverState by mover.state.collectAsState()
    val resultUnseen by mover.resultUnseen.collectAsState()
    var failureDismissed by rememberSaveable { mutableStateOf(false) }
    val offered by mover.offered.collectAsState()
    var looks by remember { mutableIntStateOf(0) }
    var question by remember { mutableStateOf<NewQuestion?>(null) }
    val other = rememberSystemState(looks) { mover.other() }

    if (moverState is Mover.State.Taking || moverState is Mover.State.Arrived) {
        ImportingDialog()
        return
    }
    val moved = mover.moved
    if (resultUnseen && moved != null) {
        val work by mover.work.collectAsState()
        // The user may come back from closing something over there.
        LifecycleResumeEffect(mover) {
            mover.look()
            onPauseOrDispose {}
        }
        MoveResultDialogHost(
            moved = moved,
            work = work,
            relogin = (vm.networksState.collectAsState().value as? ListState.Ready)?.items.orEmpty().filter { it.id in moved.logins }.map { it.name },
            mayUninstall = other != Mover.Other.NONE && mover.allHere.collectAsState().value == true,
            onUninstallOld = { keep ->
                if (!keep) mover.resultSeen()
                mover.ifAllHere { context.uninstall(BuildConfig.OTHER_PACKAGE) }
            },
            onRetry = {
                mover.resultSeen()
                mover.offer()
            },
            onDone = { mover.resultSeen() },
        )
        return
    }

    if (!offered || other == Mover.Other.NONE) return
    val hasData = hasAnyStoredData(vm.hostsState.collectAsState().value, vm.keysState.collectAsState().value, vm.networksState.collectAsState().value)
    fun start(replace: Boolean) {
        question = when {
            vm.sessions.sessions.value.any { it.alive.value } || vm.transfers.busy -> NewQuestion.END_SESSIONS
            hasData && !replace -> NewQuestion.REPLACE
            else -> null
        }
        if (question == null) {
            failureDismissed = false
            mover.take(replace)
        }
    }
    val tooOld = other == Mover.Other.TOO_OLD
    FullScreenLayer {
        MoveStartPage(
            updatesOld = tooOld,
            onStart = {
                if (!tooOld) start(replace = false) else application.earlierUpdates.run {
                    // Only with its panel open does the system's question come up.
                    openPanel(lastLegacyRelease)
                    start(lastLegacyRelease)
                }
            },
            onNotNow = { mover.decline() },
        )
    }
    UpdateOldApp(application, tooOld) {
        // Installed: what the user asked for goes on.
        looks++
        start(replace = false)
    }
    when (question) {
        NewQuestion.REPLACE -> ReplaceDataDialog(onConfirm = { start(replace = true) }, onDismiss = { question = null })
        NewQuestion.END_SESSIONS -> EndSessionsDialog(onClose = { question = null })
        null -> Unit
    }
    val failed = moverState as? Mover.State.Failed
    if (failed != null && !failureDismissed) {
        val retry = { start(replace = false) }
        val dismiss = { failureDismissed = true }
        if (failed.reason == Mover.Failure.UNREACHABLE) WakeOldAppDialog({ context.openOtherApp() }, retry, dismiss)
        else MoveFailedDialog(failed.reason, { context.openOtherApp() }, retry, dismiss)
    }
}

/**
 * The download and installation of the version of the earlier app that can pass its data on. [installed] runs once that
 * one is there.
 */
@Composable
private fun UpdateOldApp(application: MokeApplication, needed: Boolean, installed: () -> Unit) {
    // Still looked after once the earlier app is new enough, to tell that it has just become so.
    var watched by remember { mutableStateOf(false) }
    if (needed) watched = true
    if (!watched) return
    val context = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current
    val updates = application.earlierUpdates
    val state by updates.state.collectAsState()
    val panel by updates.panel.collectAsState()
    val scope = rememberCoroutineScope()
    val whenInstalled by rememberUpdatedState(installed)
    fun close() {
        updates.cancel()
        updates.closePanel()
    }

    LaunchedEffect(lifecycle, updates) { lifecycle.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) { updates.onForeground() } }
    val confirm = (state as? UpdateInstaller.State.Installing)?.confirmIntent
    LaunchedEffect(confirm, lifecycle) {
        if (confirm == null) return@LaunchedEffect
        lifecycle.lifecycle.withResumed {
            updates.consumeConfirmIntent(confirm)
            runCatching { context.startActivity(confirm) }.onFailure { updates.declined() }
        }
    }
    LaunchedEffect(state) {
        if (state == UpdateInstaller.State.Installed) {
            close()
            whenInstalled()
        }
    }
    // Without a panel there is nothing the user asked for.
    if (panel == null) return
    UpdateOldDialog(
        state,
        endsSessions = Build.VERSION.SDK_INT == Build.VERSION_CODES.R && application.workInUse().any,
        onOpenSettings = {
            scope.launch {
                updates.markOpeningPermissionSettings()
                openInstallSettings(context)
            }
        },
        onRetry = { updates.start(lastLegacyRelease) },
        onBrowser = {
            close()
            openWebUrl(context, lastLegacyRelease.pageUrl)
        },
        onCancel = ::close,
    )
}

/** Nothing for the states in which the page behind it says enough. */
@Composable
internal fun UpdateOldDialog(
    state: UpdateInstaller.State,
    endsSessions: Boolean,
    onOpenSettings: () -> Unit,
    onRetry: () -> Unit,
    onBrowser: () -> Unit,
    onCancel: () -> Unit,
) {
    val context = LocalContext.current
    if (state == UpdateInstaller.State.Idle || state is UpdateInstaller.State.Ready || state == UpdateInstaller.State.Installed) return
    val failed = state as? UpdateInstaller.State.Failed
    val permission = state == UpdateInstaller.State.NeedsPermission
    MokeDialog(
        onDismissRequest = onCancel,
        properties = DialogProperties(dismissOnClickOutside = false),
        title = {
            Text(stringResource(
                when {
                    permission -> R.string.update_permission_title
                    failed == null -> R.string.move_update_old_title
                    failed.installing -> R.string.update_install_failed_title
                    else -> R.string.update_download_failed_title
                },
                lastLegacyRelease.tag,
            ))
        },
        text = {
            Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                when (state) {
                    is UpdateInstaller.State.Downloading -> {
                        if (state.totalBytes > 0) LinearProgressIndicator({ state.downloadedBytes.toFloat() / state.totalBytes }, Modifier.fillMaxWidth())
                        else LinearProgressIndicator(Modifier.fillMaxWidth())
                        Text(downloaded(context, state))
                    }
                    UpdateInstaller.State.Verifying -> {
                        LinearProgressIndicator(Modifier.fillMaxWidth())
                        Text(stringResource(R.string.update_verifying))
                    }
                    is UpdateInstaller.State.Installing -> Text(stringResource(R.string.update_confirming))
                    UpdateInstaller.State.NeedsPermission -> {
                        Text(stringResource(R.string.update_permission_text))
                        if (endsSessions) Text(stringResource(R.string.update_permission_restart))
                    }
                    is UpdateInstaller.State.Failed -> Text(failureText(state))
                    else -> Unit
                }
            }
        },
        dismissButton = {
            if (state !is UpdateInstaller.State.Installing) TextButton(onClick = onBrowser) { Text(stringResource(R.string.update_browser)) }
            if (permission || failed != null) TextButton(onClick = onCancel) { Text(stringResource(R.string.action_cancel)) }
        },
        confirmButton = {
            when {
                permission -> TextButton(onClick = onOpenSettings) { Text(stringResource(R.string.update_open_settings)) }
                failed != null -> TextButton(onClick = onRetry) { Text(stringResource(R.string.action_retry)) }
                else -> TextButton(onClick = onCancel) { Text(stringResource(R.string.action_cancel)) }
            }
        },
    )
}

/** What comes over and what becomes of the other app, before anything happens: there is no way back afterwards. */
@Composable
internal fun MoveStartPage(onStart: () -> Unit, onNotNow: () -> Unit, updatesOld: Boolean = false) {
    BackHandler(onBack = onNotNow)
    Box(Modifier.fillMaxSize().safeDrawingPadding().padding(horizontal = 24.dp), contentAlignment = Alignment.Center) {
        Column(
            Modifier.widthIn(max = 420.dp).verticalScroll(rememberScrollState()).padding(vertical = 16.dp),
            horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(stringResource(R.string.move_start_title), style = MaterialTheme.typography.titleMedium, textAlign = TextAlign.Center)
            Text(stringResource(R.string.move_start_body, Part.entries.map { stringResource(partLabelRes(it)) }.joinToString(stringResource(R.string.sync_list_separator))),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant, textAlign = TextAlign.Center)
            if (updatesOld) InfoNote(stringResource(R.string.move_start_update_old))
            Text(stringResource(R.string.move_start_after), style = MaterialTheme.typography.bodyMedium, textAlign = TextAlign.Center)
            MokeButton(onClick = onStart) { Text(stringResource(if (updatesOld) R.string.move_action_update_old else R.string.move_action_start)) }
            TextButton(onClick = onNotNow) { Text(stringResource(R.string.move_action_not_now)) }
        }
    }
}

private fun hasAnyStoredData(
    hosts: ListState<*>,
    keys: ListState<*>,
    networks: ListState<*>,
): Boolean = listOf(hosts, keys, networks).any { state ->
    when (state) {
        is ListState.Ready -> state.items.isNotEmpty()
        ListState.Unreadable -> true
        ListState.Loading -> false
    }
}

// ---------- Dialogs under the new package name ----------

@Composable
internal fun ImportingDialog() {
    DialogSurface(
        onDismissRequest = {},
        properties = DialogProperties(dismissOnBackPress = false, dismissOnClickOutside = false),
    ) {
        ProvideTextStyle(MaterialTheme.typography.titleMedium) {
            Text(stringResource(R.string.move_importing_title))
        }
        LinearProgressIndicator(
            modifier = Modifier.fillMaxWidth().padding(top = 4.dp, bottom = 10.dp),
        )
    }
}

@Composable
private fun MoveResultDialogHost(
    moved: Moved,
    /** Sessions and transfers that still go on in the other app. */
    work: Pair<Int, Int>,
    /** Names of the networks that have to log in anew. */
    relogin: List<String>,
    mayUninstall: Boolean,
    onUninstallOld: (keep: Boolean) -> Unit,
    onRetry: () -> Unit,
    onDone: () -> Unit,
) {
    val context = LocalContext.current
    var permRefreshTick by remember { mutableIntStateOf(0) }
    var wasRationaleBefore by remember { mutableStateOf(false) }
    var launchElapsedMs by remember { mutableLongStateOf(0L) }

    val ignoringBattery = rememberIgnoringBatteryOptimizations(permRefreshTick)
    val notificationsAllowed = rememberSystemState(permRefreshTick, BackgroundKeepalive::areAppNotificationsAllowed)
    val missing = missingMovedPermissions(moved.allowed, ignoringBattery, notificationsAllowed)

    val notifLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        permRefreshTick++
        if (granted) {
            MokeSessionService.syncOngoingNotificationIfRunning()
            if (!BackgroundKeepalive.areAppNotificationsAllowed(context)) {
                BackgroundKeepalive.openAppNotificationSettings(context)
            }
            return@rememberLauncherForActivityResult
        }
        val elapsedMs = SystemClock.elapsedRealtime() - launchElapsedMs
        val isRationaleAfter = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            BackgroundKeepalive.findActivity(context)?.let { activity ->
                ActivityCompat.shouldShowRequestPermissionRationale(activity, Manifest.permission.POST_NOTIFICATIONS)
            } == true
        } else {
            false
        }
        val rationaleEverSeen = BackgroundKeepalive.wasNotifRationaleEverSeen(context)
        BackgroundKeepalive.recordNotifRationaleIfSeen(context, wasRationaleBefore || isRationaleAfter)
        val permanentlyBlocked = !wasRationaleBefore && !isRationaleAfter &&
            (rationaleEverSeen || elapsedMs in 0L until SILENT_PERM_DENY_MS)
        if (permanentlyBlocked) BackgroundKeepalive.openAppNotificationSettings(context)
    }

    MoveResultDialog(
        moved = moved,
        work = work,
        missingPermissions = missing,
        relogin = relogin,
        mayUninstall = mayUninstall,
        onAllowBattery = { BackgroundKeepalive.requestIgnoreBatteryOptimizations(context) },
        onAllowNotifications = {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                !BackgroundKeepalive.isPostNotificationsPermissionGranted(context)
            ) {
                wasRationaleBefore = BackgroundKeepalive.findActivity(context)?.let { activity ->
                    ActivityCompat.shouldShowRequestPermissionRationale(activity, Manifest.permission.POST_NOTIFICATIONS)
                } == true
                BackgroundKeepalive.recordNotifRationaleIfSeen(context, wasRationaleBefore)
                launchElapsedMs = SystemClock.elapsedRealtime()
                notifLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            } else {
                BackgroundKeepalive.openAppNotificationSettings(context)
            }
        },
        // What is not allowed yet stays on show behind the system's question.
        onUninstallOld = { onUninstallOld(missing.any) },
        onRetry = onRetry,
        onDone = onDone,
    )
}

@Composable
internal fun MoveResultDialog(
    moved: Moved,
    work: Pair<Int, Int> = 0 to 0,
    missingPermissions: MissingMovedPermissions,
    /** Names of the networks that have to log in anew. */
    relogin: List<String>,
    mayUninstall: Boolean,
    onAllowBattery: () -> Unit,
    onAllowNotifications: () -> Unit,
    onUninstallOld: () -> Unit,
    onRetry: () -> Unit,
    onDone: () -> Unit,
) {
    val partial = moved.unreadable.isNotEmpty()
    val separator = stringResource(R.string.sync_list_separator)
    val countParts = buildList {
        if (moved.hosts > 0) add(pluralStringResource(R.plurals.move_count_hosts, moved.hosts, moved.hosts))
        if (moved.keys > 0) add(pluralStringResource(R.plurals.move_count_keys, moved.keys, moved.keys))
        if (moved.networks > 0) add(pluralStringResource(R.plurals.move_count_networks, moved.networks, moved.networks))
        if (moved.fonts > 0) add(pluralStringResource(R.plurals.move_count_fonts, moved.fonts, moved.fonts))
    }
    val summaryText = when {
        countParts.isNotEmpty() -> stringResource(R.string.move_done_summary, countParts.joinToString(separator))
        !partial -> stringResource(R.string.move_done_summary, stringResource(R.string.sync_cat_settings))
        else -> null
    }
    val unreadableText = if (partial) {
        val names = Part.entries.filter { it in moved.unreadable }.map { stringResource(partLabelRes(it)) }
        stringResource(R.string.move_partial_body, names.joinToString(separator))
    } else {
        null
    }

    MokeDialog(
        onDismissRequest = onDone,
        properties = DialogProperties(dismissOnClickOutside = false),
        title = { Text(stringResource(if (partial) R.string.move_partial_title else R.string.move_done_title)) },
        text = {
            Column(
                modifier = Modifier.fillMaxWidth().verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                summaryText?.let { Text(it) }
                unreadableText?.let { Text(it) }
                if (relogin.isNotEmpty()) Text(stringResource(R.string.move_partial_logins, relogin.joinToString(separator)))
                if (missingPermissions.any) {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(stringResource(R.string.move_perm_heading))
                        if (missingPermissions.battery) {
                            PermissionAllowRow(
                                label = stringResource(R.string.ignore_battery_optimizations),
                                onAllow = onAllowBattery,
                            )
                        }
                        if (missingPermissions.notifications) {
                            PermissionAllowRow(
                                label = stringResource(R.string.move_perm_notifications),
                                onAllow = onAllowNotifications,
                            )
                        }
                    }
                }
                if (!partial && mayUninstall) {
                    if (work.first > 0) InfoNote(pluralStringResource(R.plurals.move_moved_sessions, work.first, work.first))
                    if (work.second > 0) InfoNote(pluralStringResource(R.plurals.move_moved_transfers, work.second, work.second))
                    Text(stringResource(R.string.move_done_uninstall_hint))
                }
            }
        },
        dismissButton = if (partial || mayUninstall) {
            { TextButton(onClick = onDone) { Text(stringResource(R.string.sync_done)) } }
        } else {
            null
        },
        confirmButton = {
            when {
                partial -> TextButton(onClick = onRetry) { Text(stringResource(R.string.action_retry)) }
                mayUninstall -> TextButton(onClick = onUninstallOld) { Text(stringResource(R.string.move_action_uninstall_old)) }
                else -> TextButton(onClick = onDone) { Text(stringResource(R.string.sync_done)) }
            }
        },
    )
}

@Composable
private fun PermissionAllowRow(label: String, onAllow: () -> Unit) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            label,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurface,
            modifier = Modifier.weight(1f),
        )
        MokeButton(
            tonal = true,
            onClick = onAllow,
            modifier = Modifier.sizeIn(minHeight = 36.dp),
        ) {
            Text(stringResource(R.string.move_action_allow))
        }
    }
}

@Composable
internal fun MoveFailedDialog(
    reason: Mover.Failure,
    onOpenOld: () -> Unit,
    onRetry: () -> Unit,
    onLater: () -> Unit,
) {
    val isBusy = reason == Mover.Failure.BUSY
    MokeDialog(
        onDismissRequest = onLater,
        title = { Text(stringResource(R.string.move_failed_title)) },
        text = {
            Text(
                stringResource(moverFailureMessageRes(reason)),
                Modifier.verticalScroll(rememberScrollState()),
            )
        },
        dismissButton = {
            if (isBusy) {
                TextButton(onClick = onLater) {
                    Text(stringResource(R.string.move_action_later), color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                TextButton(onClick = onRetry) { Text(stringResource(R.string.action_retry)) }
            } else {
                TextButton(onClick = onLater) { Text(stringResource(R.string.move_action_later)) }
            }
        },
        confirmButton = {
            if (isBusy) {
                TextButton(onClick = onOpenOld) { Text(stringResource(R.string.move_action_open_old)) }
            } else {
                TextButton(onClick = onRetry) { Text(stringResource(R.string.action_retry)) }
            }
        },
    )
}

@Composable
internal fun ReplaceDataDialog(
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
) {
    ConfirmDialog(
        title = stringResource(R.string.move_replace_title),
        message = stringResource(R.string.move_replace_body),
        confirmLabel = stringResource(R.string.move_action_replace_import),
        destructive = true,
        onConfirm = onConfirm,
        onDismiss = onDismiss,
    )
}

@Composable
internal fun EndSessionsDialog(onClose: () -> Unit) {
    MokeDialog(
        onDismissRequest = onClose,
        title = { Text(stringResource(R.string.move_end_sessions_title)) },
        text = { Text(stringResource(R.string.move_end_sessions_body), Modifier.verticalScroll(rememberScrollState())) },
        confirmButton = {
            TextButton(onClick = onClose) { Text(stringResource(R.string.action_close)) }
        },
    )
}

@Composable
internal fun WakeOldAppDialog(
    onOpenOld: () -> Unit,
    onRetry: () -> Unit,
    onLater: () -> Unit,
) {
    MokeDialog(
        onDismissRequest = onLater,
        title = { Text(stringResource(R.string.move_wake_failed_title)) },
        text = { Text(stringResource(R.string.move_wake_failed_body), Modifier.verticalScroll(rememberScrollState())) },
        dismissButton = {
            TextButton(onClick = onLater) {
                Text(stringResource(R.string.move_action_later), color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            TextButton(onClick = onRetry) { Text(stringResource(R.string.action_retry)) }
        },
        confirmButton = {
            TextButton(onClick = onOpenOld) { Text(stringResource(R.string.move_action_open_old)) }
        },
    )
}
