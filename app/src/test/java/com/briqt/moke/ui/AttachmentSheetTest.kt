package com.briqt.moke.ui

import android.net.Uri
import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.Composable
import androidx.compose.ui.node.RootForTest
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.core.view.allViews
import androidx.test.core.app.ApplicationProvider
import com.briqt.moke.MokeApplication
import com.briqt.moke.R
import com.briqt.moke.data.Host
import com.briqt.moke.data.summary
import com.briqt.moke.terminal.attach.AttachmentStatus
import java.time.Duration
import org.junit.Assert.assertEquals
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
@Config(sdk = [36], application = MokeApplication::class, qualifiers = "w360dp-h640dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class AttachmentSheetTest {
    private val app = ApplicationProvider.getApplicationContext<MokeApplication>()
    private val manager = app.sessions

    @org.junit.After fun finishApplication() = finishTerminalApplication()

    private fun sheet(content: @Composable () -> Unit, check: (List<SemanticsNode>, () -> List<SemanticsNode>) -> Unit) {
        ShadowChoreographer.setPaused(true)
        ShadowChoreographer.setFrameDelay(Duration.ofMillis(16))
        val activity = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        try {
            activity.get().setContent(content = content)
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1))
            val decor = requireNotNull(ShadowDialog.getLatestDialog().window).decorView
            val root = decor.allViews.filterIsInstance<RootForTest>().single()
            // The dialog window attaches on a later frame than the activity.
            repeat(8) {
                root.measureAndLayoutForTest()
                shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(100))
            }
            root.measureAndLayoutForTest()
            root.updateSemanticsForTest()
            fun refresh(): List<SemanticsNode> {
                shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(250))
                root.measureAndLayoutForTest()
                root.updateSemanticsForTest()
                return nodes(root.semanticsOwner.unmergedRootSemanticsNode)
            }
            check(refresh(), ::refresh)
        } finally {
            activity.pause().stop().destroy()
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(50))
        }
    }

    private fun nodes(node: SemanticsNode): List<SemanticsNode> = listOf(node) + node.children.flatMap(::nodes)
    private fun SemanticsNode.text() = config.getOrNull(SemanticsProperties.Text)?.firstOrNull()?.text

    @Test fun onlyTheSessionsScrollAndLabelsStayBounded() {
        val sessions = List(12) { i ->
            manager.open(Host(label = "title-$i-" + "x".repeat(200), username = "user", host = "example.org").summary(), networkEpoch = 0)
                .apply { dataReady.value = true }
        }
        val request = ShareUpload(listOf(Uri.parse("content://missing.example.org/file")))
        sheet({
            ShareTargetSheet(request, sessions, manager, { true }, {}, {}, {})
        }) { all, _ ->
            val list = all.single { SemanticsProperties.VerticalScrollAxisRange in it.config }
            assertTrue(list.config[SemanticsProperties.VerticalScrollAxisRange].maxValue() > 0)
            val labels = nodes(list).mapNotNull { it.text() }
            val title = all.first { it.text()?.startsWith("title-") == true }
            assertTrue(title.text() in labels)
            assertTrue(title.size.height <= 32 * app.resources.displayMetrics.density)
            val header = all.single { it.text() == app.getString(R.string.share_target_label) }
            val submit = all.single { it.text() == app.resources.getQuantityString(R.plurals.share_submit, 1) }
            assertTrue(header.text() !in labels && submit.text() !in labels)
            assertTrue(all.none { it.text() == app.getString(R.string.tmux_select_session) })
            assertEquals(sessions.size, all.count { it.config.getOrNull(SemanticsProperties.Role) == Role.RadioButton })
            assertTrue(header.boundsInRoot.bottom <= list.boundsInRoot.top)
            assertTrue(submit.boundsInRoot.top >= list.boundsInRoot.bottom)
            assertTrue(submit.boundsInRoot.height > 0)
            // Ignore the whole sheet's animated translation. Both fixed controls must fit
            // inside their common sheet and only the middle list may overflow.
            val sheet = generateSequence(submit.parent) { it.parent }
                .first { parent -> nodes(parent).any { it.id == header.id } }
            assertTrue(sheet.size.height <= all.first().size.height)
            assertTrue(header.boundsInRoot.top >= sheet.boundsInRoot.top)
            assertTrue(submit.boundsInRoot.bottom <= sheet.boundsInRoot.bottom)
        }
    }

    private fun List<SemanticsNode>.submitEnabled(): Boolean {
        val label = app.resources.getQuantityString(R.plurals.share_submit, 1)
        val button = single { node -> SemanticsActions.OnClick in node.config && nodes(node).any { it.text() == label } }
        return SemanticsProperties.Disabled !in button.config
    }

    @Test fun oneConnectingTargetBecomesReadyWithoutASecondSelection() {
        val ts = manager.open(Host(username = "u").summary(), networkEpoch = 0)
        val request = ShareUpload(listOf(Uri.EMPTY))
        sheet({
            ShareTargetSheet(request, listOf(ts), manager, { true }, {}, {}, {})
        }) { all, refresh ->
            assertTrue(!all.submitEnabled())
            ts.dataReady.value = true
            val ready = refresh()
            assertTrue(ready.submitEnabled())
            assertTrue(ready.none { it.config.getOrNull(SemanticsProperties.Role) == Role.RadioButton })
        }
    }

    @Test fun losingAnExplicitChoiceRequiresSelectingTheRemainingCard() {
        val sessions = List(2) { manager.open(Host(username = "u").summary(), networkEpoch = 0).apply { dataReady.value = true } }
        val request = ShareUpload(listOf(Uri.EMPTY))
        sheet({
            ShareTargetSheet(request, sessions, manager, { true }, {}, {}, {})
        }) { all, refresh ->
            val choice = all.first { it.config.getOrNull(SemanticsProperties.Role) == Role.RadioButton }
            assertTrue(choice.config[SemanticsActions.OnClick].action!!.invoke())
            assertTrue(refresh().submitEnabled())
            sessions.first().connectFailed.value = true
            val remaining = refresh()
            assertTrue(!remaining.submitEnabled())
            val card = remaining.single { node ->
                SemanticsActions.OnClick in node.config && nodes(node).any { it.text() == app.getString(R.string.attach_changed) }
            }
            assertTrue(card.config[SemanticsActions.OnClick].action!!.invoke())
            assertTrue(refresh().submitEnabled())
        }
    }

    @Test fun sourceShowsOnlyItsTitleTargetAndPickersEvenWithAManualReceipt() {
        val ts = manager.open(Host(username = "user", host = "example.org").summary(), networkEpoch = 0)
        ts.dataReady.value = true
        ts.attachments.value = AttachmentStatus.Uploaded(listOf("/tmp/file"), "/tmp", false)
        val target = "x".repeat(500)
        sheet({
            AttachmentSourceSheet(ts, manager.attachmentUploads, target, { error("Unexpected picker") }, {})
        }) { all, _ ->
            val labels = all.mapNotNull { it.text() }
            val shown = all.single { it.config.getOrNull(SemanticsProperties.ContentDescription)?.singleOrNull() == target }
            assertTrue(shown.size.height <= 60 * app.resources.displayMetrics.density)
            assertEquals(listOf(app.getString(R.string.attach_menu),
                app.getString(R.string.attach_images), app.getString(R.string.attach_documents)), labels)
        }
    }
}
