package com.briqt.moke.terminal

import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import com.briqt.moke.MokeApplication
import com.briqt.moke.R
import com.briqt.moke.localized
import com.briqt.moke.data.Route
import com.briqt.moke.data.Host
import com.briqt.moke.data.summary
import com.briqt.moke.ui.PreviewTestStorage
import com.briqt.moke.terminal.sftp.KernelFiles
import java.net.Socket
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import com.briqt.moke.core.uniffi.TextAction
import org.junit.Assert.*
import org.junit.Assume.assumeNotNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowToast

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = MokeApplication::class, shadows = [PreviewTestStorage::class])
class KernelTerminalTest {
    private suspend fun until(label: String, condition: () -> Boolean) {
        val limit = System.nanoTime() + 20_000_000_000L
        while (!condition()) {
            check(System.nanoTime() < limit) { label }
            shadowOf(Looper.getMainLooper()).idle()
            yield()
        }
    }

    @Test(timeout = 45_000)
    fun failedAdmissionAndRemovedHostLeaveNoOwner(): Unit = runBlocking {
        val app = ApplicationProvider.getApplicationContext<MokeApplication>()
        val host = Host(host = "missing.invalid").summary()
        assertTrue(app.kernelStores.updateHosts { emptyList() })
        val access = app.connectionAccess
        val attempt = HostAttempt(app, access, access.bind(Route.Ok(host, null, null))) {}
        val failure = IllegalStateException("admission")
        val reported = runCatching {
            app.kernelHost.submit<Unit>(attempt) { _, _ -> throw failure }
        }.exceptionOrNull()
        assertSame(failure, reported)
        assertTrue(app.kernelHost.idle)
        assertTrue(attempt.owner.isCancelled)

        val ts = app.sessions.open(host, networkEpoch = 0, ephemeral = true)
        try {
            ts.session.writeCharacter(65, true, false, false)
            ts.session.updateSize(160, 12, 8, 16)
            until("removed host rejected") { !ts.alive.value }
            assertTrue(ts.connectFailed.value)
            val screen = ts.session.emulator as KernelScreen
            assertFalse(screen.press(0, 0, true, com.briqt.moke.core.uniffi.SelectionCaps(false, false, false),
                SelectionEvidence()) { fail("An unbound screen must return the gesture") })
            assertNull(ShadowToast.getTextOfLatestToast())
            ts.session.onCopyTextToClipboard(screen.getSelectedText(0, 0, 0, 0))
            assertEquals(app.localized(R.string.terminal_copy_failed), ShadowToast.getTextOfLatestToast())
            screen.viewport(1, 0, 0f)
            until("localized rejection in retained screen") {
                screen.frame(1, 0, 0f, -1, -1, -1, -1, null, null)?.let { screen.displayed(it) }
                screen.visibleText(0).contains(app.localized(R.string.route_missing_host))
            }
        } finally {
            app.sessions.close(ts.id)
            until("failed terminal reclaimed") { app.kernelHost.idle }
            app.kernelHost.finishApplication()
        }
    }

    @Test(timeout = 90_000)
    fun sharedTrustCancellationAndUnboundOutput(): Unit = runBlocking {
        val server = System.getenv("MOKE_SSH_IT")
        assumeNotNull(server)
        val app = ApplicationProvider.getApplicationContext<MokeApplication>()
        val host = Host(host = server!!.substringBeforeLast(':'), port = server.substringAfterLast(':').toInt(),
            username = checkNotNull(System.getenv("MOKE_SSH_IT_USER")), password = checkNotNull(System.getenv("MOKE_SSH_IT_PASS")))
        assertTrue(app.kernelStores.updateHosts { listOf(host) })
        val old = HostKeyPrompt.autoTrust
        val joined = AtomicBoolean()
        HostKeyPrompt.autoTrust = false
        HostKeyPrompt.onWaitForTest = { if (it) joined.set(true) }
        val sessions = mutableListOf<TermSession>()
        var bells = 0
        fun open(): TermSession {
            val script = """
                stty raw -echo
                head -c 131072 /dev/zero | tr '\000' x
                printf '\r\n\007\033[5n'
                python3 -c 'import sys; assert sys.stdin.buffer.read(4)==b"\x1b[0n"; print("\033]2;ask\007",flush=True); assert sys.stdin.buffer.read(3)==b"go\r"; print("\r\nTAIL\r\n")'
            """.trimIndent()
            return app.sessions.open(host.summary(), startupCommand = script, networkEpoch = 0, ephemeral = true).also {
                sessions.add(it)
                it.controller.onAlert = { _, _ -> bells++ }
                it.session.updateSize(80,24,8,16)
            }
        }
        try {
            val first = open()
            until("first trust prompt") { HostKeyPrompt.pending.value != null }
            val prompt = checkNotNull(HostKeyPrompt.pending.value)
            val second = open()
            val next = second.session
            until("second waiter") { joined.get() }
            app.sessions.close(first.id)
            assertEquals(prompt.id, HostKeyPrompt.pending.value?.id)
            HostKeyPrompt.resolve(prompt.id,true)
            until("status reply and title") { next.title == "ask" || !next.isRunning }
            assertTrue(next.isRunning)
            assertFalse(first.dataReady.value)
            assertTrue(second.dataReady.value)
            assertEquals(1,bells)
            val screen = next.emulator as KernelScreen
            screen.viewport(1,0,0f)
            until("initial frame") { screen.frame(1,0,0f,-1,-1,-1,-1,null,null) != null }
            // A long press on a drawn cell is held by the engine; a drag shows a newer revision of it, which the
            // toolbar's copy entry follows; the record clears with it.
            fun draw() = screen.frame(1,0,0f,-1,-1,-1,-1,null,null)?.let { screen.displayed(it) }
            until("drawn output") { draw(); screen.visibleText(0).lines().any { it.startsWith("xxxx") } }
            val drawn = checkNotNull(screen.drawn)
            val row = drawn.firstRow() + screen.visibleText(0).lines().indexOfFirst { it.startsWith("xxxx") }
            val caps = com.briqt.moke.core.uniffi.SelectionCaps(false, false, false)
            var older: com.briqt.moke.core.uniffi.VtPress? = null
            var pressed: com.briqt.moke.core.uniffi.VtPress? = null
            assertTrue(screen.press(row, 0, true, caps, SelectionEvidence()) { older = it })
            assertTrue(screen.press(row, 0, true, caps, SelectionEvidence()) { pressed = it })
            until("press result") { pressed != null }
            val held = checkNotNull(screen.held) { "$pressed" }
            until("selection drawn") { draw(); screen.drawnRecord(held)?.selectionRevision() == held.revision }
            screen.drag(false, row, 9)
            until("drag drawn") { draw(); screen.drawnRecord(held)?.let { it.selectionRevision() > held.revision } == true }
            val record = checkNotNull(screen.drawnRecord(held))
            assertEquals(1, record.selectionKind())
            assertFalse(screen.lost(held))
            // The press's hit no longer matches what is drawn: nothing may act on it.
            assertFalse(screen.actOn(held, caps, SelectionEvidence()) { _, _ -> fail("acted on a moved hit") })
            var copied: Pair<com.briqt.moke.core.uniffi.VtCopy?, Boolean>? = null
            assertTrue(screen.copyRange(held) { result, current -> copied = result to current })
            until("selection text") { copied != null }
            val expected = (row - record.selectionStartRow()) * 80 + 9 - record.selectionStartColumn() + 1
            assertEquals("x".repeat(expected), (copied?.first as com.briqt.moke.core.uniffi.VtCopy.Text).text)
            assertTrue(copied!!.second)
            // Rules on drawn records: a frame may show a newer revision before its drag reports back, and frames
            // issued before the last change an older one; a later press or a behind frame copies nothing.
            val (b, id) = held.binding to held.id
            val pressedFirst = KernelScreen.Held(b, id, 1, com.briqt.moke.core.uniffi.VtSelectionKind.ENTITY, 10, 5)
            val dragged = KernelScreen.Held(b, id, 2, com.briqt.moke.core.uniffi.VtSelectionKind.RANGE, 12, 5)
            assertFalse(KernelScreen.lostAt(pressedFirst, pressedFirst, b, 11, id, 2))
            assertFalse(KernelScreen.lostAt(dragged, pressedFirst, b, 12, id, 1))
            assertTrue(KernelScreen.lostAt(dragged, pressedFirst, b, 13, id, 1))
            assertTrue(KernelScreen.lostAt(pressedFirst, pressedFirst, b, 11, 0, 0))
            assertEquals(2L, KernelScreen.rangeRevision(dragged, pressedFirst, 5, id, 2))
            assertNull(KernelScreen.rangeRevision(dragged, pressedFirst, 5, id, 1))
            assertNull(KernelScreen.rangeRevision(dragged, pressedFirst, 6, id, 2))
            assertNull(KernelScreen.hitRevision(dragged, pressedFirst, 5, id, 2))
            // A pane sample may anchor only on the screen it was requested on; scrolling in between is fine.
            val basis = checkNotNull(screen.projectionBasis())
            val sample = com.briqt.moke.core.uniffi.VtGridAnchor(0, basis.copy(shift = basis.shift + 3))
            val history = screen.screen.historyGeneration
            assertTrue(DirectoryAnchor.sampleHolds(basis.alternate, basis.screenEpoch, history, sample, screen))
            assertFalse(DirectoryAnchor.sampleHolds(basis.alternate, basis.screenEpoch - 1, history, sample, screen))
            // With the range drawn, the press's card copies nothing; only the toolbar copies the range.
            assertEquals(HeldRoute.NONE, heldRoute(true, TextAction.COPY, record.selectionKind(), free = false))
            assertEquals(HeldRoute.RANGE, heldRoute(false, TextAction.COPY, record.selectionKind(), free = true))
            assertEquals(HeldRoute.HIT, heldRoute(true, TextAction.COPY, 2, free = false))
            // A search target is placed only on the screen and history generation it was found in, once the projection
            // has caught up with it, and while its row has not scrolled out.
            val at = com.briqt.moke.core.uniffi.VtBasis(false, 3, 2, 100)
            fun placed(now: com.briqt.moke.core.uniffi.VtBasis, row: Int = -5, version: Long = 7) =
                KernelScreen.place(at, version, row, now, 9, 50, 24).let { it.placement to it.row }
            val place = com.termux.terminal.TerminalEngine.Search.PLACE
            val wait = com.termux.terminal.TerminalEngine.Search.WAIT
            val gone = com.termux.terminal.TerminalEngine.Search.GONE
            assertEquals(place to -9, placed(at.copy(shift = 104)))
            assertEquals(wait, placed(at, version = 10).first)
            assertEquals(gone, placed(at.copy(historyGeneration = 3)).first)
            assertEquals(gone, placed(at.copy(screenEpoch = 4)).first)
            assertEquals(gone, placed(at.copy(alternate = true)).first)
            assertEquals(place to -50, placed(at.copy(shift = 101), row = -49))
            assertEquals(gone, placed(at.copy(shift = 101), row = -50).first)
            assertEquals(HeldRoute.NONE, heldRoute(true, TextAction.OPEN, 2, free = true))
            // The menu checks a paste while the selection stands, then closes it and pastes as approved.
            var closed = false
            val pasted = mutableListOf<Boolean>()
            val acted = mutableListOf<TextAction>()
            fun menu() = HeldMenu(
                allowed = { if (closed) emptyList() else listOf(TextAction.COPY, TextAction.PASTE) },
                close = { closed = true },
                paste = { upload -> Runnable { pasted += upload } },
                act = { acted += it },
            )
            menu().click(TerminalController.ITEM_PASTE_PLAIN, false)
            closed = false
            menu().click(TerminalController.ITEM_PASTE_UPLOAD, false)
            closed = false
            menu().click(TextAction.COPY.ordinal + 1, false)
            assertEquals(listOf(false, true), pasted)
            assertEquals(listOf(TextAction.COPY), acted)
            assertFalse("a copy closes the selection itself once done", closed)
            // A handle that scrolled the view reports again only in a frame drawn at the viewport it moved to.
            assertTrue(dragTargetDrawn(-1, 0f, -1, 0f))
            assertFalse(dragTargetDrawn(-1, 0f, 0, 0f))
            assertFalse(dragTargetDrawn(-3, 0.5f, -3, 0f))
            // A pane observation is sampled once: republished it waits, after a screen change it is spent.
            val sampling = PaneSampling("pane", 3, 1, false, 7, 2)
            assertEquals(PaneStep.START, paneStep(null, sampling))
            assertEquals(PaneStep.WAIT, paneStep(sampling, sampling))
            assertEquals(PaneStep.SPENT, paneStep(sampling, sampling.copy(screenEpoch = 8)))
            assertEquals(PaneStep.START, paneStep(sampling, sampling.copy(generation = 4)))
            screen.release(checkNotNull(screen.held))
            until("selection cleared") { draw(); screen.drawn?.selectionId() == 0L }
            assertNull("a replaced press reported", older)
            val current = second.transport as KernelSshTransport
            assertTrue(current.dispatch { throw com.briqt.moke.core.uniffi.VtException.Stale() })
            assertTrue(current.dispatch { throw com.briqt.moke.core.uniffi.VtException.Limit() })
            assertTrue(current.dispatch { throw com.briqt.moke.core.uniffi.VtException.Closed() })
            val entered = CompletableDeferred<Unit>()
            val resume = CompletableDeferred<Unit>()
            var native: com.briqt.moke.core.uniffi.TerminalHandle? = null
            assertTrue(current.dispatch { native = it; entered.complete(Unit); resume.await() })
            try {
                until("pump suspended") { entered.isCompleted }
                repeat(256) { assertTrue(current.dispatch {}) }
                assertFalse(current.dispatch {})
                screen.visibilityChanged()
                next.updateSize(90, 24, 8, 16)
                screen.resetPalette()
                next.updateSize(92, 24, 8, 16)
            } finally {
                resume.complete(Unit)
            }
            until("latest size after congestion") {
                screen.frame(1, 0, 0f, -1, -1, -1, -1, null, null)?.columns() == 92
            }
            assertNull(ShadowToast.getTextOfLatestToast())
            screen.detachView(1)
            current.submit("go", true)
            until("remote exit") { !next.isRunning }
            assertEquals(0,next.exitStatus)
            screen.viewport(2,0,0f)
            until("retained tail") {
                screen.frame(2,0,0f,-1,-1,-1,-1,null,null)?.let { screen.displayed(it) }
                screen.visibleText(0).contains("TAIL")
            }
            // Search pages through the long history as the view polls it, without frames drawn in between. Before
            // every poll a projection reports newer text: the completed pass is still delivered with its count and
            // focus, its target is the row that shows the newest match, and a pass for the newer text is due.
            val handle = checkNotNull(native)
            val projected = handle.next(0uL).let { it.copy(gap = false, update = it.update.copy(events = emptyList())) }
            val newer = projected.copy(update = projected.update.copy(textVersion = projected.update.textVersion + 1,
                searchRefreshNeeded = true))
            var found: com.termux.terminal.TerminalEngine.Search? = null
            until("search over long history while changes arrive") {
                screen.project(handle, newer)
                screen.search("TAIL").also { found = it }.complete()
            }
            val result = checkNotNull(found)
            assertTrue(result.count() > 0)
            val target = result.target(result.focus())
            assertEquals(com.termux.terminal.TerminalEngine.Search.PLACE, result.placement(target))
            assertEquals(screen.visibleText(0).lines().indexOfLast { it.contains("TAIL") }, result.row(target))
            assertTrue(screen.needsSearchRefresh())
            // A report at the text version a pass covered needs no further pass.
            val covered = projected.copy(update = projected.update.copy(searchRefreshNeeded = true))
            until("search with covered changes") { screen.project(handle, covered); screen.search("TAI").complete() }
            assertFalse(screen.needsSearchRefresh())
            // Steps asked for while a pass runs are all sent, in order, before the next pass: two ups move two
            // matches, a later down takes one back, and nothing moves once the search is closed.
            val runs = "xxxxxxxx"
            until("search for steps") { screen.search(runs).complete() }
            val stepping = screen.search(runs)
            val last = stepping.focus()
            assertTrue(last >= 3)
            fun duringPass(vararg forward: Boolean) {
                screen.project(handle, newer)
                screen.search(runs)
                forward.forEach { stepping.step(it) }
            }
            duringPass(false, false)
            until("two ups") { stepping.focus() == last - 2 }
            duringPass(false, false, true)
            until("two ups and a down") { stepping.focus() == last - 3 }
            duringPass(false, false)
            screen.clearSearch()
            until("a later query completes") { screen.search("TAIL").complete() }
            assertEquals(last - 3, stepping.focus())
            screen.project(handle, projected)
            // A query too large to search stops and clears instead of starting again every frame.
            val oversized = "x".repeat(32769)
            until("oversized query stops") { screen.search(oversized).complete() }
            assertEquals(0, screen.search(oversized).count())
            assertFalse(screen.needsSearchRefresh())
            screen.clearSearch()
            next.updateSize(82, 25, 8, 16)
            screen.resetPalette()
            until("resize retained screen") {
                screen.frame(2,0,0f,-1,-1,-1,-1,null,null)?.columns() == 82
            }
            assertFalse(first.dataReady.value)
            assertTrue(second.dataReady.value)
            assertEquals(1,bells)

            val remote = checkNotNull(System.getenv("MOKE_SSH_IT_TUNNEL")).substringAfterLast(':')
            val observed = app.sessions.open(host.copy(forwardPorts = remote).summary(), networkEpoch = 0, observeTmux = true,
                suppressLogin = true, ephemeral = true)
            sessions.add(observed)
            observed.session.updateSize(80,24,8,16)
            until("ready with observer") { observed.dataReady.value }
            val connection = observed.transport as TmuxConnection
            assertEquals(TmuxObserverCapability.Supported, connection.tmuxObserverCapability)
            val nonce = checkNotNull(connection.tmuxNonce)
            assertTrue(nonce.isNotEmpty())
            assertFalse(connection.tmuxOwnerRequired)
            assertTrue(observed.tmux.supported)
            // Keep the shell in the witnessed directory until the probe completes.
            // A new interactive prompt can immediately overwrite the title.
            observed.session.write("cd /tmp && printf '\\033]2;witness\\007' && read marker\r")
            until("shell witness") { observed.session.title == "witness" }
            val forwards = checkNotNull(observed.forwards)
            until("automatic listener") { forwards.entries.value.any { it.state == PortForwards.State.ACTIVE } }
            com.briqt.moke.core.uniffi.uniffiCallbackInterfaceSshHooks.register(com.briqt.moke.core.uniffi.UniffiLib)
            com.briqt.moke.core.uniffi.uniffiCallbackInterfaceSshStreamObserver.register(com.briqt.moke.core.uniffi.UniffiLib)
            withContext(Dispatchers.IO) {
                Socket("127.0.0.1", forwards.entries.value.single().localPort).use {
                    it.soTimeout = 5000
                    it.getOutputStream().write("GET / HTTP/1.0\r\n\r\n".toByteArray())
                    it.shutdownOutput()
                    assertTrue(it.getInputStream().bufferedReader().readLine().startsWith("HTTP/"))
                }
            }
            KernelFiles(observed.host, null, app).use {
                assertEquals("/tmp", it.probeWitnessedShellCwd(nonce, null))
            }
        } finally {
            sessions.forEach { app.sessions.close(it.id) }
            HostKeyPrompt.autoTrust = old
            HostKeyPrompt.onWaitForTest = null
            until("application work reclaimed") { app.kernelHost.idle }
            app.kernelHost.finishApplication()
        }
    }
}
