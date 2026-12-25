package com.briqt.moke.ui

import androidx.compose.runtime.Composable
import com.briqt.moke.terminal.TmuxSelection
import com.briqt.moke.terminal.TmuxSession
import com.briqt.moke.terminal.TmuxLaunchPolicy
import com.briqt.moke.terminal.TmuxUiState

/** Selecting an existing session and strictly creating a new one are separate operations. */
@Composable
internal fun TmuxPickerDialog(
    state: TmuxUiState,
    targetLabel: String,
    defaultName: String,
    onPick: suspend (TmuxSelection) -> Boolean,
    onNew: suspend (String) -> Boolean,
    onRefresh: () -> Unit,
    onPlainShell: () -> Unit,
    onPresented: (() -> Unit)? = null,
    place: (TmuxSession) -> RemotePlace = { RemotePlace() },
    lastOpened: LastOpenedRemote? = null,
) {
    TmuxSessionSheet(
        state = state,
        targetLabel = targetLabel,
        defaultName = defaultName,
        onDismiss = onPlainShell,
        onRefresh = onRefresh,
        onOpen = onPick,
        // Success is owned by the caller's picker state; never open a plain shell on success.
        onOpened = {},
        onNew = onNew,
        onReturnCurrent = onPlainShell,
        onPlainShell = onPlainShell.takeIf { TmuxLaunchPolicy.offersPlainShell(state) },
        onPresented = onPresented,
        place = place,
        lastOpened = lastOpened,
    )
}
