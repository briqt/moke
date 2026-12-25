package com.briqt.moke.ui

import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.ui.node.RootForTest
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.dp
import androidx.core.view.allViews
import androidx.test.core.app.ApplicationProvider
import com.briqt.moke.MokeApplication
import com.briqt.moke.R
import com.briqt.moke.core.uniffi.StoreCall
import com.briqt.moke.core.uniffi.StoreReply
import com.briqt.moke.data.Host
import com.briqt.moke.data.NetworkEntry
import com.briqt.moke.data.NetworkKind
import com.briqt.moke.data.StoreResult.Saved
import com.briqt.moke.localized
import com.briqt.moke.terminal.KernelHost
import com.briqt.moke.ui.theme.MokeTheme
import java.time.Duration
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** From the form of a host to its terminal, in the whole application. Nothing is really connected to. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = MokeApplication::class, shadows = [PreviewTestStorage::class, PreviewTestShell::class], qualifiers = "w411dp-h891dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class SaveAndConnectTest {
    private val app = ApplicationProvider.getApplicationContext<MokeApplication>()
    private val sessions get() = app.sessions.sessions.value
    private val connect get() = app.localized(R.string.action_save_and_connect)

    private suspend fun saved() = app.hostStore.hosts.first()
    private suspend fun clear() = saved().forEach { assertTrue(app.kernelStores.removeHost(it.id) is Saved) }

    @Before fun open() = runBlocking {
        app.maintenance?.join()
        clear()
    }
    @After fun finish() {
        app.kernelHost.storeRequests = null
        runBlocking { clear() }
        finishTerminalApplication(timeoutMs = 20_000L)
    }

    private suspend fun ShownApplication.edit(host: Host) {
        until { vm.hosts.value.any { it.id == host.id } }
        vm.navigator.go(Screen.Edit(host.id, vm.navigator.screen))
        see(connect)
    }

    @Test(timeout = 90_000)
    fun aNewHostIsSavedAndConnectedTo() = onApplication {
        tap(app.localized(R.string.add_host))
        // What is missing is said first.
        tap(connect)
        see(app.localized(R.string.form_host_invalid))
        type("server.example", app.localized(R.string.field_host))
        type("me", app.localized(R.string.field_username))
        tap(connect)
        until { sessions.isNotEmpty() && vm.navigator.screen.sessionId != null }
        assertEquals("server.example", saved().single().host)
        assertEquals(saved().single().id, sessions.single().host.id)
        assertEquals(sessions.single().id, vm.navigator.screen.sessionId)
    }

    @Test(timeout = 90_000)
    fun aHostIsCorrectedFromItsEndedTerminal() = onApplication {
        val host = Host(label = "web", host = "wrong.example", username = "me")
        assertTrue(app.kernelStores.putHost(host, false) is Saved)
        tap("web")
        until { vm.navigator.screen.sessionId != null }
        val ended = sessions.single()
        ended.controller.onSessionFinished(1)
        edit(host)
        type("right.example", app.localized(R.string.field_host))
        tap(connect)
        until { sessions.size == 2 && vm.navigator.screen.sessionId != ended.id }
        val next = sessions.single { it.id != ended.id }
        assertEquals(next.id, vm.navigator.screen.sessionId)
        assertEquals("right.example", next.host.host)
        // Just saving goes back to where it was.
        edit(host)
        type("other.example", app.localized(R.string.field_host))
        tap(app.localized(R.string.action_save))
        until { vm.navigator.screen.sessionId == next.id }
        assertEquals("other.example", saved().single().host)
        assertEquals(2, sessions.size)
    }

    @Test(timeout = 90_000)
    fun whatCannotBeSavedIsNotConnectedTo() = onApplication {
        val host = Host(label = "web", host = "server.example", username = "me")
        assertTrue(app.kernelStores.putHost(host, false) is Saved)
        edit(host)
        type("other.example", app.localized(R.string.field_host))
        app.kernelHost.storeRequests = object : KernelHost.StoreRequests {
            override suspend fun answer(request: StoreCall, authorize: () -> Boolean) =
                if (request is StoreCall.Write) StoreReply.Io else app.legacyBlobs.answer(request, authorize)
        }
        tap(connect)
        see(app.localized(R.string.store_failure_io))
        assertTrue(vm.navigator.screen is Screen.Edit)
        app.kernelHost.storeRequests = null
        assertEquals("server.example", saved().single().host)
        assertTrue(sessions.isEmpty())
    }

    @Test(timeout = 90_000)
    fun aNetworkIsLoggedInToFirst() = onApplication { coroutineScope {
        val network = NetworkEntry(id = "office", name = "Office", kind = NetworkKind.TAILSCALE)
        assertTrue(app.kernelStores.putNetwork(network, false) is Saved)
        val host = Host(label = "web", host = "server.example", username = "me", networkId = network.id)
        assertTrue(app.kernelStores.putHost(host, false) is Saved)
        until { vm.networks.value.isNotEmpty() }
        edit(host)
        type("other.example", app.localized(R.string.field_host))
        tap(connect)
        see(app.localized(R.string.preflight_login_title, "Office"))
        assertEquals("saved all the same", "other.example", saved().single().host)
        assertEquals("the form is done", Screen.Home, vm.navigator.screen)
        assertTrue(sessions.isEmpty())
        tap(app.localized(R.string.action_login))
        until { vm.navigator.screen is Screen.NetworkEdit }
        until { !shows(app.localized(R.string.preflight_login_title, "Office")) }
        val removed = async { vm.deleteNetwork(network) }
        until { removed.isCompleted }
        assertTrue(removed.await() is Saved)
    } }

    @Test(timeout = 90_000)
    @Config(qualifiers = "ru-w360dp-h800dp")
    fun whereThereIsNoRoomSavingAloneIsInTheMenu() = onApplication {
        val host = Host(label = "web", host = "server.example", username = "me")
        assertTrue(app.kernelStores.putHost(host, false) is Saved)
        edit(host)
        type("other.example", app.localized(R.string.field_host))
        assertFalse(shows(app.localized(R.string.action_save)))
        tap(app.localized(R.string.action_more))
        tap(app.localized(R.string.action_save))
        until { vm.navigator.screen == Screen.Home }
        assertEquals("other.example", saved().single().host)
        assertTrue(sessions.isEmpty())
    }

    /** On a narrow screen both ways to save are there, and the title can still be read. */
    @Test fun theBarHasRoomInEveryLanguage() {
        val languages = listOf("en", "zh-rCN", "b+zh+Hant", "ja", "ko", "in", "de", "tr", "es", "pt", "fr", "it", "ru", "pl")
        for (language in languages) for (scale in listOf(1f, 1.3f, 2f)) {
            RuntimeEnvironment.setQualifiers("$language-w360dp-h800dp-xhdpi")
            RuntimeEnvironment.setFontScale(scale)
            val activity = Robolectric.buildActivity(ComponentActivity::class.java).setup()
            fun text(id: Int) = activity.get().getString(id)
            activity.get().setContent {
                MokeTheme { EditorScaffold(text(R.string.add_host), { false }, false, {}, {}, also = SaveAction(text(R.string.action_save_and_connect)) {}) {} }
            }
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(100))
            val root = activity.get().window.decorView.allViews.filterIsInstance<RootForTest>().single()
            root.measureAndLayoutForTest()
            root.updateSemanticsForTest()
            fun all(node: SemanticsNode): List<SemanticsNode> = listOf(node) + node.children.flatMap(::all)
            val shown = all(root.semanticsOwner.unmergedRootSemanticsNode)
            fun says(node: SemanticsNode, label: Int) = node.config.getOrNull(SemanticsProperties.Text)?.any { it.text == text(label) } == true
            val here = "$language $scale"
            val title = shown.first { says(it, R.string.add_host) }
            val button = shown.first { node -> SemanticsActions.OnClick in node.config && all(node).any { says(it, R.string.action_save_and_connect) } }
            val room = (shown.filter { SemanticsActions.OnClick in it.config && it.boundsInRoot.left > title.boundsInRoot.left }.minOf { it.boundsInRoot.left } - title.boundsInRoot.left) / root.density.density
            assertTrue("$here: $room", room >= 99)
            val label = mutableListOf<TextLayoutResult>().also {
                all(button).first { says(it, R.string.action_save_and_connect) }.config[SemanticsActions.GetTextLayoutResult].action!!.invoke(it)
            }.single()
            assertFalse("$here: ${label.size}", label.multiParagraph.didExceedMaxLines || label.size.height > with(root.density) { 48.dp.roundToPx() })
            assertTrue(here, (0 until label.lineCount).all { label.getLineRight(it) - label.getLineLeft(it) <= label.size.width + 1 })
            // A line ends with a word, where there are spaces between them.
            val words = label.layoutInput.text.text
            if (' ' in words) assertTrue("$here breaks a word", (0 until label.lineCount - 1).all { words[label.getLineEnd(it) - 1] == ' ' })
            val more = shown.any { text(R.string.action_more) in it.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty() }
            assertEquals("$here: one place to save", more, shown.none { says(it, R.string.action_save) })
            activity.pause().stop().destroy()
        }
    }
}
