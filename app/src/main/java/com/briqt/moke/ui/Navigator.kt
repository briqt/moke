package com.briqt.moke.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf

/**
 * Where the user is. A page moves on by itself with [change]; what is beside it uses [leave], which lets a page with a
 * draft ask first.
 */
@Stable
internal class Navigator {
    var workspace by mutableStateOf(Workspace())
        private set
    var room by mutableStateOf(WorkspaceRoom.ONE)
        private set
    /** Another object with every page that is opened, so that a late answer can tell whether it is still wanted. */
    var visit by mutableStateOf(Any())
        private set
    private val drafts = mutableListOf<(() -> Unit) -> Unit>()

    val screen: Screen get() = workspace.screen

    fun change(step: Workspace.() -> Workspace) {
        val before = workspace
        val next = before.step()
        if (next.screen !== before.screen || next.screen == Screen.Home && next.tab != before.tab) visit = Any()
        workspace = next
    }

    fun go(next: Screen) = change { go(next) }

    /** Asks the page for its draft if [step] would take it away. */
    fun leave(step: Workspace.() -> Workspace) {
        if (workspace.step().screen === workspace.screen) change(step) else ask { change(step) }
    }

    /** Runs [then] at once, or when the user gave up the draft of the page. */
    fun ask(then: () -> Unit) { drafts.lastOrNull()?.invoke(then) ?: then() }

    fun resize(next: WorkspaceRoom) {
        val before = room
        room = next
        change { fit(next, before) }
    }

    /** The font changed, which decides only about what is opened from now on. */
    fun measure(next: WorkspaceRoom) { room = next }

    fun guard(asks: (() -> Unit) -> Unit): () -> Unit {
        drafts += asks
        return { drafts -= asks }
    }
}

internal val LocalNavigator = staticCompositionLocalOf<Navigator?> { null }

/** While this is shown, whatever leads away from the page goes through [asks]. */
@Composable
internal fun LeaveGuard(asks: (then: () -> Unit) -> Unit) {
    val current by rememberUpdatedState(asks)
    val navigator = LocalNavigator.current ?: return
    DisposableEffect(navigator) {
        val end = navigator.guard { current(it) }
        onDispose { end() }
    }
}
