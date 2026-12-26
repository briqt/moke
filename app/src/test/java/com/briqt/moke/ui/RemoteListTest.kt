package com.briqt.moke.ui

import androidx.activity.ComponentActivity
import androidx.test.core.app.ApplicationProvider
import com.briqt.moke.MokeApplication
import com.briqt.moke.R
import com.briqt.moke.core.uniffi.Kernel
import com.briqt.moke.core.uniffi.TmuxAction
import com.briqt.moke.core.uniffi.TmuxAnswer
import com.briqt.moke.core.uniffi.TmuxClaim
import com.briqt.moke.core.uniffi.TmuxEffect
import com.briqt.moke.core.uniffi.TmuxInput
import com.briqt.moke.core.uniffi.TmuxOutcome
import com.briqt.moke.core.uniffi.TmuxReady
import com.briqt.moke.core.uniffi.TmuxScope
import com.briqt.moke.core.uniffi.TmuxTask
import com.briqt.moke.data.GroupBy
import com.briqt.moke.data.Host
import com.briqt.moke.data.SessionPersistence
import com.briqt.moke.data.StoreResult.Saved
import com.briqt.moke.data.TmuxTargetStamp
import com.briqt.moke.data.summary
import com.briqt.moke.localized
import com.briqt.moke.terminal.KernelTmuxBackend
import com.briqt.moke.terminal.TerminalAlerts
import com.briqt.moke.terminal.TermSession
import com.briqt.moke.terminal.TmuxIntent
import com.briqt.moke.terminal.TmuxPresence
import com.briqt.moke.terminal.attachedFrame
import com.briqt.moke.terminal.core
import com.briqt.moke.terminal.ref
import java.util.concurrent.ConcurrentHashMap
import kotlin.coroutines.Continuation
import kotlin.coroutines.intrinsics.startCoroutineUninterceptedOrReturn
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.annotation.RealObject
import org.robolectric.shadow.api.Shadow
import org.robolectric.util.ReflectionHelpers.ClassParameter

/**
 * A server with some sessions. Which of them a connection is in is up to the test. The kernel opens a connection only to
 * a server that another one has proven to be at, which none is here, so that this is made up as well. All else is real.
 */
@Implements(KernelTmuxBackend::class, isInAndroidSdk = false)
internal class ServerWithSessions {
    companion object {
        @Volatile var names = listOf<String>()
        /** By connection. One that is not here is in a plain shell. */
        val inside = ConcurrentHashMap<String, String>()
        val windows = ConcurrentHashMap<String, Int>()
        /** Holds back the answer that a session was opened, which is there by then. */
        @Volatile var gate: CompletableDeferred<Unit>? = null
        /** What a program calls itself there. */
        val titles = ConcurrentHashMap<String, String>()
        fun answer(request: String, connection: String): String {
            val (before, after) = attachedFrame(request).trimEnd().lines().partition { "|CLIENT_PANE|" !in it && "|KIND|" !in it && "|END|" !in it }
            val sessions = names.mapIndexed { i, name -> "__MOKE_TMUX_V1__|SESSION|\$$i|${1000 + i}|${windows[name] ?: 1}|${inside.values.count { it == name }}|$name" }
            val doing = names.withIndex().filter { titles.containsKey(it.value) }.map { (i, name) -> "__MOKE_TMUX_V1__|SESSION_PANE|\$$i|${1000 + i}|${titles[name]}|/work|node" }
            val at = names.indexOf(inside[connection])
            val rest = after.filter { at >= 0 || "|CLIENT_PANE|" !in it }.map { it.replace("|\$0|1000|", "|\$$at|${1000 + at}|") }
            return (before.filter { "|SESSION|" !in it } + sessions + doing + rest).joinToString("\n", postfix = "\n")
        }
    }
    @RealObject private lateinit var real: KernelTmuxBackend
    @Implementation
    fun request(source: TmuxScope, action: TmuxAction, waiterOnly: Boolean, next: Continuation<TmuxOutcome>): Any? {
        val target = (action as? TmuxAction.Select)?.selection?.session
        if (target == null || target.name in inside.values) return Shadow.directlyOn<Any?, KernelTmuxBackend>(real, KernelTmuxBackend::class.java, "request",
            ClassParameter.from(TmuxScope::class.java, source), ClassParameter.from(TmuxAction::class.java, action),
            ClassParameter.from(Boolean::class.javaPrimitiveType, waiterOnly), ClassParameter.from(Continuation::class.java, next))
        val sessions = ApplicationProvider.getApplicationContext<MokeApplication>().sessions
        val from = checkNotNull(sessions.get(source.connectionId))
        val opened = TmuxOutcome.Session(sessions.open(from.host, networkEpoch = 0, tmuxIntent = TmuxIntent.Open(target.ref(), action.takeOver)).id)
        val telling: suspend () -> TmuxOutcome = { gate?.await(); opened }
        return telling.startCoroutineUninterceptedOrReturn(next)
    }

    /** As it is compiled: when the real one goes on after a pause, it comes in here again without its arguments. */
    @Implementation
    fun execute(kernel: Kernel?, task: TmuxTask?, next: Continuation<Unit>): Any? {
        val look = task?.effect as? TmuxEffect.Observe
        if (kernel == null || look == null) return Shadow.directlyOn<Any?, KernelTmuxBackend>(real, KernelTmuxBackend::class.java, "execute",
            ClassParameter.from(Kernel::class.java, kernel), ClassParameter.from(TmuxTask::class.java, task), ClassParameter.from(Continuation::class.java, next))
        val answering: suspend () -> Unit = {
            val claimed = kernel.tmuxClaim(task.id, null) as? TmuxClaim.Claimed
            kernel.tmuxAnswer(task.id, claimed?.execution, if (claimed == null) TmuxAnswer.Failed else TmuxAnswer.Output(answer(look.plan.requestId, look.step.scope.connectionId)))
        }
        return answering.startCoroutineUninterceptedOrReturn(next)
    }
}

/** The ways to what goes on at a host, and what each of them does. The terminals themselves never start. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = MokeApplication::class, shadows = [PreviewTestStorage::class, PreviewTestShell::class, ServerWithSessions::class], qualifiers = "w411dp-h891dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class RemoteListTest {
    private val app = ApplicationProvider.getApplicationContext<MokeApplication>()
    private val host = Host(label = "web", host = "server.example", username = "u", persistence = SessionPersistence.TMUX)
    private val plain = Host(label = "plain", host = "plain.example", username = "u")
    private val sessions get() = app.sessions.sessions.value

    @Before fun prepare(): Unit = runBlocking {
        ServerWithSessions.names = listOf("api", "agent", "build")
        ServerWithSessions.inside.clear()
        ServerWithSessions.windows.clear()
        ServerWithSessions.gate = null
        ServerWithSessions.titles.clear()
        app.maintenance?.join()
        for (it in listOf(host, plain)) assertTrue(app.kernelStores.putHost(it, false) is Saved)
        app.settingsStore.setTmuxScrollSetup(false)
        app.settingsStore.setSessionGroupBy(GroupBy.HOST)
    }
    @After fun finish() = finishTerminalApplication(timeoutMs = 20_000L)

    private inner class Page(activity: ComponentActivity, vm: MokeViewModel) : ShownApplication(activity, vm) {
        fun text(id: Int, vararg args: Any) = app.localized(id, *args)
        fun more(count: Int) = app.resources.getQuantityString(R.plurals.tmux_more, count, count)
        /** The server let it in, and it is in [name] from the start. */
        suspend fun connect(ts: TermSession, name: String?) {
            if (name != null) ServerWithSessions.inside[ts.id] = name
            meanwhile { app.sessions.tmux.fact(TmuxInput.Ready(ts.scopeKey.core(), TmuxReady("a".repeat(32), true, null))) }
            ts.dataReady.value = true
            look(ts)
            assertEquals(name, ts.tmuxState.value.currentBinding?.session?.name)
            // Until it is known where it is, it has the name of its host, which is on the page as well.
            if (name == null) ts.setTitleOverrides(null, "shell on ${ts.host.label}")
            until { ts.displayTitle.value.startsWith(name ?: "shell") }
        }
        suspend fun look(ts: TermSession) {
            val asked = vm.refreshTmux(ts)
            // Its read must be over too, or it may answer with what the test makes up next.
            until { asked.isCompleted }
            until { ts.tmuxState.value.snapshot?.verified == true && ts.tmuxState.value.sessions.map { it.name } == ServerWithSessions.names }
        }
        suspend fun open(host: Host, name: String?) = app.sessions.open(host.summary(), networkEpoch = 0, observeTmux = true).also { connect(it, name) }
        suspend fun lose(ts: TermSession) {
            ServerWithSessions.inside -= ts.id
            meanwhile { app.sessions.tmux.fact(TmuxInput.Eof(ts.scopeKey.core())) }
            ts.controller.onSessionFinished(255)
            until { !ts.alive.value }
        }
        /** The one that was opened since. */
        suspend fun opened(before: List<TermSession>): TermSession {
            until { (sessions - before.toSet()).isNotEmpty() }
            return (sessions - before.toSet()).single()
        }
        suspend fun inFront(ts: TermSession) = until { TerminalAlerts.visibleSessionId == ts.id }
        suspend fun toSessions() {
            if (TerminalAlerts.visibleSessionId != null) back()
            tap(text(R.string.nav_sessions))
        }
        suspend fun toSession(ts: TermSession) { toSessions(); tap(ts.displayTitle.value); inFront(ts) }
        suspend fun switcher() = tap(text(R.string.session_switch))
    }
    private fun onPage(work: suspend Page.() -> Unit) = onApplication(::Page) {
        work()
        // They outlast the application, and the next test has its own.
        for (it in listOf(host, plain)) meanwhile { app.kernelStores.removeHost(it.id) }
    }

    // What stays as it was.

    @Test(timeout = 90_000)
    fun aHostIsAlwaysAskedForTheSessionToOpen() = onPage {
        repeat(2) { round ->
            tap(text(R.string.nav_connections))
            val before = sessions
            tap(host.label)
            val first = opened(before)
            inFront(first)
            connect(first, null)
            until { shows(text(R.string.tmux_select_session)) }
            // The second time it is known which one was opened last. It is still for the user to say.
            assertEquals(TmuxIntent.None, first.tmuxIntent)
            until { ServerWithSessions.names.all(::shows) }
            val name = ServerWithSessions.names[round]
            tap(name)
            val chosen = opened(before + first)
            inFront(chosen)
            assertEquals(name, (chosen.tmuxIntent as TmuxIntent.Open).target.name)
            until { !shows(text(R.string.tmux_select_session)) }
            until { first !in sessions }
            connect(chosen, name)
            back()
        }
    }

    @Test(timeout = 90_000)
    fun aSessionThatLeadsElsewhereByNowOffersTheChoice() = onPage {
        val ts = open(host, "api")
        toSession(ts)
        assertTrue(meanwhile { app.kernelStores.putHost(host.copy(host = "elsewhere.example"), true) } is Saved)
        vm.refreshTmux(ts)
        until { ts.tmuxState.value.targetChanged }
        lose(ts)
        until { shows(text(R.string.tmux_target_changed)) }
        tap(text(R.string.tmux_select_session))
        until { shows(text(R.string.tmux_title, "web")) }
        assertEquals(listOf(ts), sessions)
    }

    @Test(timeout = 90_000)
    fun connectingAgainReturnsToWhereItWasAndAsksNothing() = onPage {
        val ts = open(host, "agent")
        val binding = checkNotNull(ts.tmuxState.value.currentBinding).session
        toSession(ts)
        lose(ts)
        tap(text(R.string.reconnect))
        val again = opened(listOf(ts))
        inFront(again)
        assertEquals(TmuxIntent.Open(binding), again.tmuxIntent)
        connect(again, "agent")
        assertNull(vm.tmuxSheet.value)
        assertFalse(shows(text(R.string.tmux_select_session)))
        assertEquals(listOf(again), sessions)
    }

    // What is new.

    @Test(timeout = 90_000)
    fun theTitleListsAFewAndOneTapOpensThem() = onPage {
        val ts = open(host, "api")
        toSession(ts)
        switcher()
        until { shows("agent") && shows("build") }
        assertFalse(shows(more(2)))
        tap("agent")
        val opened = opened(listOf(ts))
        inFront(opened)
        assertEquals("agent", (opened.tmuxIntent as TmuxIntent.Open).target.name)
        until { !shows("build") }
        // It is open from now on, while it is still on its way as well.
        toSessions()
        until { shows(more(1)) }
        tap(more(1))
        until { row("agent") == listOf("agent", text(R.string.tmux_opened)) }
    }

    @Test(timeout = 90_000)
    fun oneThatWasLeftBeforeItWasSeenInThereIsTurnedTo() = onPage {
        val ts = open(host, "api")
        toSession(ts)
        switcher()
        tap("agent")
        val late = opened(listOf(ts))
        inFront(late)
        toSessions()
        // The list it got first is older than its terminal, and nobody looks on this page.
        connect(late, null)
        ServerWithSessions.inside[late.id] = "agent"
        tap(more(2))
        until { row("agent") == listOf("agent", text(R.string.tmux_opened)) }
        tap("agent")
        inFront(late)
        assertEquals(listOf(ts, late), sessions)
    }

    @Test(timeout = 90_000)
    fun theLastRowOpensAlsoIfItIsGoneBeforeTheAnswer() = onPage {
        ServerWithSessions.names = listOf("api", "build")
        val ts = open(host, "api")
        toSession(ts)
        switcher()
        until { shows("build") }
        val gate = CompletableDeferred<Unit>().also { ServerWithSessions.gate = it }
        tap("build")
        val opened = opened(listOf(ts))
        until { row("build").isEmpty() }
        assertEquals(ts.id, TerminalAlerts.visibleSessionId)
        gate.complete(Unit)
        inFront(opened)
        assertEquals(listOf(ts, opened), sessions)
    }

    @Test(timeout = 90_000)
    fun oneThatNeverGotThereDoesNotStandInTheWay() = onPage {
        val ts = open(host, "api")
        toSession(ts)
        switcher()
        tap("agent")
        val astray = opened(listOf(ts))
        inFront(astray)
        // The session goes on, but this connection ended up in a plain shell.
        connect(astray, null)
        assertEquals(TmuxPresence.Pending, astray.tmuxState.value.presence)
        toSessions()
        tap(more(2))
        until { row("agent") == listOf("agent") }
        tap("agent")
        val again = opened(listOf(ts, astray))
        inFront(again)
        assertEquals("agent", (again.tmuxIntent as TmuxIntent.Open).target.name)
    }

    @Test(timeout = 90_000)
    fun moreThanThreeTakeOneRowThatLeadsToAllOfThem() = onPage {
        ServerWithSessions.names = listOf("api", "agent", "build", "docs")
        val ts = open(host, "api")
        toSession(ts)
        switcher()
        until { shows("docs") }
        ServerWithSessions.names += "logs"
        look(ts)
        until { shows(more(4)) }
        assertFalse(shows("docs"))
        tap(more(4))
        until { shows(text(R.string.tmux_title, "web")) }
        until { row("api") == listOf("api", text(R.string.tmux_current)) }
        assertEquals(listOf("docs"), row("docs"))
        // Back is where it was opened from, and the row in front leads to the terminal.
        tap(text(R.string.action_back))
        until { shows(more(4)) }
        tap(more(4))
        tap("api")
        until { !shows("docs") }
        assertEquals(listOf(ts), sessions)
    }

    @Test(timeout = 90_000)
    fun theListOfSessionsLeadsToThoseOfAnyHost() = onPage {
        val api = open(host, "api")
        val agent = open(host, "agent")
        val other = open(plain, null)
        toSessions()
        until { shows(more(1)) }
        assertFalse(shows("build"))
        tap(more(1))
        until { shows(text(R.string.tmux_title, "web")) }
        // None of them is in front.
        until { row("api") == listOf("api", text(R.string.tmux_opened)) && row("agent") == listOf("agent", text(R.string.tmux_opened)) }
        assertFalse(shows(text(R.string.tmux_current)))
        tap("agent")
        inFront(agent)
        assertEquals(listOf(api, agent, other), sessions)
        until { !shows("build") }

        toSessions()
        tap(more(1))
        tap("build")
        val build = opened(listOf(api, agent, other))
        inFront(build)
        assertEquals("build", (build.tmuxIntent as TmuxIntent.Open).target.name)
        connect(build, "build")
        toSessions()
        until { !shows(more(1)) }
    }

    @Test(timeout = 90_000)
    fun aRowTellsWhatGoesOnInThere() = onPage {
        ServerWithSessions.titles["agent"] = "⚠ needs you"
        ServerWithSessions.windows["agent"] = 2
        val api = open(host, "api")
        toSession(api)
        val told = listOf("agent", "⚠ needs you", " · " + app.resources.getQuantityString(R.plurals.tmux_windows, 2, 2))
        switcher()
        until { row("agent") == told }
        tap(text(R.string.nav_connections))
        // The sheet has the name of the host as well.
        until { !shows("agent") }
        tap(host.label)
        val asking = opened(listOf(api))
        connect(asking, null)
        until { row("agent") == told }
    }

    @Test(timeout = 90_000)
    fun theOneThatTellsMayBeOpenedToo() = onPage {
        val api = open(host, "api")
        toSessions()
        tap(more(2))
        until { row("api") == listOf("api", text(R.string.tmux_opened)) }
        tap("api")
        inFront(api)
        assertEquals(listOf(api), sessions)
    }

    @Test(timeout = 90_000)
    fun theRowGoesWithTheLastConnectionToTheHost() = onPage {
        val api = open(host, "api")
        val agent = open(host, "agent")
        toSessions()
        until { shows(more(1)) }
        lose(api)
        // What it was in goes on without it.
        until { shows(more(2)) }
        lose(agent)
        until { !shows(more(1)) && !shows(more(2)) }
    }

    @Test(timeout = 90_000)
    fun theMenuLeadsThereWhereTmuxIsUsed() = onPage {
        val api = open(host, "api")
        val other = open(plain, null)
        toSession(other)
        tap(text(R.string.action_more))
        until { shows(text(R.string.session_set_title)) }
        assertFalse(shows(text(R.string.tmux_open)))
        tap(text(R.string.session_set_title))
        tap(text(R.string.action_cancel))

        switcher()
        until { shows(more(2)) }
        tap(api.displayTitle.value)
        inFront(api)
        tap(text(R.string.action_more))
        tap(text(R.string.tmux_open))
        until { shows(text(R.string.tmux_title, "web")) && row("api") == listOf("api", text(R.string.tmux_current)) }
        // Nothing to go back to but the terminal.
        tap(text(R.string.action_back))
        until { !shows(text(R.string.tmux_title, "web")) }
        assertFalse(shows(text(R.string.nav_sessions)))
    }

    @Test(timeout = 90_000)
    @Config(qualifiers = "w891dp-h411dp-land")
    fun aPhoneOnItsSideHasTheSameList() = onPage {
        val api = open(host, "api")
        toSession(api)
        tap(text(R.string.action_more))
        tap(text(R.string.tmux_open))
        until { shows(text(R.string.tmux_title, "web")) }
        tap("build")
        inFront(opened(listOf(api)))
    }

    @Test(timeout = 90_000)
    @Config(qualifiers = "w1280dp-h800dp-land")
    fun aTabletHasItInTheMenuAndNotBesideTheTerminal() = onPage {
        val api = open(host, "api")
        toSession(api)
        tap(text(R.string.menu_port_forward))
        until { shows(text(R.string.files_title)) && shows(text(R.string.panel_forwards)) }
        assertFalse(shows("tmux"))
        // The list of sessions beside the terminal leads there as well.
        assertTrue(shows(more(2)))
        tap(text(R.string.action_more))
        tap(text(R.string.tmux_open))
        until { shows(text(R.string.tmux_title, "web")) }
        tap("build")
        inFront(opened(listOf(api)))
    }

    @Test(timeout = 90_000)
    fun aPlainShellListsNothing() = onPage {
        val ts = open(host, null)
        toSession(ts)
        switcher()
        until { shows(text(R.string.nav_connections)) }
        repeat(10) { until { true } }
        assertFalse(ServerWithSessions.names.any(::shows))
    }

    @Test(timeout = 90_000)
    fun theListAndWhatIsTypedInItOutlastTheConnection() = onPage {
        val api = open(host, "api")
        toSession(api)
        tap(text(R.string.action_more))
        tap(text(R.string.tmux_open))
        until { shows(text(R.string.tmux_title, "web")) }
        tap(text(R.string.tmux_more_for, "build"))
        tap(text(R.string.tmux_rename))
        until { shows(text(R.string.tmux_rename_title)) }
        lose(api)
        repeat(10) { until { true } }
        assertTrue(shows(text(R.string.tmux_rename_title)))
        assertTrue(shows(text(R.string.tmux_title, "web")))
        // Closed, it takes the list with it.
        app.sessions.close(api.id)
        until { !shows(text(R.string.tmux_title, "web")) }
    }

    @Test(timeout = 90_000)
    fun connectingToAHostShowsTheLastOpenedSessionFirstInThePickerOnly() = onPage {
        val stamp = TmuxTargetStamp.of(host.summary(), null, null)
        meanwhile { app.kernelStores.removeHost(host.id) }
        assertTrue(meanwhile { app.kernelStores.putHost(host.copy(tmuxSessionName = "build", tmuxTargetStamp = stamp), false) } is Saved)

        // 1. Connecting from Hosts shows "build" with "Last opened"; "Remote sessions on this host" does not.
        tap(text(R.string.nav_connections))
        val before = sessions
        tap(host.label)
        val probe = opened(before)
        inFront(probe)
        connect(probe, null)
        until { shows(text(R.string.tmux_select_session)) && row("build") == listOf("build", text(R.string.tmux_last_opened)) }
        assertEquals(listOf("api"), row("api"))
        tap("api")
        val api = opened(before + probe)
        inFront(api)
        connect(api, "api")
        until { !shows(text(R.string.tmux_select_session)) }

        // "Remote sessions on this host" keeps tmux's order and shows no "Last opened" label.
        tap(text(R.string.action_more))
        tap(text(R.string.tmux_open))
        until { shows(text(R.string.tmux_title, "web")) && row("api") == listOf("api", text(R.string.tmux_current)) }
        assertEquals(listOf("build"), row("build"))
        assertFalse(shows(text(R.string.tmux_last_opened)))
        tap(text(R.string.action_back))
        until { !shows(text(R.string.tmux_title, "web")) }

        // 2. When the remembered session is already open on this device, the picker marks it Open instead.
        val openBuild = open(host, "build")
        back()
        tap(text(R.string.nav_connections))
        val beforeSecond = sessions
        tap(host.label)
        val secondProbe = opened(beforeSecond)
        inFront(secondProbe)
        connect(secondProbe, null)
        until { shows(text(R.string.tmux_select_session)) && row("build") == listOf("build", text(R.string.tmux_opened)) }
        assertFalse(shows(text(R.string.tmux_last_opened)))
        app.sessions.close(secondProbe.id)
        app.sessions.close(openBuild.id)
        app.sessions.close(api.id)
    }
}
