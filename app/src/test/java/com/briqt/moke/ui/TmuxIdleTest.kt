package com.briqt.moke.ui

import android.os.Looper
import android.view.inspector.WindowInspector
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.Composer
import androidx.compose.runtime.CompositionTracer
import androidx.compose.runtime.InternalComposeTracingApi
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.node.RootForTest
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.core.view.allViews
import androidx.test.core.app.ApplicationProvider
import com.briqt.moke.MokeApplication
import com.briqt.moke.R
import com.briqt.moke.core.uniffi.Kernel
import com.briqt.moke.core.uniffi.NoHandle
import com.briqt.moke.core.uniffi.Stage
import com.briqt.moke.core.uniffi.TerminalHandle
import com.briqt.moke.core.uniffi.TerminalProjection
import com.briqt.moke.core.uniffi.TmuxAnswer
import com.briqt.moke.core.uniffi.TmuxClaim
import com.briqt.moke.core.uniffi.TmuxEffect
import com.briqt.moke.core.uniffi.TmuxInput
import com.briqt.moke.core.uniffi.TmuxReady
import com.briqt.moke.core.uniffi.TmuxTask
import com.briqt.moke.core.uniffi.VtBasis
import com.briqt.moke.core.uniffi.VtEngineUpdate
import com.briqt.moke.core.uniffi.VtException
import com.briqt.moke.core.uniffi.VtFrameRequest
import com.briqt.moke.core.uniffi.VtGridAnchor
import com.briqt.moke.core.uniffi.VtScrollRoute
import com.briqt.moke.data.Host
import com.briqt.moke.data.StoreResult.Saved
import com.briqt.moke.data.summary
import com.briqt.moke.localized
import com.briqt.moke.terminal.KernelScreen
import com.briqt.moke.terminal.KernelTmuxBackend
import com.briqt.moke.terminal.TermSession
import com.briqt.moke.terminal.TerminalController
import com.briqt.moke.terminal.TmuxPresence
import com.briqt.moke.terminal.attachedFrame
import com.briqt.moke.terminal.core
import com.briqt.moke.terminal.selectionFor
import com.briqt.moke.ui.theme.MokeTheme
import java.time.Duration
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadows.ShadowChoreographer

/** Notes which observations the page offers as the start of a pane's output. */
@Implements(TerminalController::class, isInAndroidSdk = false)
internal class NotedDirectories {
    companion object { val offered = CopyOnWriteArrayList<Pair<Boolean, Long>>() }
    @Implementation(methodName = "notePaneDirectory\$app")
    fun notePaneDirectory(key: String?, ready: Boolean, generation: Long) { offered += (key != null && ready) to generation }
}

/** Looks at a server that has [says] to answer. */
@Implements(KernelTmuxBackend::class, isInAndroidSdk = false)
internal class SaidByServer {
    companion object { @Volatile var says: (String) -> String = { attachedFrame(it) } }
    @Implementation
    suspend fun execute(kernel: Kernel, task: TmuxTask) {
        val claimed = kernel.tmuxClaim(task.id, null) as? TmuxClaim.Claimed
        val look = task.effect as? TmuxEffect.Observe
        val answer = if (claimed != null && look != null) TmuxAnswer.Output(says(look.plan.requestId)) else TmuxAnswer.Failed
        kernel.tmuxAnswer(task.id, claimed?.execution, answer)
    }
}

/**
 * A look at tmux that finds what was there before. The kernel, the way its answers are handed over and the page are the
 * real ones. Only what the server says is made up, and the terminal itself never starts.
 */
@OptIn(InternalComposeTracingApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = MokeApplication::class, shadows = [PreviewTestStorage::class, PreviewTestShell::class, SaidByServer::class], qualifiers = "w411dp-h891dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class TmuxIdleTest {
    private val app = ApplicationProvider.getApplicationContext<MokeApplication>()
    private val looper = shadowOf(Looper.getMainLooper())
    // The page does not look by itself at a plain SSH session, so that every look is one that a test asked for.
    private val host = Host(label = "Idle", host = "server.example", username = "u")
    private lateinit var ts: TermSession
    private var says by SaidByServer.Companion::says

    @Before fun open(): Unit = runBlocking {
        NotedDirectories.offered.clear()
        says = { attachedFrame(it) }
        app.maintenance?.join()
        assertTrue(app.kernelStores.putHost(host, false) is Saved)
        // Nothing is set up there either, which would be a change of its own.
        app.settingsStore.setTmuxScrollSetup(false)
        ts = app.sessions.open(host.summary(), networkEpoch = 0)
        app.sessions.tmux.fact(TmuxInput.Ready(ts.scopeKey.core(), TmuxReady("a".repeat(32), true, null)))
        ts.dataReady.value = true
        // Where the session leads is looked up on its own, and what that finds is shown as well.
        until { ts.tmuxState.value.canStartNewConnection }
    }

    @After fun finish() = finishTerminalApplication(timeoutMs = 20_000L)

    private suspend fun until(done: () -> Boolean) = withTimeout(20_000) {
        while (!done()) { frames(); yield() }
    }
    private fun frames() {
        Snapshot.sendApplyNotifications()
        looper.idleFor(Duration.ofMillis(32))
    }
    private val generation get() = ts.tmuxState.value.snapshot?.generation ?: 0L
    /** Looks the way it is done every few seconds. A look that is under way already is waited for. */
    private suspend fun lookOnce() = withContext(Dispatchers.Default) {
        val from = generation
        while (generation == from) ts.tmux.refresh()
    }
    private suspend fun look() = coroutineScope {
        val looking = async { lookOnce() }
        until { looking.isCompleted }
        looking.await()
    }
    /** The same with a main thread that does nothing. */
    private suspend fun lookUnattended() = withTimeout(10_000) { lookOnce() }

    private val shell: (String) -> String = { attachedFrame(it).lines().filterNot { line -> "|CLIENT_PANE|" in line }.joinToString("\n") }
    private fun changed(from: String, to: String): (String) -> String = { attachedFrame(it).also { frame -> check(from in frame) }.replace(from, to) }

    @Test(timeout = 60_000)
    fun theSameAnswerTouchesNothingThatIsShown(): Unit = runBlocking {
        for ((frame, presence) in listOf(says to TmuxPresence.Attached::class, shell to TmuxPresence.Shell::class)) {
            says = frame
            // Measured, so that there is a screen to take what is found.
            ts.session.updateSize(80, 24, 8, 16)
            look()
            assertEquals(presence, ts.tmuxState.value.presence::class)
            frames()
            val shown = ts.tmuxShown.value
            until { looper.isIdle }
            val before = generation
            repeat(3) { lookUnattended() }
            assertTrue("nobody woke the main thread", looper.isIdle)
            assertSame(shown, ts.tmuxShown.value)
            // Whoever chooses by it still goes by the last look.
            val state = ts.tmuxState.value
            assertEquals(before + 3, generation)
            assertFalse(state.refreshing)
            val row = state.sessions.single()
            assertEquals(before + 3, checkNotNull(state.selectionFor(row)).generation)
            assertEquals("a choice by what is shown is never accepted", 0L, checkNotNull(shown.selectionFor(row)).generation)
        }
    }

    @Test(timeout = 60_000)
    fun aScreenThatCameLateIsToldThePaneByTheNextLook(): Unit = runBlocking {
        fun taken() = (1uL..9uL).lastOrNull { ts.transport.sampleTaken(it) } ?: 0uL
        look()
        assertEquals(0uL, taken())
        ts.session.updateSize(80, 24, 8, 16)
        look()
        val first = taken()
        assertTrue(first > 0uL)
        look()
        assertEquals(first, taken())
        says = changed("|%1|", "|%2|")
        look()
        assertEquals(first + 1uL, taken())
    }

    /** The whole application with the terminal open, once the first look is on show. */
    private inner class Page(private val vm: MokeViewModel) {
        private var composed = 0
        private var counting = false
        private fun nodes(node: SemanticsNode): List<SemanticsNode> = listOf(node) + node.children.flatMap(::nodes)
        private fun all() = WindowInspector.getGlobalWindowViews().flatMap { it.allViews.filterIsInstance<RootForTest>() }.flatMap {
            it.measureAndLayoutForTest()
            it.updateSemanticsForTest()
            nodes(it.semanticsOwner.unmergedRootSemanticsNode)
        }
        private fun SemanticsNode.says(text: String) = config.getOrNull(SemanticsProperties.Text)?.any { it.text == text } == true
        fun shows(text: String) = all().any { it.says(text) }
        fun offers(what: String) = all().any { what in it.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty() }
        suspend fun tap(text: String) {
            fun target() = all().lastOrNull { node ->
                SemanticsActions.OnClick in node.config && nodes(node).any {
                    it.says(text) || text in it.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty()
                }
            }
            until { target() != null }
            assertTrue(checkNotNull(target()).config[SemanticsActions.OnClick].action!!.invoke())
        }
        suspend fun composedBy(work: suspend () -> Unit): Int {
            repeat(8) { frames() }
            composed = 0
            counting = true
            work()
            repeat(8) { frames() }
            counting = false
            return composed
        }
        fun dismissPanel() = vm.dismissTmuxSheet(checkNotNull(vm.tmuxSheet.value))
        suspend fun open() {
            Composer.setTracer(object : CompositionTracer {
                override fun isTraceInProgress() = counting
                override fun traceEventStart(key: Int, dirty1: Int, dirty2: Int, info: String) {
                    if (info.substringBefore(" (").endsWith(".TerminalScreen")) composed++
                }
                override fun traceEventEnd() = Unit
            })
            tap(app.localized(R.string.nav_sessions))
            until { shows(ts.displayTitle.value) }
            val entering = composedBy {
                tap(ts.displayTitle.value)
                look()
                until { shows("first · title") && ts.controller.view?.mEmulator != null }
            }
            assertTrue("compositions of the page are counted", entering > 0)
        }
    }
    private suspend fun onPage(work: suspend Page.() -> Unit) {
        ShadowChoreographer.setPaused(true)
        ShadowChoreographer.setFrameDelay(Duration.ofMillis(16))
        val vm = MokeViewModel(app)
        val activity = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        try {
            activity.get().setContent { MokeTheme { MokeApp(vm) } }
            Page(vm).apply { open() }.work()
        } finally {
            activity.pause().stop().destroy()
            frames()
        }
    }

    @Test(timeout = 90_000)
    @Config(shadows = [PreviewTestStorage::class, PreviewTestShell::class, SaidByServer::class, NotedDirectories::class])
    fun thePageIsComposedAgainOnlyForWhatChanged(): Unit = runBlocking {
        onPage {
            // Each look at the pane may be the one its output is taken up again from.
            until { NotedDirectories.offered.any { it.first } }
            NotedDirectories.offered.clear()
            val from = generation
            assertEquals(0, composedBy { repeat(3) { look() } })
            until { NotedDirectories.offered.any { it.second >= from + 3 } }
            assertTrue(NotedDirectories.offered.all { it.first })

            // Another pane title, another session and another directory are there at once.
            says = changed("|title|", "|renamed pane|")
            look()
            until { shows("first · renamed pane") }
            val second = "__MOKE_TMUX_V1__|CLIENT_PANE|"
            says = changed(second, "__MOKE_TMUX_V1__|SESSION|\$1|1001|1|0|second\n$second")
            look()
            until { shows("2") }

            // What the page does not vouch for is not offered over and over.
            val vouched = generation
            says = { attachedFrame(it, panes = 2) }
            look()
            until { NotedDirectories.offered.last().let { (ready, seen) -> !ready && seen > vouched } }
            NotedDirectories.offered.clear()
            assertEquals(0, composedBy { repeat(3) { look() } })
            assertEquals(emptyList<Any>(), NotedDirectories.offered.toList())

            // The panel is about the last look, and follows it while it is open.
            tap(app.localized(R.string.tmux_open))
            until { shows("1 window") }
            says = changed("|1000|1|1|first", "|1000|3|1|first")
            look()
            until { shows("3 windows") }
            dismissPanel()

            // The end of the connection is no look, and is there without one.
            app.sessions.tmux.fact(TmuxInput.Eof(ts.scopeKey.core()))
            until { shows(app.localized(R.string.tmux_left)) }
        }
    }

    @Test(timeout = 60_000)
    fun aHostWithoutTmuxHasAButtonForItOnlyWhileInThere(): Unit = runBlocking {
        onPage {
            val button = app.localized(R.string.tmux_open)
            assertTrue(offers(button))
            says = shell
            look()
            until { !offers(button) }
            assertTrue(offers(app.localized(R.string.files_open)))
            says = { attachedFrame(it) }
            look()
            until { offers(button) }
        }
    }

    @Test(timeout = 60_000)
    fun theFirstLookAfterAResizeTakesThePaneUpAgain(): Unit = runBlocking {
        onPage {
            val screen = ts.session.emulator as KernelScreen
            var resizes = 0L
            /** The looks for which the engine was asked where the cursor is, which is what a pane is taken up from. */
            val sampled = CopyOnWriteArrayList<Long>()
            val native = object : TerminalHandle(NoHandle) {
                override suspend fun framePart(q: VtFrameRequest): ByteArray = throw VtException.Closed()
                override suspend fun gridAnchor(): VtGridAnchor {
                    sampled += generation
                    return VtGridAnchor(0, VtBasis(false, 1, resizes, 0))
                }
            }
            fun project() = screen.project(native, TerminalProjection(listOf(VtScrollRoute.LOCAL), true, 1u, false, "",
                VtEngineUpdate(screen.id, 1, 1, 1, 1, 1, 1, false, resizes, 0, 0, 0, null, emptyList(), false, false, 0u, 0u, false),
                Stage.READY, null, 0, null, null, "", null)) {}
            fun resize() { resizes++; project() }
            /** What the page does with a look, for one that it saw before. */
            fun offerAgain() {
                val pane = checkNotNull(ts.controller.directoryEvidence())
                ts.controller.notePaneDirectory(pane.key, pane.ready, checkNotNull(pane.observed).generation)
                repeat(4) { frames() }
            }
            project()
            look()
            until { sampled.isNotEmpty() }
            offerAgain()
            assertEquals("taken up once", 1, sampled.size)

            resize()
            look()
            until { sampled.size == 2 }
            assertEquals(generation, sampled.last())

            resize()
            offerAgain()
            assertEquals("a look from before the resize says nothing about it", 2, sampled.size)
            look()
            until { sampled.size == 3 }
        }
    }
}
