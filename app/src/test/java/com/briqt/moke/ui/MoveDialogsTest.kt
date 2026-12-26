package com.briqt.moke.ui

import android.app.Application
import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.Composable
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.node.RootForTest
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.core.view.allViews
import androidx.test.core.app.ApplicationProvider
import com.briqt.moke.R
import com.briqt.moke.move.Exchange
import com.briqt.moke.move.Moved
import com.briqt.moke.move.Mover
import com.briqt.moke.move.Part
import com.briqt.moke.ui.theme.MokeTheme
import com.briqt.moke.update.UpdateInstaller
import com.briqt.moke.update.releasePackageUrl
import java.time.Duration
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowChoreographer
import org.robolectric.shadows.ShadowDialog

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class MoveDialogsTest {
    private val app = ApplicationProvider.getApplicationContext<Application>()

    private fun nodes(node: SemanticsNode): List<SemanticsNode> = listOf(node) + node.children.flatMap(::nodes)
    private fun SemanticsNode.text() = config.getOrNull(SemanticsProperties.Text)?.firstOrNull()?.text

    private fun renderDialog(
        content: @Composable () -> Unit,
        check: (List<SemanticsNode>) -> Unit,
    ) {
        ShadowChoreographer.setPaused(true)
        ShadowChoreographer.setFrameDelay(Duration.ofMillis(16))
        val activity = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        try {
            activity.get().setContent { MokeTheme(darkTheme = false) { content() } }
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(300))
            fun root() = (ShadowDialog.getLatestDialog()?.takeIf { it.isShowing }?.window ?: activity.get().window)
                .decorView.allViews.filterIsInstance<RootForTest>().single()
            repeat(6) {
                Snapshot.sendApplyNotifications()
                shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(32))
                root().measureAndLayoutForTest()
            }
            val root = root()
            root.updateSemanticsForTest()
            check(nodes(root.semanticsOwner.unmergedRootSemanticsNode))
        } finally {
            activity.pause().stop().destroy()
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(50))
        }
    }

    private fun List<SemanticsNode>.tap(labelRes: Int) {
        val label = app.getString(labelRes)
        val target = single { node ->
            SemanticsActions.OnClick in node.config && nodes(node).any { it.text() == label }
        }
        assertTrue(target.config[SemanticsActions.OnClick].action!!.invoke())
    }

    @Test fun settingsEntryHidesUninstallOnPartialImport() {
        val full = Moved(hosts = 2, keys = 1, networks = 0, fonts = 0, unreadable = emptySet(), allowed = emptySet(), id = "one")
        val partial = Moved(hosts = 2, keys = 0, networks = 0, fonts = 0, unreadable = setOf(Part.KEYS), allowed = emptySet(), id = "one")

        assertEquals(NewSettingsEntryKind.NONE, chooseNewSettingsEntry(Mover.Other.NONE, null, null))
        assertEquals(NewSettingsEntryKind.NONE, chooseNewSettingsEntry(Mover.Other.NONE, full, true))
        assertEquals(NewSettingsEntryKind.IMPORT, chooseNewSettingsEntry(Mover.Other.READY, null, null))
        assertEquals(NewSettingsEntryKind.IMPORT, chooseNewSettingsEntry(Mover.Other.TOO_OLD, null, null))
        assertEquals(NewSettingsEntryKind.UNINSTALL, chooseNewSettingsEntry(Mover.Other.READY, full, true))
        assertEquals("not asked yet", NewSettingsEntryKind.NONE, chooseNewSettingsEntry(Mover.Other.READY, full, null))
        assertEquals("that one has something else", NewSettingsEntryKind.IMPORT, chooseNewSettingsEntry(Mover.Other.READY, full, false))
        assertEquals(NewSettingsEntryKind.IMPORT, chooseNewSettingsEntry(Mover.Other.READY, partial, true))
    }

    @Test fun theUserIsToldWhatMovesAndWhatBecomesOfTheOldApp() {
        val pressed = mutableListOf<String>()
        renderDialog({ MoveStartPage(onStart = { pressed += "start" }, onNotNow = { pressed += "not now" }) }) { all ->
            val texts = all.mapNotNull { it.text() }
            for (part in Part.entries) assertTrue("$part", texts.any { app.getString(partLabelRes(part)) in it })
            assertTrue(app.getString(R.string.move_start_after) in texts)
            all.tap(R.string.move_action_start)
            all.tap(R.string.move_action_not_now)
            assertFalse(app.getString(R.string.move_start_update_old) in texts)
        }
        assertEquals(listOf("start", "not now"), pressed)
    }

    @Test fun theSameScreenSaysSoWhenTheOldAppHasToBeUpdatedFirst() {
        var started = 0
        renderDialog({ MoveStartPage(onStart = { started++ }, onNotNow = {}, updatesOld = true) }) { all ->
            val texts = all.mapNotNull { it.text() }
            assertTrue(app.getString(R.string.move_start_update_old) in texts)
            assertTrue(app.getString(R.string.move_start_after) in texts)
            assertFalse(app.getString(R.string.move_action_start) in texts)
            all.tap(R.string.move_action_update_old)
        }
        assertEquals(1, started)
    }

    @Test fun failureMappingsAndTheOfferedRelease() {
        assertEquals(R.string.move_err_tailscale_busy, moverFailureMessageRes(Mover.Failure.BUSY))
        assertEquals(R.string.move_err_changed, moverFailureMessageRes(Mover.Failure.CHANGING))
        assertEquals(R.string.move_err_read_old, moverFailureMessageRes(Mover.Failure.UNREADABLE))
        assertEquals(R.string.store_failure_io, moverFailureMessageRes(Mover.Failure.NO_SPACE))
        assertEquals(R.string.move_err_newer, moverFailureMessageRes(Mover.Failure.NEWER))
        assertEquals(R.string.move_wake_failed_body, moverFailureMessageRes(Mover.Failure.UNREACHABLE))

        assertEquals("v0.3.0", lastLegacyRelease.tag)
        assertEquals("https://github.com/briqt/moke-terminal/releases/download/v0.3.0/moke-terminal-v0.3.0.apk",
            releasePackageUrl(lastLegacyRelease.tag))
    }

    @Test fun screen4bShowsSummaryOnlyMissingPermissionsAndUninstall() {
        val moved = Moved(
            hosts = 3,
            keys = 1,
            networks = 2,
            fonts = 0,
            unreadable = emptySet(),
            allowed = setOf(Exchange.BATTERY, Exchange.NOTIFICATIONS),
            id = "one",
        )
        val missing = missingMovedPermissions(moved.allowed, ignoringBattery = true, notificationsAllowed = false)
        assertFalse(missing.battery)
        assertTrue(missing.notifications)

        var uninstallTapped = 0
        renderDialog({
            MoveResultDialog(
                moved = moved,
                work = 2 to 0,
                missingPermissions = missing,
                relogin = emptyList(),
                mayUninstall = true,
                onAllowBattery = {},
                onAllowNotifications = {},
                onUninstallOld = { uninstallTapped++ },
                onRetry = {},
                onDone = {},
            )
        }) { all ->
            val texts = all.mapNotNull { it.text() }
            assertTrue(texts.any { it == app.getString(R.string.move_done_title) })
            assertTrue(texts.any { it == app.getString(R.string.move_perm_heading) })
            assertTrue(texts.any { it == app.getString(R.string.move_perm_notifications) })
            assertFalse(texts.any { it == app.getString(R.string.ignore_battery_optimizations) })
            assertTrue(texts.any { it == app.getString(R.string.move_done_uninstall_hint) })
            assertTrue(app.resources.getQuantityString(R.plurals.move_moved_sessions, 2, 2) in texts)
            all.tap(R.string.move_action_uninstall_old)
            assertEquals(1, uninstallTapped)
        }
    }

    @Test fun screen4cNeverShowsUninstallHintOrButton() {
        val partial = Moved(
            hosts = 2,
            keys = 0,
            networks = 0,
            fonts = 0,
            unreadable = setOf(Part.KEYS, Part.TAILNETS),
            allowed = emptySet(),
            id = "one",
        )
        var retryTapped = 0
        renderDialog({
            MoveResultDialog(
                moved = partial,
                missingPermissions = MissingMovedPermissions(battery = false, notifications = false),
                relogin = listOf("office", "home"),
                mayUninstall = true,
                onAllowBattery = {},
                onAllowNotifications = {},
                onUninstallOld = { error("Uninstall must not be offered on partial import") },
                onRetry = { retryTapped++ },
                onDone = {},
            )
        }) { all ->
            val texts = all.mapNotNull { it.text() }
            assertTrue(texts.any { it == app.getString(R.string.move_partial_title) })
            assertTrue(texts.any { app.getString(R.string.sync_cat_keys) in it && app.getString(R.string.move_cat_tailscale_login) in it })
            assertTrue(texts.any { it.startsWith("Log in again") && "office" in it && "home" in it })
            assertFalse(texts.any { it == app.getString(R.string.move_done_uninstall_hint) })
            assertFalse(texts.any { it == app.getString(R.string.move_action_uninstall_old) })
            assertFalse(texts.any { it == app.getString(R.string.move_perm_heading) })
            all.tap(R.string.action_retry)
            assertEquals(1, retryTapped)
        }
    }

    @Test fun aFailedMoveLeadsToTheOldAppOrToAnotherTry() {
        var openedOld = 0
        renderDialog({
            MoveFailedDialog(
                reason = Mover.Failure.BUSY,
                onOpenOld = { openedOld++ },
                onRetry = {},
                onLater = {},
            )
        }) { all ->
            val texts = all.mapNotNull { it.text() }
            assertTrue(texts.any { it == app.getString(R.string.move_err_tailscale_busy) })
            all.tap(R.string.move_action_open_old)
            assertEquals(1, openedOld)
        }

        renderDialog({
            MoveFailedDialog(
                reason = Mover.Failure.NEWER,
                onOpenOld = {},
                onRetry = {},
                onLater = {},
            )
        }) { all ->
            val texts = all.mapNotNull { it.text() }
            assertTrue(texts.any { it == app.getString(R.string.move_err_newer) })
            assertFalse(texts.any { it == app.getString(R.string.move_action_open_old) })
        }

        var wakeOpenOld = 0
        renderDialog({
            WakeOldAppDialog(onOpenOld = { wakeOpenOld++ }, onRetry = {}, onLater = {})
        }) { all ->
            val texts = all.mapNotNull { it.text() }
            assertTrue(texts.any { it == app.getString(R.string.move_wake_failed_title) })
            all.tap(R.string.move_action_open_old)
            assertEquals(1, wakeOpenOld)
        }
    }

    @Test fun theNewAppIsOfferedByTheOldOne() {
        val pressed = mutableListOf<String>()
        renderDialog({ OpenNewAppDialog(onOpen = { pressed += "open" }, onLater = { pressed += "later" }) }) { all ->
            assertTrue(app.getString(R.string.move_old_installed_body) in all.mapNotNull { it.text() })
            all.tap(R.string.move_action_open_new)
            all.tap(R.string.move_action_later)
        }
        assertEquals(listOf("open", "later"), pressed)
    }

    @Test fun updatingTheOldAppSaysHowFarItIs() {
        val pressed = mutableListOf<String>()
        fun show(state: UpdateInstaller.State, check: (List<SemanticsNode>, List<String>) -> Unit) = renderDialog({
            UpdateOldDialog(state, endsSessions = false, onOpenSettings = { pressed += "settings" },
                onRetry = { pressed += "retry" }, onBrowser = { pressed += "browser" }, onCancel = { pressed += "cancel" })
        }) { all -> check(all, all.mapNotNull { it.text() }) }
        show(UpdateInstaller.State.Downloading(512L * 1024L, 1024L * 1024L)) { all, texts ->
            assertTrue(app.getString(R.string.move_update_old_title) in texts)
            assertTrue(texts.any { "50%" in it })
            all.tap(R.string.update_browser)
            all.tap(R.string.action_cancel)
        }
        show(UpdateInstaller.State.NeedsPermission) { all, texts ->
            assertTrue(app.getString(R.string.update_permission_text) in texts)
            assertFalse(app.getString(R.string.update_permission_restart) in texts)
            all.tap(R.string.update_open_settings)
        }
        show(UpdateInstaller.State.Failed(UpdateInstaller.Failure.VERIFY, installing = true)) { all, texts ->
            assertTrue(app.getString(R.string.update_err_verify) in texts)
            all.tap(R.string.action_retry)
        }
        // Declined at the system's question, or not begun: the screen behind it is enough.
        for (quiet in listOf(UpdateInstaller.State.Idle, UpdateInstaller.State.Ready(false))) show(quiet) { all, _ ->
            assertTrue(all.none { SemanticsActions.OnClick in it.config })
        }
        assertEquals(listOf("browser", "cancel", "settings", "retry"), pressed)
    }

    @Test fun remainingDialogsRenderExpectedTitlesAndActions() {
        renderDialog({ ImportingDialog() }) { all ->
            val texts = all.mapNotNull { it.text() }
            assertTrue(texts.any { it == app.getString(R.string.move_importing_title) })
            assertTrue(all.none { SemanticsActions.OnClick in it.config })
        }

        var replaced = 0
        renderDialog({ ReplaceDataDialog(onConfirm = { replaced++ }, onDismiss = {}) }) { all ->
            val texts = all.mapNotNull { it.text() }
            assertTrue(texts.any { it == app.getString(R.string.move_replace_title) })
            all.tap(R.string.move_action_replace_import)
            assertEquals(1, replaced)
        }

        var closed = 0
        renderDialog({ EndSessionsDialog(onClose = { closed++ }) }) { all ->
            val texts = all.mapNotNull { it.text() }
            assertTrue(texts.any { it == app.getString(R.string.move_end_sessions_title) })
            all.tap(R.string.action_close)
            assertEquals(1, closed)
        }
    }
}
