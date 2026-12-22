package com.briqt.moke.terminal.attach

import android.app.Application
import android.content.pm.ProviderInfo
import android.net.Uri
import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.node.RootForTest
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.test.core.app.ApplicationProvider
import com.briqt.moke.R
import com.briqt.moke.core.uniffi.AttachResult
import com.briqt.moke.core.uniffi.HostAnswer
import com.briqt.moke.terminal.KernelScreen
import com.briqt.moke.terminal.KernelTerminal
import com.briqt.moke.terminal.TerminalAlerts
import com.termux.terminal.TerminalSessionClient
import com.briqt.moke.core.uniffi.OperationId
import com.briqt.moke.core.uniffi.TerminalContext
import com.briqt.moke.data.Route
import com.briqt.moke.terminal.HostAttempt
import com.briqt.moke.terminal.PreviewTransport
import com.briqt.moke.terminal.TailscaleSshAuth
import com.briqt.moke.ui.finishTerminalApplication
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import com.briqt.moke.data.Host
import com.briqt.moke.data.HostProtocol
import com.briqt.moke.data.summary
import com.briqt.moke.terminal.RustTmuxSession
import com.briqt.moke.terminal.TmuxCommands
import com.briqt.moke.core.uniffi.TmuxAction
import com.briqt.moke.core.uniffi.TmuxInput
import com.briqt.moke.core.uniffi.TmuxScope as CoreScope
import com.briqt.moke.terminal.TmuxUiFixture
import com.briqt.moke.terminal.TermSession
import com.briqt.moke.terminal.TerminalController
import com.briqt.moke.terminal.TmuxBinding
import com.briqt.moke.terminal.TmuxClientId
import com.briqt.moke.terminal.TmuxIntent
import com.briqt.moke.terminal.TmuxOwnerProof
import com.briqt.moke.terminal.TmuxPane
import com.briqt.moke.terminal.TmuxPaneSnapshot
import com.briqt.moke.terminal.TmuxScope
import com.briqt.moke.terminal.TmuxServerId
import com.briqt.moke.terminal.TmuxSessionRef
import com.briqt.moke.ui.AttachmentOverlay
import com.briqt.moke.ui.AttachmentPick
import com.briqt.moke.ui.PickerDecision
import com.briqt.moke.ui.Screen
import com.briqt.moke.ui.TerminalContentLayout
import com.briqt.moke.ui.TerminalViewport
import com.briqt.moke.ui.attachmentAtTop
import com.briqt.moke.ui.blocker
import com.briqt.moke.MokeApplication
import com.briqt.moke.terminal.RecordingTerminal
import com.termux.terminal.TerminalSession
import com.termux.view.TerminalView
import java.time.Duration
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowToast

@RunWith(RobolectricTestRunner::class)
// The terminal never starts; pane changes reach it through the application's coroutine scope.
@Config(sdk = [36], application = MokeApplication::class)
class AttachmentInsertionTest {
    @org.junit.After fun releaseApplication() = com.briqt.moke.ui.finishTerminalApplication()

    private object NoCommands : TmuxCommands {
        override fun post(input: TmuxInput): Nothing = error("Unexpected input")
        override suspend fun fact(input: TmuxInput): Nothing = error("Unexpected input")
        override suspend fun request(source: CoreScope, action: TmuxAction, waiterOnly: Boolean): Nothing =
            error("Unexpected request")
        override suspend fun snapshot(key: CoreScope) = null
        override suspend fun reconnectIntent(key: CoreScope) = null
    }

    private val app = ApplicationProvider.getApplicationContext<Application>()
    private val scope = MainScope()
    private val controller = TerminalController(app)
    private val transport = RecordingTerminal(app)
    private val session = TerminalSession(transport, 2000, controller, transport)
    private fun target(
        host: Host = Host(), persistent: Boolean = true,
        session: TerminalSession = this.session, transport: KernelTerminal = this.transport,
    ) = TermSession(
        id = "s", host = host.summary(), keepAliveEligible = persistent, controller = controller, session = session, transport = transport,
        jumpHost = null, network = null, scopeKey = TmuxScope("host", "session"), tmuxIntent = TmuxIntent.None,
        title = MutableStateFlow(""), baseTitleState = MutableStateFlow(""), customTitle = MutableStateFlow(null),
        displayTitleState = MutableStateFlow(""), alive = MutableStateFlow(true), startedAt = 0,
        bindTmux = { RustTmuxSession(it, 0, NoCommands, app) },
    )
    private val ts = target()
    private val uploads = AttachmentUploads(app, scope) { it === ts }
    private val receipt = AttachmentStatus.Uploaded(listOf("/dir/图.png", "/dir/b.txt"), "/dir", false)

    /** A measured screen registered for visibility; disposing it unregisters it. */
    @After fun close() {
        scope.cancel()
        session.dispose()
        controller.view = null
    }

    @Test(timeout = 30_000)
    fun anEarlierBackgroundCommandPreventsInsertion() = settleWithPump(close = false)

    @Test(timeout = 30_000)
    fun closingWithAnEnqueuedBarrierSettlesOnceWithoutInserting() = settleWithPump(close = true)

    @Test(timeout = 30_000)
    fun backgroundAfterQueueingTheBarrierLeavesAManualReceipt() = changeAfterBarrier { TerminalAlerts.onAppStopped() }

    @Test(timeout = 30_000)
    fun returningToTheSameSessionCannotRestoreTheVisibleEpoch() = changeAfterBarrier {
        TerminalAlerts.visibleSessionId = null
        TerminalAlerts.visibleSessionId = it.id
    }

    @Test(timeout = 30_000)
    fun typingAfterQueueingTheBarrierLeavesAManualReceipt() = changeAfterBarrier { it.noteUserInput() }

    private fun changeAfterBarrier(change: (TermSession) -> Unit): Unit = runBlocking {
        val application = app as MokeApplication
        val access = application.connectionAccess
        val attempt = HostAttempt(application, access, access.bind(Route.Ok(ts.host, null, null))) {}
        val terminal = PreviewTransport(application)
        val client = object : TerminalSessionClient by controller {
            override fun engineSessionId() = ts.id
            override fun activeTerminalId() = TerminalAlerts.visibleSessionId
            override fun observeTerminalVisibility(callback: Runnable?) = controller.observeTerminalVisibility(callback)
            override fun terminalVisible() = TerminalAlerts.appVisible
        }
        val local = TerminalSession(terminal, 200, client, terminal)
        val live = target(session = local, transport = terminal)
        val uploads = AttachmentUploads(app, scope) { it === live }
        val paused = CompletableDeferred<Unit>()
        val queued = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val resume = CompletableDeferred<Unit>()
        suspend fun until(ready: () -> Boolean) = withTimeout(10_000) {
            while (!ready()) {
                shadowOf(Looper.getMainLooper()).idle()
                yield()
            }
        }
        try {
            TerminalAlerts.onAppStarted()
            TerminalAlerts.visibleSessionId = live.id
            local.updateSize(40, 10, 8, 16)
            val screen = local.emulator as KernelScreen
            screen.viewport(1, 0, 0f)
            val expected = screen.context()
            assertTrue(expected.visible)
            assertTrue(terminal.dispatch {
                paused.complete(Unit)
                withTimeout(15_000) { release.await() }
            })
            until { paused.isCompleted }
            val uri = Uri.parse("content://files/document")
            shadowOf(app.packageManager).addOrUpdateProvider(ProviderInfo().apply {
                authority = uri.authority
                packageName = "documents"
                name = "documents.Provider"
            })
            uploads.uploaderForTest = { _, _, batch ->
                attempt.attachmentBarrier = {
                    checkNotNull(uploads.barrier(live, batch) {}).also { queued.complete(Unit) }
                }
                val answer = attempt.settleAttachment(TailscaleSshAuth.Owner())
                AttachResult.Uploaded("/dir", listOf("/dir/file"), answer.insert)
            }
            assertTrue(uploads.start(live, listOf(uri)))
            until { queued.isCompleted }
            // Hold the next context behind the barrier until the host has answered.
            assertTrue(terminal.dispatch { withTimeout(15_000) { resume.await() } })
            change(live)
            assertTrue(screen.context() != expected)
            release.complete(Unit)
            until { live.attachments.value is AttachmentStatus.Uploaded }
            assertEquals(false, (live.attachments.value as AttachmentStatus.Uploaded).inserted)
        } finally {
            release.complete(Unit)
            resume.complete(Unit)
            uploads.forget(live.id)
            terminal.close()
            local.dispose()
            TerminalAlerts.visibleSessionId = null
            TerminalAlerts.resetVisibilityForTest()
            finishTerminalApplication()
        }
    }

    private fun settleWithPump(close: Boolean): Unit = runBlocking {
        val application = app as MokeApplication
        val access = application.connectionAccess
        val attempt = HostAttempt(application, access, access.bind(Route.Ok(ts.host, null, null))) {}
        val terminal = PreviewTransport(application)
        val local = TerminalSession(terminal, 200, TerminalController(application), terminal)
        val paused = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val queued = CompletableDeferred<Unit>()
        val expected = TerminalContext(true, 1, 0u, 0u, 0u)
        var answers = 0
        suspend fun until(ready: () -> Boolean) = withTimeout(10_000) {
            while (!ready()) {
                shadowOf(Looper.getMainLooper()).idle()
                yield()
            }
        }
        try {
            local.updateSize(40, 10, 8, 16)
            assertTrue(terminal.dispatch {
                it.changeContext(expected, 0u)
                paused.complete(Unit)
                withTimeout(15_000) { release.await() }
            })
            until { paused.isCompleted }
            assertTrue(terminal.dispatch { it.changeContext(expected.copy(visible = false, epoch = 2), 0u) })
            attempt.attachmentBarrier = {
                AttachmentBarrier(checkNotNull(terminal.barrier())) { true }.also { queued.complete(Unit) }
            }
            val result = async(Dispatchers.Default) {
                attempt.settleAttachment(TailscaleSshAuth.Owner()).also { answers++ }
            }
            until { queued.isCompleted }
            assertTrue(!result.isCompleted)
            if (close) terminal.close() else release.complete(Unit)
            until { result.isCompleted }
            assertEquals(HostAnswer.Settled(!close), result.await())
            assertEquals(1, answers)
            if (!close) {
                val inserted = async(Dispatchers.Default) { terminal.insert("file ", expected) }
                until { inserted.isCompleted }
                assertTrue(!inserted.await())
            }
        } finally {
            release.complete(Unit)
            terminal.close()
            local.dispose()
            finishTerminalApplication()
        }
    }

    @Test(timeout = 20_000)
    fun becomingManagedWithoutAPaneInvalidatesTheOldInput(): Unit = runBlocking {
        val input = ts.attachmentInput()
        TmuxUiFixture(ts.scopeKey, bridge = (app as MokeApplication).kernelHost).use { fixture ->
            val plain = fixture.state
            fixture.refresh()
            val bound = checkNotNull(fixture.state.pane).binding
            ts.notePaneSample(plain.copy(lastBinding = bound, pane = null))
            ts.notePaneSample(plain)
            assertTrue(input != ts.attachmentInput())
        }
    }

    @Test(timeout = 20_000)
    fun aTargetChangeAndReturnInvalidatesTheOldInput() {
        val input = ts.attachmentInput()
        TmuxUiFixture(ts.scopeKey, bridge = (app as MokeApplication).kernelHost).use { fixture ->
            ts.notePaneSample(fixture.state.copy(targetChanged = true))
            ts.notePaneSample(fixture.state)
            assertTrue(input != ts.attachmentInput())
        }
    }

    @Test(timeout = 20_000)
    fun retryAfterAPaneChangeCanOnlyUpload(): Unit = runBlocking {
        TmuxUiFixture(ts.scopeKey, bridge = (app as MokeApplication).kernelHost).use { fixture ->
            fixture.refresh()
            ts.notePaneSample(fixture.state)
            ts.tmux.publish(fixture.state)
            val original = checkNotNull(ts.attachmentInput())
            val context = TerminalContext(true, 1, 0u, 1u, 1u)
            val root = OperationId(1u, 2u)
            assertEquals(context, eligibleContext(original, ts.attachmentInput(), root, context))
            val sample = checkNotNull(fixture.state.pane)
            val other = fixture.state.copy(pane = sample.copy(pane = sample.pane.copy(id = "%2")))
            ts.notePaneSample(other)
            ts.tmux.publish(other)
            assertNull(eligibleContext(original, ts.attachmentInput(), root, context))
            assertNull(eligibleContext(original, original, null, context))
            assertNull(eligibleContext(null, original, root, context))
        }
    }

    @Test fun shareRejectsTelnetTemporaryReplacedAndFailedSessions() {
        val anyCurrent = AttachmentUploads(app, scope) { true }
        assertEquals(R.string.attach_session_gone, anyCurrent.blocker(target(Host(hostProtocol = HostProtocol.TELNET))))
        assertEquals(R.string.attach_session_gone, anyCurrent.blocker(target(persistent = false)))
        assertEquals(R.string.attach_session_gone, uploads.blocker(target()))
        assertEquals(R.string.attach_connecting, uploads.blocker(ts))
        ts.dataReady.value = true
        assertEquals(R.string.attach_missing_user, uploads.blocker(ts))
        ts.attachments.value = AttachmentStatus.Uploading(1, 0, null)
        assertEquals(R.string.attach_upload_in_progress, uploads.blocker(ts))
        ts.connectFailed.value = true
        assertEquals(R.string.attach_session_gone, uploads.blocker(ts))
    }

    @Test fun pickerReturnRequiresTheSameLiveVisitAndRouteButInputOnlySuppressesInsertion() {
        val page = Screen.Terminal(ts.id)
        ts.dataReady.value = true
        val pick = AttachmentPick(ts, page)
        assertEquals(PickerDecision.INSERT_IF_UNCHANGED, pick.decision(ts, page, true, true))
        assertEquals(PickerDecision.REJECT, pick.decision(ts, Screen.Terminal(ts.id), true, true))
        assertEquals(PickerDecision.REJECT, pick.decision(target().apply { dataReady.value = true }, page, true, true))
        assertEquals(PickerDecision.REJECT, pick.decision(ts, page, false, true))
        assertEquals(PickerDecision.UPLOAD_ONLY, pick.decision(ts, page, true, false))
        ts.noteUserInput()
        assertEquals(PickerDecision.UPLOAD_ONLY, pick.decision(ts, page, true, true))
        ts.dataReady.value = false
        assertEquals(PickerDecision.REJECT, pick.decision(ts, page, true, true))
    }

    @Test fun abandonedPickerCanBeReplacedAndLateResultsCannotClaimItsSuccessor() = runBlocking {
        val page = Screen.Terminal(ts.id)
        val abandoned = AttachmentPick(ts, page)
        val pending = MutableStateFlow<AttachmentPick?>(abandoned)
        abandoned.launchOnce(pending, { true }) {}
        abandoned.launchOnce(pending, { true }) { error("Relaunched after recreation") }
        val replacement = AttachmentPick(ts, page)
        assertTrue(abandoned.token != replacement.token)
        pending.value = replacement
        val lifecycle = testLifecycle()
        abandoned.finish(pending, lifecycle, { true }, { null }) { _, _ -> error("Stale callback") }
        assertSame(replacement, pending.value)
        replacement.launchOnce(pending, { true }) {}
        replacement.finish(pending, lifecycle, { true }, { null }) { _, auto -> assertTrue(auto) }
        assertNull(pending.value)
    }

    @Test fun failedOrCancelledPickerLaunchReleasesOnlyItsOwnRequest(): Unit = runBlocking {
        val page = Screen.Terminal(ts.id)
        val pick = AttachmentPick(ts, page)
        val pending = MutableStateFlow<AttachmentPick?>(pick)
        val job = launch(start = CoroutineStart.UNDISPATCHED) {
            pick.launchOnce(pending, { awaitCancellation() }) { error("Cancelled") }
        }
        job.cancelAndJoin()
        assertNull(pending.value)
        pending.value = pick
        val failure = runCatching { pick.launchOnce(pending, { true }) { throw SecurityException() } }
        assertTrue(failure.exceptionOrNull() is SecurityException)
        assertNull(pending.value)
        val next = AttachmentPick(ts, page)
        pending.value = pick
        pick.launchOnce(pending, { pending.value = next; true }) { error("Changed during validation") }
        assertSame(next, pending.value)
    }

    @Test fun supersedingDuringPaneOrRouteCheckDropsTheOldResult() = runBlocking {
        val page = Screen.Terminal(ts.id)
        for (replaceDuringPane in listOf(true, false)) {
            val pick = AttachmentPick(ts, page)
            val next = AttachmentPick(ts, page)
            val pending = MutableStateFlow<AttachmentPick?>(pick)
            pick.finish(pending, testLifecycle(),
                verifyPane = { if (replaceDuringPane) pending.value = next; true },
                checkTarget = {
                    assertTrue(!replaceDuringPane)
                    pending.value = next
                    null
                },
            ) { _, _ -> error("A newer picker owns this result") }
            assertSame(next, pending.value)
        }
    }

    @Test fun losingForegroundDuringVerificationDisablesInsertionEvenAfterResuming() = runBlocking {
        for (resume in listOf(false, true)) {
            val pick = AttachmentPick(ts, Screen.Terminal(ts.id))
            val pending = MutableStateFlow<AttachmentPick?>(pick)
            val lifecycle = testLifecycle()
            var delivered: Boolean? = null
            pick.finish(pending, lifecycle,
                verifyPane = {
                    lifecycle.currentState = Lifecycle.State.STARTED
                    true
                },
                checkTarget = {
                    if (resume) lifecycle.currentState = Lifecycle.State.RESUMED
                    null
                },
            ) { _, auto -> delivered = auto }
            assertEquals(false, delivered)
            assertNull(pending.value)
        }
    }

    private fun testLifecycle(): LifecycleRegistry {
        val owner = object : LifecycleOwner {
            override val lifecycle = LifecycleRegistry(this)
        }
        return owner.lifecycle.apply { currentState = Lifecycle.State.RESUMED }
    }

    @Test fun openingAnEditorEvenBrieflyLeavesOnlyManualInsertion() {
        ts.dataReady.value = true
        val page = Screen.Terminal(ts.id)
        val pick = AttachmentPick(ts, page)
        ts.attachmentInputTracker.setBlocked(true)
        assertNull(ts.attachmentInput())
        ts.attachmentInputTracker.setBlocked(false)
        assertEquals(PickerDecision.UPLOAD_ONLY, pick.decision(ts, page, true, true))
        assertEquals(PickerDecision.INSERT_IF_UNCHANGED, AttachmentPick(ts, page).decision(ts, page, true, true))
    }

    @Test fun paneRefreshIsSafeButSwitchingAwayOrLosingEvidenceIsSticky() = runBlocking {
        val owner = TmuxOwnerProof("nonce", 55, 1000, 44, "/dev/pts/4")
        val server = TmuxServerId(101, 1234, "/socket")
        val binding = TmuxBinding(ts.scopeKey, owner, TmuxClientId(201, 1200, owner.tty), TmuxSessionRef(server, "a", 1, "a"))
        val pane = TmuxPaneSnapshot(binding, 1, TmuxPane("%1", "title", "/"))
        val tracker = ts.attachmentInputTracker
        val first = tracker.observe(pane)
        assertEquals(first, tracker.observe(pane.copy(generation = 2)))
        tracker.observe(pane.copy(pane = pane.pane.copy(id = "%2")))
        val returned = tracker.observe(pane)
        assertTrue(returned > first)
        tracker.observe(null)
        assertTrue(tracker.observe(pane) > returned)
        TmuxUiFixture(ts.scopeKey, bridge = (app as MokeApplication).kernelHost).use { terminal ->
            terminal.refresh()
            terminal.end()
            ts.tmux.publish(terminal.state)
            assertTrue(ts.tmuxState.value.lastBinding != null)
            assertNull(ts.attachmentInput())
        }
    }

    @Test fun unreadablePastePreservesManualReceiptAndReportsFailure() {
        ts.attachments.value = receipt
        val inaccessible = listOf(Uri.parse("content://missing.example.org/file"))
        for (announced in listOf(false, true)) {
            uploads.offer(ts, inaccessible, announced)
            assertSame(receipt, ts.attachments.value)
            assertEquals(app.getString(R.string.attach_unreadable), ShadowToast.getTextOfLatestToast())
        }
    }

    @Test fun cancelledConfirmationCancelledUploadAndFailureRestoreTheManualReceipt() {
        val uri = Uri.parse("content://files/document")
        shadowOf(app.packageManager).addOrUpdateProvider(ProviderInfo().apply {
            authority = uri.authority
            packageName = "documents"
            name = "documents.Provider"
        })
        ts.attachments.value = receipt
        uploads.offer(ts, listOf(uri), announced = false)
        uploads.dismiss(ts, ts.attachments.value as AttachmentStatus.Confirm)
        assertSame(receipt, ts.attachments.value)

        uploads.offer(ts, listOf(uri), announced = true)
        assertTrue(ts.attachments.value is AttachmentStatus.Uploading)
        uploads.cancel(ts)
        assertSame(receipt, ts.attachments.value)

        uploads.offer(ts, listOf(uri), announced = false)
        uploads.confirm(ts)
        // No remote username, so the worker fails before opening a connection.
        val frames = shadowOf(Looper.getMainLooper())
        runBlocking {
            withTimeout(3_000) {
                while (ts.attachments.value is AttachmentStatus.Uploading) {
                    frames.idle()
                    yield()
                }
            }
        }
        val failure = ts.attachments.value as AttachmentStatus.Failed
        assertEquals(app.getString(R.string.attach_missing_user), failure.message)
        uploads.dismiss(ts, failure)
        assertSame(receipt, ts.attachments.value)
        uploads.dismiss(ts, receipt)
        assertNull(ts.attachments.value)
    }

    @Test fun acceptedInsertionLeavesACopyableReceiptAndCannotInsertTwice() {
        ts.attachments.value = receipt
        assertTrue(uploads.canTake(ts))
        session.initializeEmulator(80, 24, 10, 20)
        // A terminal that is not ready refuses the insertion.
        uploads.insert(ts)
        shadowOf(Looper.getMainLooper()).idle()
        assertSame(receipt, ts.attachments.value)
        assertEquals(listOf("/dir/图.png /dir/b.txt " to null), transport.inserted)
        assertEquals(app.getString(R.string.attach_insert_failed), ShadowToast.getTextOfLatestToast())

        transport.accepts = true
        uploads.insert(ts)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(receipt.copy(inserted = true), ts.attachments.value)
        uploads.insert(ts)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(2, transport.inserted.size)
    }

    @Test fun anEndedSessionKeepsPathsAvailable() {
        ts.attachments.value = receipt
        transport.accepts = true
        session.initializeEmulator(80, 24, 10, 20)
        (ts.alive as MutableStateFlow).value = false
        uploads.insert(ts)
        shadowOf(Looper.getMainLooper()).idle()
        assertSame(receipt, ts.attachments.value)
        assertTrue(transport.inserted.isEmpty())
        assertEquals(app.getString(R.string.attach_session_gone), ShadowToast.getTextOfLatestToast())
    }

    @Test fun copyIsExplicitAndCleanAndFailureKeepsEvenAnInsertedReceipt() {
        ts.attachments.value = receipt.copy(inserted = true)
        uploads.copy(ts) { throw SecurityException() }
        assertTrue((ts.attachments.value as AttachmentStatus.Uploaded).copyFailed)
        var clipboard = ""
        uploads.copy(ts) { clipboard = it }
        assertEquals("/dir/图.png /dir/b.txt", clipboard)
        assertNull(ts.attachments.value)
    }

    @Test fun oldTimerCannotDismissAnotherBatchWithIdenticalPaths() {
        val old = receipt.copy(inserted = true)
        val latest = AttachmentStatus.Uploaded(old.paths, old.directory, true)
        ts.attachments.value = latest
        uploads.dismiss(ts, old)
        assertSame(latest, ts.attachments.value)
    }

    @Test fun scrollingBackAlwaysLeavesTheJumpButtonEdgeClear() {
        assertTrue(attachmentAtTop(receipt, bottomOccupied = false, topRow = -5, cursorAtBottom = false))
        assertTrue(attachmentAtTop(receipt, bottomOccupied = true, topRow = 0, cursorAtBottom = false))
        assertTrue(attachmentAtTop(receipt, bottomOccupied = false, topRow = 0, cursorAtBottom = true))
        assertTrue(!attachmentAtTop(receipt, bottomOccupied = false, topRow = 0, cursorAtBottom = false))
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun overlaysDoNotResizeTheTerminalOrItsTransport() {
        org.robolectric.shadows.ShadowChoreographer.setPaused(true)
        org.robolectric.shadows.ShadowChoreographer.setFrameDelay(Duration.ofMillis(16))
        val owner = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        val activity = owner.get()
        val view = TerminalView(activity, null)
        view.setTerminalViewClient(controller)
        view.setTextSize(16)
        view.attachSession(session)
        val sizes = mutableListOf<Pair<Int, Int>>()
        view.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> sizes += view.width to view.height }
        var rendered: AttachmentStatus? = null
        lateinit var root: RootForTest
        var overlayHeight = 0
        val frames = shadowOf(Looper.getMainLooper())
        try {
            activity.setContent {
                root = LocalView.current as RootForTest
                TerminalContentLayout(Modifier.height(152.dp), { 80 }, {}) {
                    val status = ts.attachments.collectAsState().value
                    TerminalViewport(
                        modifier = Modifier.fillMaxSize(),
                        hasAttachment = status != null,
                        terminal = { AndroidView({ view }, Modifier.fillMaxSize()) },
                        search = { Spacer(Modifier.height(60.dp)) },
                        attachment = {
                            SideEffect { rendered = status }
                            status?.let {
                                AttachmentOverlay(ts, uploads, it, canInsert = true, focused = true,
                                    modifier = Modifier.onSizeChanged { size -> overlayHeight = size.height })
                            }
                        },
                        // A panel can occupy the entire viewport while the search bar is open.
                        bottom = { Spacer(Modifier.fillMaxSize()) },
                    )
                    Spacer(Modifier.height(48.dp))
                }
            }
            frames.idleFor(Duration.ofMillis(250))
            assertTrue(view.height > 0 && view.width > 0)
            root.measureAndLayoutForTest()
            val initial = view.width to view.height
            sizes.clear()
            transport.resizes = 0
            // Allow the flow collector, recomposition and subcomposition to take separate frames.
            fun show(status: AttachmentStatus?) {
                ts.attachments.value = status
                repeat(30) {
                    frames.idle()
                    Snapshot.sendApplyNotifications()
                    frames.idleFor(Duration.ofMillis(16))
                    root.measureAndLayoutForTest()
                    if (rendered === status) {
                        root.updateSemanticsForTest()
                        return
                    }
                }
                assertSame(status, rendered)
            }
            for (status in listOf(
                AttachmentStatus.Confirm(3), AttachmentStatus.Uploading(2, 0, null),
                AttachmentStatus.Uploading(2, 50, 100), receipt, receipt.copy(inserted = true),
                AttachmentStatus.Failed("Failed ".repeat(40), true), null,
            )) {
                show(status)
                if (status is AttachmentStatus.Confirm || status === receipt) {
                    fun descendants(node: SemanticsNode): List<SemanticsNode> = listOf(node) + node.children.flatMap(::descendants)
                    val nodes = descendants(root.semanticsOwner.rootSemanticsNode)
                    val scroll = nodes.mapNotNull { it.config.getOrNull(SemanticsProperties.VerticalScrollAxisRange) }.single()
                    assertTrue("Short cards must allow scrolling to actions", scroll.maxValue() > 0)
                    val buttons = nodes.filter { SemanticsActions.OnClick in it.config }
                    assertEquals(if (status === receipt) 3 else 2, buttons.size)
                    val right = buttons.maxOf { it.positionInRoot.x + it.size.width }
                    assertTrue("Actions must reach the end of the card", right >= view.width - 8 * root.density.density)
                }
                if (status != null) assertTrue("$status overlay=$overlayHeight viewport=${view.height}", overlayHeight in 1 until view.height)
                assertEquals(initial, view.width to view.height)
            }
            show(receipt)
            frames.idleFor(Duration.ofMillis(3_200))
            assertSame(receipt, ts.attachments.value)
            val automatic = receipt.copy(inserted = true)
            show(automatic)
            frames.idleFor(Duration.ofMillis(2_900))
            assertSame(automatic, ts.attachments.value)
            frames.idleFor(Duration.ofMillis(300))
            assertNull(ts.attachments.value)
            assertTrue(sizes.all { it == initial })
            assertEquals(0, transport.resizes)
            // The count does follow the terminal's size.
            view.setTextSize(24)
            assertEquals(1, transport.resizes)
        } finally {
            owner.pause().stop().destroy()
            frames.idleFor(Duration.ofMillis(50))
        }
    }
}
