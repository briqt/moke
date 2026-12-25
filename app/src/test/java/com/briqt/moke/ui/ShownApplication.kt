package com.briqt.moke.ui

import android.app.Activity
import android.content.ClipData
import android.content.Intent
import android.net.Uri
import android.os.Looper
import android.view.inspector.WindowInspector
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.node.RootForTest
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.text.AnnotatedString
import androidx.core.view.allViews
import androidx.test.core.app.ApplicationProvider
import com.briqt.moke.MokeApplication
import com.briqt.moke.ui.theme.MokeTheme
import java.time.Duration
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.robolectric.Robolectric
import org.robolectric.Shadows.shadowOf
import org.robolectric.shadows.ShadowActivity
import org.robolectric.shadows.ShadowChoreographer
import org.robolectric.shadows.ShadowToast

/** The whole application on show, found and used by what it says. */
internal open class ShownApplication(private val activity: ComponentActivity, val vm: MokeViewModel) {
    private fun nodes(node: SemanticsNode): List<SemanticsNode> = listOf(node) + node.children.flatMap(::nodes)
    private fun all() = WindowInspector.getGlobalWindowViews().flatMap { it.allViews.filterIsInstance<RootForTest>() }.flatMap {
        it.measureAndLayoutForTest()
        it.updateSemanticsForTest()
        nodes(it.semanticsOwner.unmergedRootSemanticsNode)
    }
    private fun SemanticsNode.says() = config.getOrNull(SemanticsProperties.Text).orEmpty().map { it.text } +
        config.getOrNull(SemanticsProperties.ContentDescription).orEmpty()
    private fun find(text: String, has: (SemanticsNode) -> Boolean) = all().lastOrNull { node -> has(node) && nodes(node).any { text in it.says() } }
    private fun button(text: String) = find(text) { SemanticsActions.OnClick in it.config }
        ?: all().lastOrNull { it.config.getOrNull(SemanticsActions.OnClick)?.label == text }
    private fun fields() = all().filter { SemanticsActions.SetText in it.config }
    fun shows(text: String) = all().any { text in it.says() }
    fun open(text: String) = button(text).let { it != null && SemanticsProperties.Disabled !in it.config }
    /** All that is written in the row with [text]. */
    fun row(text: String) = button(text)?.let(::nodes).orEmpty().flatMap { node -> node.config.getOrNull(SemanticsProperties.Text).orEmpty().map { it.text } }
    fun checked(name: String) = find(name) { SemanticsProperties.ToggleableState in it.config }?.config?.get(SemanticsProperties.ToggleableState) == ToggleableState.On

    /** What is on show is part of the message if it does not come to that. */
    suspend fun until(what: String = "it", done: () -> Boolean) = try {
        withTimeout(20_000) {
            while (!done()) {
                Snapshot.sendApplyNotifications()
                shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(32))
                yield()
            }
        }
    } catch (late: TimeoutCancellationException) {
        throw AssertionError("$what did not come, but " + all().flatMap { it.says() } + listOfNotNull(ShadowToast.getTextOfLatestToast()), late)
    }
    suspend fun see(text: String) = until(text) { shows(text) }
    /** Does [work] beside the main thread, which it may have to wait for. */
    suspend fun <T> meanwhile(work: suspend () -> T): T = coroutineScope {
        val job = async(Dispatchers.Default) { work() }
        until("an answer") { job.isCompleted }
        job.await()
    }
    fun back() = activity.onBackPressedDispatcher.onBackPressed()
    suspend fun tap(text: String) {
        until("$text to tap") { open(text) }
        assertTrue(checkNotNull(button(text)).config[SemanticsActions.OnClick].action!!.invoke())
    }
    /** Answers the file picker, which was opened for several files of any type. */
    suspend fun choose(vararg files: Uri) {
        var asked: ShadowActivity.IntentForResult? = null
        until { asked = asked ?: shadowOf(activity).nextStartedActivityForResult; asked != null }
        val intent = checkNotNull(asked).intent
        assertEquals("*/*", intent.type)
        assertTrue(intent.getBooleanExtra(Intent.EXTRA_ALLOW_MULTIPLE, false))
        val clip = ClipData.newRawUri(null, files.first())
        files.drop(1).forEach { clip.addItem(ClipData.Item(it)) }
        shadowOf(activity).receiveResult(intent, Activity.RESULT_OK, Intent().apply { clipData = clip })
    }
    /** Into the field of this name, or the one that was opened last. */
    suspend fun type(text: String, into: String? = null) {
        fun field() = fields().lastOrNull { node -> into == null || nodes(node).any { into in it.says() } }
        until { field() != null }
        assertTrue(checkNotNull(field()).config[SemanticsActions.SetText].action!!.invoke(AnnotatedString(text)))
        until { fields().any { it.config.getOrNull(SemanticsProperties.EditableText)?.text == text } }
    }
}

internal fun onApplication(work: suspend ShownApplication.() -> Unit) = onApplication(::ShownApplication, work)

internal fun <T : ShownApplication> onApplication(shown: (ComponentActivity, MokeViewModel) -> T, work: suspend T.() -> Unit): Unit = runBlocking {
    ShadowChoreographer.setPaused(true)
    ShadowChoreographer.setFrameDelay(Duration.ofMillis(16))
    val vm = MokeViewModel(ApplicationProvider.getApplicationContext<MokeApplication>())
    val activity = Robolectric.buildActivity(ComponentActivity::class.java).setup()
    try {
        activity.get().setContent { MokeTheme { MokeApp(vm) } }
        shown(activity.get(), vm).work()
    } finally {
        activity.pause().stop().destroy()
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(32))
    }
}
