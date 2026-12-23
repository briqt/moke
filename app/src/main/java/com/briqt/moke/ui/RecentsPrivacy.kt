package com.briqt.moke.ui

import android.app.Activity
import android.os.Build
import android.view.Window
import android.view.WindowManager.LayoutParams.FLAG_SECURE
import androidx.activity.compose.LocalActivity
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.window.DialogWindowProvider
import java.util.WeakHashMap

/**
 * While this is shown, the recent apps screen gets no picture of the app. Android 13 can leave out just that. Before it,
 * the window has to refuse every screenshot, so those the user takes fail too until this is gone again.
 */
@Composable
internal fun KeepOutOfRecents() {
    val activity = LocalActivity.current ?: return
    // A full-screen layer over a page is a window of its own.
    val layer = (LocalView.current.parent as? DialogWindowProvider)?.window
    DisposableEffect(activity, layer) {
        val windows = listOfNotNull(activity.window, layer)
        fun hide(on: Boolean) = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) activity.hideFromRecents(on)
            else windows.forEach { it.refuseScreenshots(on) }
        hide(true)
        onDispose { hide(false) }
    }
}

/** How many secrets are in plain view, for each activity or window. Main thread only. */
private val shown = WeakHashMap<Any, Int>()

/** Whether [owner] went from none to some or back. */
private fun count(owner: Any, on: Boolean): Boolean {
    val before = shown[owner] ?: 0
    val now = before + if (on) 1 else -1
    shown[owner] = now
    return (before == 0) != (now == 0)
}

@androidx.annotation.RequiresApi(Build.VERSION_CODES.TIRAMISU)
private fun Activity.hideFromRecents(on: Boolean) {
    if (count(this, on)) setRecentsScreenshotEnabled(!on)
}

internal fun Window.refuseScreenshots(on: Boolean) {
    if (count(this, on)) if (on) addFlags(FLAG_SECURE) else clearFlags(FLAG_SECURE)
}
