package com.briqt.moke.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.SheetValue
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalWindowInfo

/** The sessions that are open here, or those at one host. The second takes the place of the first in the same sheet. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun AppSheets(app: AppPages) {
    val sheet = app.sheet ?: return
    // Something is under way in it, and what comes of that is told there.
    val held = remember { mutableStateOf(false) }
    val state = rememberModalBottomSheetState(skipPartiallyExpanded = true, confirmValueChange = { it != SheetValue.Hidden || !held.value })
    val close = { app.sheet = null }
    MokeSheet(onDismissRequest = { if (!held.value) close() }, sheetState = state) {
        Column(Modifier.heightIn(max = LocalWindowInfo.current.containerDpSize.height * 0.75f)) {
            when (sheet) {
                AppSheet.Sessions -> SessionSwitcher(app, held, onDismiss = close)
                is AppSheet.Remote -> {
                    val sessions by app.vm.sessions.sessions.collectAsState()
                    val gone = sessions.none { it === sheet.source }
                    LaunchedEffect(gone) { if (gone) close() }
                    val back = { app.sheet = if (sheet.over) AppSheet.Sessions else null }
                    BackHandler(sheet.over && !held.value, back)
                    if (!gone) RemoteSessionList(app, sheet.source, held, onBack = back, onDone = close)
                }
            }
        }
    }
}
