package com.briqt.moke.ui

import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Scaffold
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import com.briqt.moke.R
import com.briqt.moke.data.KeyboardMode
import com.briqt.moke.data.RemoteCloseAction
import com.briqt.moke.terminal.BackgroundKeepalive
import com.briqt.moke.terminal.MokeSessionService
import com.briqt.moke.ui.theme.MokeDimens
import com.briqt.moke.ui.theme.MokeIcons

private data class NotificationSystemState(
    val appAllowed: Boolean,
    val sessionChannelEnabled: Boolean,
    val alertChannelEnabled: Boolean,
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun TerminalSettingsScreen(
    keyboardMode: KeyboardMode,
    tmuxScrollSetup: Boolean,
    keepScreenOn: Boolean,
    backgroundWakeLock: Boolean,
    confirmClose: Boolean,
    remoteCloseAction: RemoteCloseAction,
    autoTrustNewHostKey: Boolean,
    terminalAlerts: Boolean,
    extraKeysLayout: String,
    onOpenExtraKeys: () -> Unit,
    onTerminalAlerts: (Boolean) -> Unit,
    onKeyboardMode: (KeyboardMode) -> Unit,
    onTmuxScrollSetup: (Boolean) -> Unit,
    onKeepScreenOn: (Boolean) -> Unit,
    onBackgroundWakeLock: (Boolean) -> Unit,
    onConfirmClose: (Boolean) -> Unit,
    onRemoteCloseAction: (RemoteCloseAction) -> Unit,
    onAutoTrustNewHostKey: (Boolean) -> Unit,
    onBack: (() -> Unit)?,
) {
    val context = LocalContext.current
    val extraKeyConfig = remember(extraKeysLayout) { ExtraKeyLayout.parseConfig(extraKeysLayout) }
    val switchAlerts = rememberAlertSwitch(onTerminalAlerts)

    val ignoringBatteryOptimizations = rememberIgnoringBatteryOptimizations()
    val notifState = rememberSystemState { ctx ->
        NotificationSystemState(
            appAllowed = BackgroundKeepalive.areAppNotificationsAllowed(ctx),
            sessionChannelEnabled = BackgroundKeepalive.isSessionNotificationChannelEnabled(ctx),
            alertChannelEnabled = BackgroundKeepalive.isAlertNotificationChannelEnabled(ctx),
        )
    }

    val alertsOn = BackgroundKeepalive.effectiveTerminalAlertsChecked(
        prefEnabled = terminalAlerts,
        appNotificationsAllowed = notifState.appAllowed,
        alertChannelEnabled = notifState.alertChannelEnabled,
    )

    LaunchedEffect(notifState.sessionChannelEnabled) {
        if (notifState.sessionChannelEnabled) {
            MokeSessionService.syncOngoingNotificationIfRunning()
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { TopBarTitle(stringResource(R.string.menu_terminal_input)) },
                navigationIcon = { BackButton(onBack) },
                expandedHeight = MokeDimens.topBarHeight,
                colors = mokeTopBarColors(),
            )
        },
    ) { padding ->
        CenteredScrollColumn(
            contentPadding = padding,
        ) {
            SectionHeader(stringResource(R.string.section_input_scrolling))
            SettingsGroup {
                DropdownSettingRow(
                    icon = MokeIcons.KeyboardAlt,
                    title = stringResource(R.string.keyboard_mode),
                    options = KeyboardMode.entries.map { m ->
                        DropdownOption(
                            id = m.name,
                            title = stringResource(keyboardModeLabel(m)),
                            subtitle = stringResource(keyboardModeDesc(m)),
                        )
                    },
                    selectedId = keyboardMode.name,
                    onSelect = { name ->
                        KeyboardMode.entries.firstOrNull { it.name == name }?.let(onKeyboardMode)
                    },
                )
                NavRow(
                    MokeIcons.Keyboard,
                    stringResource(R.string.menu_extra_keys),
                    stringResource(
                        R.string.extra_keys_summary_format,
                        extraKeyConfig.columns,
                        stringResource(extraKeyHeightLabelRes(extraKeyConfig.height)),
                    ),
                    onClick = onOpenExtraKeys,
                )
                SwitchRow(
                    icon = MokeIcons.SwipeVertical,
                    title = stringResource(R.string.menu_tmux_scroll_setup),
                    subtitle = stringResource(R.string.menu_tmux_scroll_setup_desc),
                    checked = tmuxScrollSetup,
                    onCheckedChange = onTmuxScrollSetup,
                )
            }
            SectionHeader(stringResource(R.string.section_background_notifications))
            SettingsGroup {
                SwitchRow(
                    icon = MokeIcons.Battery,
                    title = stringResource(R.string.ignore_battery_optimizations),
                    subtitle = stringResource(R.string.ignore_battery_optimizations_desc),
                    checked = ignoringBatteryOptimizations,
                    onCheckedChange = {
                        if (!ignoringBatteryOptimizations) {
                            BackgroundKeepalive.requestIgnoreBatteryOptimizations(context)
                        } else {
                            BackgroundKeepalive.openAppDetailsSettings(context)
                        }
                    },
                )
                SwitchRow(
                    icon = MokeIcons.Bolt,
                    title = stringResource(R.string.menu_background_wakelock),
                    subtitle = stringResource(R.string.menu_background_wakelock_desc),
                    checked = backgroundWakeLock,
                    onCheckedChange = onBackgroundWakeLock,
                )
                SwitchRow(
                    icon = MokeIcons.NotificationsActive,
                    title = stringResource(R.string.menu_terminal_alerts),
                    subtitle = stringResource(R.string.menu_terminal_alerts_desc),
                    checked = alertsOn,
                    onCheckedChange = switchAlerts,
                )
                if (notifState.appAllowed) {
                    SwitchRow(
                        icon = MokeIcons.Notifications,
                        title = stringResource(R.string.menu_ongoing_notification),
                        checked = notifState.sessionChannelEnabled,
                        onCheckedChange = {
                            BackgroundKeepalive.openSessionNotificationChannelSettings(context)
                        },
                    )
                }
            }
            if (alertsOn) {
                val language = LocalConfiguration.current.locales[0].language
                RowsNote(stringResource(R.string.alerts_not_received)) { openWebUrl(context, alertHelpUrl(language)) }
            }
            SectionHeader(stringResource(R.string.section_sessions))
            SettingsGroup {
                SwitchRow(
                    icon = MokeIcons.LightMode,
                    title = stringResource(R.string.menu_keep_screen_on),
                    checked = keepScreenOn,
                    onCheckedChange = onKeepScreenOn,
                )
                SwitchRow(
                    icon = MokeIcons.Help,
                    title = stringResource(R.string.menu_confirm_close),
                    subtitle = stringResource(R.string.menu_confirm_close_desc),
                    checked = confirmClose,
                    onCheckedChange = onConfirmClose,
                )
                DropdownSettingRow(
                    icon = MokeIcons.LinkOff,
                    title = stringResource(R.string.menu_remote_close_action),
                    subtitle = if (remoteCloseAction == RemoteCloseAction.END) stringResource(R.string.remote_close_end_warning) else "",
                    subtitleError = remoteCloseAction == RemoteCloseAction.END,
                    options = RemoteCloseAction.entries.map { action ->
                        DropdownOption(
                            id = action.name,
                            title = stringResource(remoteCloseActionLabel(action)),
                        )
                    },
                    selectedId = remoteCloseAction.name,
                    onSelect = { name ->
                        RemoteCloseAction.entries.firstOrNull { it.name == name }?.let(onRemoteCloseAction)
                    },
                )
            }
            SectionHeader(stringResource(R.string.section_host_verification))
            SettingsGroup {
                SwitchRow(
                    icon = MokeIcons.Shield,
                    title = stringResource(R.string.menu_auto_trust_hostkey),
                    subtitle = stringResource(R.string.menu_auto_trust_hostkey_desc),
                    checked = autoTrustNewHostKey,
                    onCheckedChange = onAutoTrustNewHostKey,
                )
            }
        }
    }
}
