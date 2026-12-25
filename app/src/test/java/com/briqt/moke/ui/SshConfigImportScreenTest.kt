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
import com.briqt.moke.R
import com.briqt.moke.core.uniffi.SshConfigFile
import com.briqt.moke.data.Host
import com.briqt.moke.data.KeyEntry
import com.briqt.moke.data.StoreResult.Saved
import com.briqt.moke.ui.theme.MokeTheme
import java.time.Duration
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowActivity
import org.robolectric.shadows.ShadowChoreographer

/** The whole application, from the form for a new host to the hosts that a configuration left in the list. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = MokeApplication::class, shadows = [PreviewTestStorage::class], qualifiers = "w411dp-h891dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class SshConfigImportScreenTest {
    private val app = ApplicationProvider.getApplicationContext<MokeApplication>()

    @Before fun open(): Unit = runBlocking {
        app.maintenance?.join()
        clear()
        assertTrue(app.kernelStores.putKey(KeyEntry(id = "k", name = "Laptop", privateKeyPem = "sample"), false, null) is Saved)
    }
    @After fun finish() {
        runBlocking { clear() }
        finishTerminalApplication(timeoutMs = 20_000L)
    }

    private fun text(id: Int, vararg parts: Any) = app.getString(id, *parts)
    private suspend fun saved() = app.hostStore.hosts.first()
    /** All tests of a run share one application's storage. */
    private suspend fun clear() {
        saved().forEach { assertTrue(app.kernelStores.removeHost(it.id) is Saved) }
        app.kernelStores.removeKey("k")
    }

    private class Page(private val activity: ComponentActivity) {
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
        private fun fields() = all().filter { SemanticsActions.SetText in it.config }
        fun shows(text: String) = all().any { text in it.says() }
        fun open(text: String) = button(text).let { it != null && SemanticsProperties.Disabled !in it.config }
        fun checked(name: String) = find(name) { SemanticsProperties.ToggleableState in it.config }?.config?.get(SemanticsProperties.ToggleableState) == ToggleableState.On

        suspend fun until(done: () -> Boolean) = withTimeout(20_000) {
            while (!done()) {
                Snapshot.sendApplyNotifications()
                shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(32))
                yield()
            }
        }
        suspend fun see(text: String) = try { until { shows(text) } } catch (late: Exception) {
            throw AssertionError("no $text in " + all().flatMap { it.says() }, late)
        }
        suspend fun tap(text: String) {
            see(text)
            until { open(text) }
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
        /** Into the field that was opened last. */
        suspend fun type(text: String) {
            until { fields().isNotEmpty() }
            assertTrue(fields().last().config[SemanticsActions.SetText].action!!.invoke(AnnotatedString(text)))
            until { fields().last().config.getOrNull(SemanticsProperties.EditableText)?.text == text }
        }
    }

    private suspend fun Page.paste(content: String) {
        tap(text(R.string.ssh_import_paste))
        type(content)
        tap(text(R.string.ssh_import_read))
        until { !shows(text(R.string.ssh_import_read)) }
    }

    private fun onPage(work: suspend Page.() -> Unit): Unit = runBlocking {
        ShadowChoreographer.setPaused(true)
        ShadowChoreographer.setFrameDelay(Duration.ofMillis(16))
        val vm = MokeViewModel(app)
        val activity = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        try {
            activity.get().setContent { MokeTheme { MokeApp(vm) } }
            Page(activity.get()).work()
        } finally {
            activity.pause().stop().destroy()
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(32))
        }
    }

    @Test(timeout = 90_000)
    fun pastedTextBecomesHosts() = onPage {
        tap(text(R.string.add_host))
        see(text(R.string.host_section_connection))
        type("half filled in")
        tap(text(R.string.ssh_import_title))
        tap(text(R.string.action_discard_changes))
        see(text(R.string.ssh_import_choose))

        paste("nothing to see")
        see(text(R.string.ssh_import_none))
        val config = """
            Host gate
              User ops
              IdentityFile ~/.ssh/work
            Host web
              HostName 10.0.0.1
              ProxyJump gate
              IdentityFile ~/.ssh/other
            Host odd
              ProxyCommand x
        """.trimIndent()
        paste(config)
        see(text(R.string.ssh_import_username_ask, "web"))
        val next = text(R.string.action_continue)
        for (wrong in listOf("", "a b")) { type(wrong); assertFalse(open(next)) }
        // Without an answer there is no list.
        tap(text(R.string.action_cancel))
        until { !shows(text(R.string.ssh_import_username_title)) }
        assertTrue(shows(text(R.string.ssh_import_choose)))
        paste(config)
        type("me")
        tap(next)

        see("me@10.0.0.1 · via gate")
        assertTrue(shows(text(R.string.ssh_import_setting, "ProxyCommand")))
        assertTrue(shows(text(R.string.ssh_import_username_used, "web", "me")))
        assertTrue("it comes along with web", checked("gate"))
        assertFalse(open("gate") || open("odd"))
        tap("web")
        until { !checked("web") }
        assertTrue(open("gate"))
        tap("web")
        assertEquals("nothing is saved before", emptyList<Host>(), saved())
        tap(text(R.string.ssh_import_action, 2))

        see(text(R.string.ssh_import_keys_title))
        tap("work")
        tap("Laptop")
        see("Laptop")
        until { !open(text(R.string.key_action_import)) }
        tap(text(R.string.action_done))
        // The key that is left is said to be missing a choice, not to be gone.
        see("me@10.0.0.1 · " + text(R.string.badge_key_unset))
        assertTrue(shows("ops@gate"))
        assertEquals(listOf("gate" to "k", "web" to ""), saved().map { it.label to it.keyId })
    }

    @Test(timeout = 90_000)
    fun hostsThatChangedMeanwhileAreShownBeforeAnythingIsImported() = onPage {
        tap(text(R.string.add_host))
        tap(text(R.string.ssh_import_title))
        paste("Host web\n  HostName 10.0.0.1\n  User me\nHost db\n  User me\n")
        see("me@10.0.0.1")
        tap("db")
        assertTrue(app.kernelStores.putHost(Host(label = "web", host = "10.9.9.9", username = "me"), false, null) is Saved)
        tap(text(R.string.ssh_import_action, 1))
        see(text(R.string.ssh_import_outdated))
        see(text(R.string.ssh_import_same_name, "web", text(R.string.ssh_import_address), "10.0.0.1"))
        assertFalse("still left out", checked("db"))
        assertFalse(checked("web"))
        assertEquals("10.9.9.9", saved().single().host)
        // Saying what to do with it is choosing it.
        tap(text(R.string.ssh_import_save_new))
        tap(text(R.string.ssh_import_update))
        tap(text(R.string.ssh_import_action, 1))
        see("me@10.0.0.1")
        until { !shows(text(R.string.ssh_import_title)) }
        assertEquals("10.0.0.1", saved().single().host)
    }

    private fun uri(name: String, content: ByteArray?) = Uri.parse("content://documents.example/$name").also { uri ->
        if (content != null) shadowOf(app.contentResolver).registerInputStreamSupplier(uri) { content.inputStream() }
    }

    @Test(timeout = 90_000)
    fun aFileThatIsReferredToCanBeAddedLater() = onPage {
        fun plural(id: Int, count: Int, vararg parts: Any) = app.resources.getQuantityString(id, count, *parts)
        tap(text(R.string.add_host))
        tap(text(R.string.ssh_import_title))
        tap(text(R.string.ssh_import_choose))
        choose(uri("photo.jpg", byteArrayOf(1, 0, 2)), uri("config", "Host x".encodeToByteArray()))
        see(text(R.string.ssh_import_unreadable, "photo.jpg"))
        tap(text(R.string.ssh_import_choose))
        val main = "Include conf.d/*.conf\nHost a\n  User me\nHost b\n  User me\n"
        choose(uri("config", main.encodeToByteArray()))
        val missing = plural(R.plurals.ssh_import_missing, 1, 1)
        see(plural(R.plurals.ssh_import_found, 2, "config", 2) + "\n" + missing)
        tap("a")
        tap(text(R.string.ssh_import_add_files))
        choose(uri("work.conf", "Host c d\nHost c\n  User me\nHost d\n  User me\n  Port 2200\n".encodeToByteArray()))
        see(plural(R.plurals.ssh_import_found_all, 4, 4))
        assertTrue(shows("work") && shows("me@d:2200"))
        assertFalse("still left out", checked("a"))
        assertFalse("all there is has been read", shows(text(R.string.ssh_import_add_files)))
        tap("work")
        until { !checked("c") && !checked("d") }
        tap(text(R.string.ssh_import_action, 1))
        see("me@b")
        until { !shows(text(R.string.ssh_import_title)) }
        assertEquals(listOf("b"), saved().map { it.label })
    }

    @Test fun onlyTextIsRead() {
        assertEquals("Host a\n", readConfigFile(app, uri("config", "Host a\n".encodeToByteArray()))?.decodeToString())
        assertEquals("config", configFileName(app, uri("config", null)))
        assertNull(readConfigFile(app, uri("picture", byteArrayOf(1, 0, 2))))
        val large = checkNotNull(readConfigFile(app, uri("large", ByteArray(3 shl 20) { 'x'.code.toByte() })))
        assertTrue("enough for the kernel to say that it is too much", large.size > 1 shl 20 && large.size < 2 shl 20)
        val files = listOf(SshConfigFile("a", "1".encodeToByteArray()), SshConfigFile("a", "2".encodeToByteArray()))
        assertEquals(files, files.adding(listOf(SshConfigFile("a", "1".encodeToByteArray()))))
    }
}
