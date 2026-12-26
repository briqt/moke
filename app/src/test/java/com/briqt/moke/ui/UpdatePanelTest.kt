package com.briqt.moke.ui

import android.app.Application
import android.os.Looper
import android.view.inspector.WindowInspector
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.ui.node.RootForTest
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.core.view.allViews
import androidx.test.core.app.ApplicationProvider
import com.briqt.moke.R
import com.briqt.moke.ui.theme.MokeTheme
import com.briqt.moke.update.ApkSessionInstaller
import com.briqt.moke.update.InstallEvent
import com.briqt.moke.update.ReleaseDetails
import com.briqt.moke.update.UpdateInstaller
import com.briqt.moke.update.UpdateRelease
import com.briqt.moke.update.WorkInUse
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class, qualifiers = "w411dp-h891dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class UpdatePanelTest {
    private val app = ApplicationProvider.getApplicationContext<Application>()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val release = UpdateRelease("v0.3.0", "https://example.invalid/releases/tag/v0.3.0")

    @After fun finish() = scope.cancel()

    private object NoSessions : ApkSessionInstaller {
        override fun commit(apkFile: File, expectedPackage: String, onEvent: (Int, InstallEvent) -> Unit) = 0
        override fun abandon(sessionId: Int) = Unit
    }

    private fun text(id: Int, vararg parts: Any) = app.getString(id, *parts)

    /** The texts of the panel in [state], where [details] is what was read of the release. */
    private fun panel(
        work: WorkInUse, details: ReleaseDetails?, state: UpdateInstaller.State = UpdateInstaller.State.Idle,
    ): List<String> {
        val window = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        try {
            val installer = UpdateInstaller(app, scope, interrupts = { false }, otherInstalled = { false }, sessionInstaller = NoSessions)
            window.get().setContent { MokeTheme { UpdateSheet(installer, release, state, { work }, details) } }
            shadowOf(Looper.getMainLooper()).idle()
            fun all(node: SemanticsNode): List<SemanticsNode> = listOf(node) + node.children.flatMap(::all)
            val shown = WindowInspector.getGlobalWindowViews().flatMap { it.allViews.filterIsInstance<RootForTest>() }
                .flatMap { all(it.semanticsOwner.unmergedRootSemanticsNode) }
                .flatMap { node -> node.config.getOrNull(SemanticsProperties.Text).orEmpty().map { it.text } }
            assertTrue("the panel is not there: $shown", text(R.string.new_version, release.tag) in shown || state is UpdateInstaller.State.Failed)
            return shown
        } finally {
            window.pause().stop().destroy()
        }
    }

    @Test fun whatWouldBeCutIsSaidOnlyOnceThePackageIsKnownToReplaceThisApp() {
        val details = ReleaseDetails(listOf("A highlight"), 28_000_000)
        val two = app.resources.getQuantityString(R.plurals.update_interrupts_sessions, 2, 2)
        val transfers = text(R.string.update_interrupts_transfers)
        fun said(state: UpdateInstaller.State, work: WorkInUse = WorkInUse(2, 1)) = panel(work, details, state)
        val ready = said(UpdateInstaller.State.Ready(replacesThisApp = true))
        assertTrue(ready.toString(), two in ready && "A highlight" in ready)
        assertTrue(transfers in said(UpdateInstaller.State.Ready(replacesThisApp = true), WorkInUse(0, 1)))
        for (unknown in listOf(
            UpdateInstaller.State.Idle, UpdateInstaller.State.Failed(UpdateInstaller.Failure.NETWORK),
            UpdateInstaller.State.Ready(replacesThisApp = false),
        )) {
            val shown = said(unknown)
            assertFalse(shown.toString(), two in shown || transfers in shown)
        }
    }

    @Test fun aReleaseWithoutThePackageLeadsToTheBrowser() {
        val none = panel(WorkInUse(0, 0), ReleaseDetails(emptyList(), null))
        assertTrue(none.toString(), text(R.string.update_browser) in none && text(R.string.update_no_package) in none)
        assertFalse(text(R.string.update_download_install) in none)
        // Where the release could not be read, the download is still offered and says for itself what it finds.
        assertTrue(text(R.string.update_download_install) in panel(WorkInUse(0, 0), null))
    }
}
