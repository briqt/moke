package com.briqt.moke.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key

/** A page of the settings, or one that is shown over them. */
@Composable
internal fun SettingsPage(app: AppPages, page: Screen, onBack: () -> Unit) {
    val vm = app.vm
    val nav = app.nav
    // Next to the menu that opened it there is nothing to go back to.
    val back = onBack.takeUnless { nav.room.panes && nav.room.menu && settingsParent(page) == null }
    when (page) {
        is Screen.Edit, is Screen.NetworkEdit, is Screen.KeyEdit, is Screen.SshImport, is Screen.SshImportKeys -> EditPage(app, page)
        is Screen.Appearance -> {
            val themeMode by vm.themeMode.collectAsState()
            val tone by vm.tone.collectAsState()
            val schemeId by vm.colorSchemeId.collectAsState()
            val lightSchemeId by vm.lightColorSchemeId.collectAsState()
            val schemeFollowsTheme by vm.schemeFollowsTheme.collectAsState()
            val effectiveSchemeId by vm.effectiveSchemeId.collectAsState()
            val primaryFontId by vm.primaryFontId.collectAsState()
            val fallbackFontId by vm.fallbackFontId.collectAsState()
            val fonts by vm.fontCatalog.collectAsState()
            val fontStates by vm.fontStates.collectAsState()
            val fontSizeSp by vm.fontSizeSp.collectAsState()
            val lineSpacing by vm.lineSpacing.collectAsState()
            val letterSpacing by vm.letterSpacing.collectAsState()
            val cursorStyle by vm.cursorStyle.collectAsState()
            val cursorBlink by vm.cursorBlink.collectAsState()
            AppearanceScreen(
                themeMode = themeMode,
                tone = tone,
                onThemeMode = { vm.setThemeMode(it) },
                onTone = { vm.setTone(it) },
                schemeId = schemeId,
                lightSchemeId = lightSchemeId,
                schemeFollowsTheme = schemeFollowsTheme,
                effectiveSchemeId = effectiveSchemeId,
                primaryFontId = primaryFontId,
                fallbackFontId = fallbackFontId,
                fonts = fonts,
                fontStates = fontStates,
                fontSizeSp = fontSizeSp,
                lineSpacing = lineSpacing,
                letterSpacing = letterSpacing,
                cursorStyle = cursorStyle,
                cursorBlink = cursorBlink,
                resolveTypeface = vm.fonts::resolveTypeface,
                onSelectScheme = { vm.setColorScheme(it) },
                onSelectLightScheme = { vm.setLightColorScheme(it) },
                onSchemeFollowsTheme = { vm.setSchemeFollowsTheme(it) },
                onSelectPrimary = { vm.setPrimaryFont(it) },
                onSelectFallback = { vm.setFallbackFont(it) },
                onFontSize = { vm.setFontSize(it) },
                onLineSpacing = { vm.setLineSpacing(it) },
                onLetterSpacing = { vm.setLetterSpacing(it) },
                onCursorStyle = { vm.setCursorStyle(it) },
                onCursorBlink = { vm.setCursorBlink(it) },
                onResetDefaults = { vm.resetAppearanceDefaults() },
                onOpenFonts = { nav.go(Screen.Fonts) },
                onBack = back,
            )
        }
        is Screen.Fonts -> {
            val primaryFontId by vm.primaryFontId.collectAsState()
            val fallbackFontId by vm.fallbackFontId.collectAsState()
            val fonts by vm.fontCatalog.collectAsState()
            val states by vm.fontStates.collectAsState()
            val importError by vm.importError.collectAsState()
            val importing by vm.importing.collectAsState()
            val importSuccess by vm.importSuccess.collectAsState()
            FontsScreen(
                primaryId = primaryFontId,
                fallbackId = fallbackFontId,
                fonts = fonts,
                states = states,
                onDownload = { vm.downloadFont(it) },
                onDelete = { vm.deleteFont(it) },
                onSetPrimary = { vm.setPrimaryFont(it) },
                onSetFallback = { vm.setFallbackFont(it) },
                onImport = { vm.importFont(it) },
                importError = importError,
                onClearImportError = { vm.clearImportError() },
                importing = importing,
                importSuccess = importSuccess,
                onClearImportSuccess = { vm.clearImportSuccess() },
                onBack = onBack,
            )
        }
        is Screen.TerminalSettings -> {
            val keyboardMode by vm.keyboardMode.collectAsState()
            val tmuxScrollSetup by vm.tmuxScrollSetup.collectAsState()
            val keepScreenOn by vm.keepScreenOn.collectAsState()
            val backgroundWakeLock by vm.backgroundWakeLock.collectAsState()
            val confirmClose by vm.confirmCloseSession.collectAsState()
            val remoteCloseAction by vm.remoteCloseAction.collectAsState()
            val autoTrustNewHostKey by vm.autoTrustNewHostKey.collectAsState()
            val terminalAlerts by vm.terminalAlerts.collectAsState()
            val extraKeysLayout by vm.extraKeysLayout.collectAsState()
            TerminalSettingsScreen(
                keyboardMode = keyboardMode,
                tmuxScrollSetup = tmuxScrollSetup,
                keepScreenOn = keepScreenOn,
                backgroundWakeLock = backgroundWakeLock,
                confirmClose = confirmClose,
                remoteCloseAction = remoteCloseAction,
                autoTrustNewHostKey = autoTrustNewHostKey,
                terminalAlerts = terminalAlerts,
                onTerminalAlerts = { vm.setTerminalAlerts(it) },
                onKeyboardMode = { vm.setKeyboardMode(it) },
                onTmuxScrollSetup = { vm.setTmuxScrollSetup(it) },
                onKeepScreenOn = { vm.setKeepScreenOn(it) },
                onBackgroundWakeLock = { vm.setBackgroundWakeLock(it) },
                onConfirmClose = { vm.setConfirmCloseSession(it) },
                onRemoteCloseAction = { vm.setRemoteCloseAction(it) },
                onAutoTrustNewHostKey = { vm.setAutoTrustNewHostKey(it) },
                extraKeysLayout = extraKeysLayout,
                onOpenExtraKeys = { nav.go(Screen.ExtraKeysSettings) },
                onBack = back,
            )
        }
        is Screen.ExtraKeysSettings -> {
            val layout by vm.extraKeysLayout.collectAsState()
            ExtraKeysSettingsScreen(stored = layout, onChange = { vm.setExtraKeysLayout(it) }, onBack = onBack)
        }
        is Screen.Keys -> {
            val keys by vm.keys.collectAsState()
            val keysState by vm.keysState.collectAsState()
            KeysScreen(
                keys = keys,
                keyState = keysState,
                hostsUsing = vm::hostsUsingKey,
                onAdd = { mode -> nav.go(Screen.KeyEdit(null, mode, Screen.Keys)) },
                onOpen = { entry -> nav.go(Screen.KeyEdit(entry.id, KeyCreateMode.GENERATE, Screen.Keys)) },
                onDelete = vm::deleteKey,
                onRetry = vm::retryNetworkReads,
                onBack = back,
            )
        }
        is Screen.Networks -> {
            val networks by vm.networks.collectAsState()
            val networkLive by vm.networkLive.collectAsState()
            val loginFlows by vm.loginFlows.collectAsState()
            val networksState by vm.networksState.collectAsState()
            NetworksScreen(
                networks = networks,
                live = networkLive,
                loginFlows = loginFlows,
                onWatch = vm::watchNetworks,
                onAdd = { kind -> nav.go(Screen.NetworkEdit(kind, null, Screen.Networks)) },
                onOpen = { e -> nav.go(Screen.NetworkEdit(e.kind, e.id, Screen.Networks)) },
                onBack = back,
                networkState = networksState,
                onRetry = vm::retryNetworkReads,
            )
        }
        is Screen.Sync -> {
            val syncSettings by vm.syncSettings.collectAsState()
            val backupOp by vm.backupOp.collectAsState()
            SyncScreen(
                state = syncSettings,
                deleting = backupOp == MokeViewModel.BackupOp.DELETE,
                onList = vm.sync::list,
                onUpload = vm.sync::upload,
                onRetryConfig = vm.sync::retryConfig,
                onSetup = { nav.go(Screen.SyncSetup) },
                onOpen = { nav.go(Screen.SyncBackup(it)) },
                onBack = back,
            )
        }
        is Screen.SyncSetup -> {
            val syncSettings by vm.syncSettings.collectAsState()
            WebDavEditScreen(
                initial = (syncSettings as? MokeViewModel.SyncSettingsState.Ready)?.settings,
                onSave = vm.sync::testAndSave,
                onRemove = vm.sync::clearSettings,
                onClose = { app.leave(page, Screen.Sync) },
            )
        }
        is Screen.SyncBackup -> key(page.visit) {
            val restoreRun by vm.restoreRun.collectAsState()
            val backupOp by vm.backupOp.collectAsState()
            val networkLive by vm.networkLive.collectAsState()
            val loginFlows by vm.loginFlows.collectAsState()
            BackupScreen(
                backup = page.backup,
                onDownload = vm.sync::download,
                onDecrypt = vm.sync::open,
                onRelease = vm.sync::close,
                onPlan = vm.sync::plan,
                liveSessionsUsing = vm::liveSessionsUsing,
                fileNetworks = fileNetworks(vm),
                run = restoreRun?.takeIf { it.visit == page.visit },
                busy = backupOp,
                onStartRestore = { plan -> vm.startRestore(page.visit, plan) },
                onClearRun = { vm.clearRestore(page.visit) },
                onDelete = vm::deleteBackup,
                networkLive = networkLive,
                loginFlows = loginFlows,
                onWatchNetworks = vm::watchNetworks,
                onLogin = { e -> nav.go(Screen.NetworkEdit(e.kind, e.id, page)) },
                onDone = { vm.clearRestore(page.visit); nav.go(Screen.Sync) },
                onBack = onBack,
            )
        }
        is Screen.About -> {
            val updateInfo by vm.updateInfo.collectAsState()
            val includePrerelease by vm.includePrerelease.collectAsState()
            val crashReports by vm.crashReports.collectAsState()
            AboutScreen(
                updateInfo = updateInfo,
                includePrerelease = includePrerelease,
                onUpdate = vm::openUpdate,
                updateStep = updateStep(vm.updates),
                onOffered = vm.updates::offered,
                onIncludePrerelease = { vm.setIncludePrerelease(it) },
                crashReportCount = crashReports.size,
                onOpenDiagnostics = { nav.go(Screen.Diagnostics(back = Screen.About)) },
                onOpenLicenses = { nav.go(Screen.Licenses) },
                onBack = back,
            )
        }
        is Screen.Licenses -> LicensesScreen(onBack = onBack)
        is Screen.Diagnostics -> {
            val crashReports by vm.crashReports.collectAsState()
            DiagnosticsScreen(
                reports = crashReports,
                initialReportId = page.initialReportId,
                onRefresh = { vm.refreshCrashReports() },
                onUpload = { id -> vm.uploadCrashReport(id) },
                onClearAll = { vm.clearCrashReports() },
                onBack = onBack,
            )
        }
        else -> Unit
    }
}
