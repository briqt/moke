package com.briqt.moke.ui

import android.Manifest
import android.os.Build
import android.os.SystemClock
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.core.app.ActivityCompat
import androidx.core.app.NotificationManagerCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import com.briqt.moke.R
import com.briqt.moke.terminal.AlertToggleAction
import com.briqt.moke.terminal.BackgroundKeepalive
import com.briqt.moke.terminal.MokeSessionService
import com.briqt.moke.terminal.TermSession
import com.briqt.moke.terminal.TerminalAlerts
import kotlinx.coroutines.delay

/** Turns notifications of sessions that want the user on or off, after asking the system for what it takes. */
@Composable
internal fun rememberAlertSwitch(onAlerts: (Boolean) -> Unit): (Boolean) -> Unit {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    var pending by rememberSaveable { mutableStateOf(false) }
    var wasRationaleBefore by rememberSaveable { mutableStateOf(false) }
    var launchElapsedMs by rememberSaveable { mutableLongStateOf(0L) }
    val allowed = rememberSystemState(query = BackgroundKeepalive::isAlertNotificationChannelEnabled)

    LaunchedEffect(pending, allowed) {
        if (pending && allowed) {
            pending = false
            onAlerts(true)
        }
    }
    LaunchedEffect(pending, lifecycleOwner) {
        if (!pending) return@LaunchedEffect
        lifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            delay(950)
            if (pending && !BackgroundKeepalive.isAlertNotificationChannelEnabled(context)) pending = false
        }
    }

    fun shouldShowRationale() = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
        BackgroundKeepalive.findActivity(context)?.let {
            ActivityCompat.shouldShowRequestPermissionRationale(it, Manifest.permission.POST_NOTIFICATIONS)
        } == true

    fun systemNotificationsEnabled() =
        runCatching { NotificationManagerCompat.from(context).areNotificationsEnabled() }.getOrDefault(false)

    fun apply(action: AlertToggleAction, launchPermission: () -> Unit) {
        pending = action == AlertToggleAction.OPEN_APP_NOTIFICATION_SETTINGS || action == AlertToggleAction.OPEN_ALERT_CHANNEL_SETTINGS
        when (action) {
            AlertToggleAction.ENABLE -> onAlerts(true)
            AlertToggleAction.DISABLE -> onAlerts(false)
            AlertToggleAction.REQUEST_PERMISSION -> launchPermission()
            AlertToggleAction.OPEN_APP_NOTIFICATION_SETTINGS -> BackgroundKeepalive.openAppNotificationSettings(context)
            AlertToggleAction.OPEN_ALERT_CHANNEL_SETTINGS -> BackgroundKeepalive.openAlertNotificationChannelSettings(context)
        }
    }

    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) MokeSessionService.syncOngoingNotificationIfRunning()
        val isRationaleAfter = shouldShowRationale()
        val rationaleEverSeen = BackgroundKeepalive.wasNotifRationaleEverSeen(context)
        BackgroundKeepalive.recordNotifRationaleIfSeen(context, wasRationaleBefore || isRationaleAfter)
        apply(BackgroundKeepalive.decideAlertPermissionResult(
            granted = granted,
            systemNotificationsEnabled = systemNotificationsEnabled(),
            alertChannelEnabled = BackgroundKeepalive.isAlertNotificationChannelEnabled(context),
            wasRationaleBefore = wasRationaleBefore,
            isRationaleAfter = isRationaleAfter,
            rationaleEverSeen = rationaleEverSeen,
            elapsedMs = SystemClock.elapsedRealtime() - launchElapsedMs,
        )) {}
    }

    return { on ->
        apply(BackgroundKeepalive.decideAlertToggle(
            wantChecked = on,
            permissionGranted = BackgroundKeepalive.isPostNotificationsPermissionGranted(context),
            systemNotificationsEnabled = systemNotificationsEnabled(),
            alertChannelEnabled = BackgroundKeepalive.isAlertNotificationChannelEnabled(context),
        )) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                wasRationaleBefore = shouldShowRationale()
                BackgroundKeepalive.recordNotifRationaleIfSeen(context, wasRationaleBefore)
                launchElapsedMs = SystemClock.elapsedRealtime()
                launcher.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
        }
    }
}

/**
 * Offers notifications over the terminal of a session that asked for the user when the system let none through. Shown on
 * one visit per installation. It waits until the top of the terminal is [clear], and never changes the terminal's size.
 */
@Composable
internal fun AlertOffer(ts: TermSession, clear: Boolean, onAlerts: (Boolean) -> Unit, modifier: Modifier = Modifier) {
    val unheard by ts.unheard.collectAsState()
    if (!unheard) return
    val context = LocalContext.current
    var open by rememberSaveable {
        mutableStateOf(TerminalAlerts.lacksPermission(context) && !BackgroundKeepalive.wereAlertsOffered(context))
    }
    // Outlives the card: the system answers after it is gone.
    val switchAlerts = rememberAlertSwitch(onAlerts)
    if (!open || !clear) return
    LaunchedEffect(Unit) { BackgroundKeepalive.recordAlertsOffered(context) }
    FloatingCard(modifier) {
        Column(Modifier.padding(start = 16.dp, end = 8.dp, top = 12.dp, bottom = 6.dp)) {
            Text(stringResource(R.string.alerts_offer_title), Modifier.padding(end = 8.dp), style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.Medium)
            Text(
                stringResource(R.string.alerts_offer_body), Modifier.padding(end = 8.dp),
                style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            FlowRow(Modifier.fillMaxWidth(), Arrangement.spacedBy(4.dp, Alignment.End), itemVerticalAlignment = Alignment.CenterVertically) {
                TextButton(onClick = { open = false }) { Text(stringResource(R.string.action_not_again)) }
                MokeButton(onClick = { open = false; switchAlerts(true) }) { Text(stringResource(R.string.action_allow)) }
            }
        }
    }
}
