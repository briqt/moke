package com.briqt.moke.ui

import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.graphics.Rect
import android.net.Uri
import android.os.Looper
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.view.ViewTreeObserver
import android.view.accessibility.AccessibilityNodeInfo
import android.view.inspector.WindowInspector
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.viewinterop.AndroidView
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.briqt.moke.R
import com.briqt.moke.data.Host
import com.briqt.moke.data.summary
import com.briqt.moke.MokeApplication
import com.briqt.moke.terminal.TermSession
import com.briqt.moke.terminal.TerminalAlerts
import com.briqt.moke.terminal.TerminalController
import com.briqt.moke.terminal.TmuxIntent
import com.briqt.moke.terminal.TmuxScope
import com.briqt.moke.terminal.attach.AttachmentStatus
import com.briqt.moke.terminal.attach.AttachmentUploads
import com.briqt.moke.terminal.attach.Attachments
import com.briqt.moke.ui.theme.MokeTheme
import com.briqt.moke.core.uniffi.AttachResult
import com.briqt.moke.core.uniffi.attachmentInsertion
import com.briqt.moke.core.uniffi.TerminalContext
import com.briqt.moke.terminal.KernelTerminal
import com.briqt.moke.terminal.attach.attachmentInput
import kotlinx.coroutines.withContext
import com.briqt.moke.core.uniffi.VtInput
import com.briqt.moke.terminal.KernelScreen
import com.briqt.moke.terminal.PreviewTransport
import com.briqt.moke.terminal.RecordingTerminal
import com.termux.terminal.TerminalSession
import com.termux.view.TerminalView
import com.termux.view.textselection.TextSelectionCursorController
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Real WindowManager PopupWindow & ActionMode device tests for terminal paste consent, focus handoff,
 * press-time clipboard swap cancellation, and AttachmentUploads confirm-before-upload gating.
 */
@RunWith(AndroidJUnit4::class)
class TerminalOverflowPasteMenuTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val moreLabel get() = context.getString(R.string.action_more)
    private val uploadPasteLabel get() = context.getString(R.string.attach_paste_upload)
    private val plainPasteLabel get() = context.getString(R.string.paste_text)

    private fun externalTestUri(name: String = "clip-note.png"): Uri {
        val authority = "${instrumentation.context.packageName}.clipprovider"
        val uri = Uri.parse("content://$authority/files/$name")
        assertTrue("TestExternalClipProvider must be accepted as external authority", Attachments.acceptable(context, uri))
        return uri
    }

    private fun fileClip(uri: Uri) = ClipData(
        ClipDescription("file", arrayOf("image/png")),
        ClipData.Item(uri),
    )

    // A recording transport has no remote batch. Simulate its result in the fixture only.
    private suspend fun recordedUpload(ts: TermSession, batch: AttachmentUploads.Batch, path: String) =
        withContext(Dispatchers.Main.immediate) {
            val context = (ts.session.emulator as KernelScreen).context()
            val inserted = batch.job.isActive && batch.input != null && batch.input == ts.attachmentInput() &&
                TerminalAlerts.visibleSessionId == ts.id && TerminalAlerts.appVisible && context.visible &&
                batch.background == TerminalAlerts.lastBackgroundedAtElapsedMs &&
                (ts.transport as KernelTerminal).insert(attachmentInsertion(listOf(path)), context)
            AttachResult.Uploaded("/dir", listOf(path), inserted)
        }

    @Test
    fun popupFocusHandoffUploadsDirectlyAndExternalFocusLossGatesBehindConfirmUntilConfirmed() {
        val recordedCalls = CopyOnWriteArrayList<Pair<List<Uri>, Boolean>>()
        val uploaderRuns = AtomicInteger(0)
        val externalUri = externalTestUri("clip-note.png")
        val uploadScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val previousVisibleSession = TerminalAlerts.visibleSessionId
        var recorded: Pair<TerminalSession, TerminalController>? = null

        try {
            MokeActivityFixture.open().use { window ->
                lateinit var controller: TerminalController
                lateinit var terminalView: TerminalView
                lateinit var session: TerminalSession
                lateinit var transport: RecordingTerminal
                lateinit var termSession: TermSession
                lateinit var attachmentUploads: AttachmentUploads
                lateinit var clipboard: ClipboardManager

                window.onActivity { activity ->
                    clipboard = activity.getSystemService(ClipboardManager::class.java)
                    controller = TerminalController(activity)
                    terminalView = TerminalView(activity, null).apply {
                        isFocusable = true
                        isFocusableInTouchMode = true
                        setTextSize(16)
                        setTerminalViewClient(controller)
                    }
                    controller.view = terminalView
                    // The paths are inserted only into the visible screen of the session in front.
                    transport = RecordingTerminal(activity).apply { accepts = true }
                    controller.engineId = "live-session"
                    controller.isForegroundVisible = { true }
                    TerminalAlerts.visibleSessionId = "live-session"
                    session = TerminalSession(transport, 200, controller, transport)
                    recorded = session to controller
                    terminalView.attachSession(session)
                    session.initializeEmulator(80, 24, 10, 20)

                    val host = Host()
                    termSession = TermSession(
                        id = "live-session",
                        host = host.summary(),
                        keepAliveEligible = true,
                        controller = controller,
                        session = session,
                        transport = transport,
                        jumpHost = null,
                        network = null,
                        scopeKey = TmuxScope("h", "s"),
                        tmuxIntent = TmuxIntent.None,
                        title = MutableStateFlow(""),
                        baseTitleState = MutableStateFlow(""),
                        customTitle = MutableStateFlow(null),
                        displayTitleState = MutableStateFlow(""),
                        alive = MutableStateFlow(true),
                        startedAt = 0L,
                        bindTmux = { (context.applicationContext as MokeApplication).sessions.tmux.bind(it, 0) },
                    ).also {
                        it.dataReady.value = true
                    }
                    TerminalAlerts.visibleSessionId = termSession.id
                    attachmentUploads = AttachmentUploads(activity, uploadScope) { it === termSession }.also { mgr ->
                        mgr.uploaderForTest = { ts, uris, batch ->
                            uploaderRuns.incrementAndGet()
                            val single = uris.single()
                            val described = Attachments.describe(activity, single)
                            assertEquals("clip-note.png", described.displayName)
                            val readBytes = checkNotNull(activity.contentResolver.openInputStream(single)).use { it.readBytes() }
                            assertArrayEquals(TestExternalClipProvider.PAYLOAD, readBytes)
                            recordedUpload(ts, batch, "/dir/${described.displayName}")
                        }
                    }
                    controller.canUploadAttachments = { attachmentUploads.canTake(termSession) }
                    controller.onAttachments = { uris, announced ->
                        recordedCalls += uris to announced
                        attachmentUploads.offer(termSession, uris, announced)
                    }

                    activity.setContent {
                        MokeTheme(darkTheme = true) {
                            Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.TopEnd) {
                                AndroidView(factory = { terminalView }, modifier = Modifier.fillMaxSize())
                                TerminalTopBarOverflowMenu(
                                    sessionKey = termSession.id,
                                    controller = controller,
                                    canSendPaste = true,
                                    isTelnet = false,
                                    fontSizeSp = 14f,
                                    extraKeysVisible = true,
                                    onPaste = { expectedUpload, token ->
                                        controller.pasteFromMenu(session, expectedUpload, token)
                                    },
                                )
                            }
                        }
                    }
                }

                fun setClipAndAwait(label: String, clip: ClipData) {
                    val before = window.onActivity {
                        val version = controller.clipboardVersion.value
                        clipboard.setPrimaryClip(clip)
                        version
                    }
                    await(label, detail = { "version=${controller.clipboardVersion.value}, before=$before" }) {
                        controller.clipboardVersion.value > before
                    }
                }

                fun awaitPopupFocused(label: String): View {
                    var popup: View? = null
                    await(
                        label,
                        detail = {
                            runCatching {
                                window.onActivity { activity ->
                                    val decor = activity.window.decorView
                                    val others = WindowInspector.getGlobalWindowViews()
                                        .filter { it !== decor }
                                        .joinToString {
                                            "${it.javaClass.simpleName}(shown=${it.isShown},focus=${it.hasWindowFocus()})"
                                        }
                                    "activityFocus=${activity.hasWindowFocus()}, popups=[$others]"
                                }
                            }.getOrElse { "detailError=$it" }
                        },
                    ) {
                        window.onActivity { activity ->
                            val decor = activity.window.decorView
                            val focused = WindowInspector.getGlobalWindowViews()
                                .firstOrNull { it !== decor && it.isShown && it.hasWindowFocus() }
                            if (focused != null && !activity.hasWindowFocus()) {
                                popup = focused
                                true
                            } else {
                                false
                            }
                        }
                    }
                    return checkNotNull(popup)
                }

                // 1. Plain text paste over real DropdownMenu PopupWindow.
                setClipAndAwait("plain text clip delivered", ClipData.newPlainText("cmd", "echo ok"))
                clickByDescription(moreLabel)
                clickByText(plainPasteLabel)
                await("plain text pasted") {
                    transport.pasted() == listOf("echo ok")
                }
                transport.sent.clear()

                // 2. Direct one-tap upload across real Activity -> PopupWindow focus handoff:
                // runs uploader immediately and inserts final remote path into the terminal session.
                await("activity regains focus before second open") { window.onActivity { it.hasWindowFocus() } }
                setClipAndAwait("file clip notification delivered before second open", fileClip(externalUri))
                clickByDescription(moreLabel)
                awaitNode("upload paste menu item") { it.text?.toString() == uploadPasteLabel }.recycle()
                awaitPopupFocused("upload paste popup acquires window focus from activity")
                assertFalse(
                    "Focusable DropdownMenu PopupWindow must hold window focus instead of Activity",
                    window.onActivity { it.hasWindowFocus() },
                )
                clickByText(uploadPasteLabel)
                await(
                    "direct upload finishes and inserts path into session",
                    detail = {
                        "status=${termSession.attachments.value}, calls=${recordedCalls.toList()}, " +
                            "runs=${uploaderRuns.get()}, inserted=${transport.inserted.map { it.first }}, " +
                            "clipVersion=${controller.clipboardVersion.value}"
                    },
                ) {
                    val done = termSession.attachments.value as? AttachmentStatus.Uploaded
                    done != null && done.inserted &&
                        transport.inserted.map { it.first } == listOf("/dir/clip-note.png ")
                }
                assertEquals(listOf(listOf(externalUri) to true), recordedCalls.toList())
                assertEquals(1, uploaderRuns.get())
                recordedCalls.clear()
                uploaderRuns.set(0)
                transport.inserted.clear()
                window.onActivity { termSession.attachments.value = null }

                // 3. External window focus theft (AlertDialog) while overflow PopupWindow remains open:
                // revokes upload consent, enters AttachmentStatus.Confirm(1) with ZERO upload job started,
                // and only uploads + inserts path after explicit confirm().
                await("activity regains focus before third open") { window.onActivity { it.hasWindowFocus() } }
                setClipAndAwait("file clip notification delivered before third open", fileClip(externalUri))
                clickByDescription(moreLabel)
                awaitNode("upload paste menu item before dialog") { it.text?.toString() == uploadPasteLabel }.recycle()
                val popup = awaitPopupFocused("upload paste popup acquires window focus before dialog")
                var dialog: AlertDialog? = null
                window.onActivity { activity ->
                    dialog = AlertDialog.Builder(activity).setMessage("focus-interrupt").show()
                }
                var dismissed = false
                try {
                    await(
                        "dialog active window steals focus from popup",
                        detail = {
                            runCatching {
                                window.onActivity {
                                    "popupFocus=${popup.hasWindowFocus()}, dialogFocus=${dialog?.window?.decorView?.hasWindowFocus()}"
                                }
                            }.getOrElse { "detailError=$it" }
                        },
                    ) {
                        val dialogVisible = instrumentation.uiAutomation.rootInActiveWindow?.let { root ->
                            try {
                                find(root) { it.text?.toString() == "focus-interrupt" }?.also { it.recycle() } != null
                            } finally {
                                root.recycle()
                            }
                        } ?: false
                        dialogVisible && window.onActivity {
                            !popup.hasWindowFocus() && dialog?.window?.decorView?.hasWindowFocus() == true
                        }
                    }
                    window.onActivity { dialog?.dismiss() }
                    dismissed = true
                } finally {
                    if (!dismissed) runCatching { window.onActivity { dialog?.dismiss() } }
                }
                await(
                    "popup regains focus after dialog dismiss",
                    detail = {
                        runCatching {
                            window.onActivity { activity ->
                                "activityFocus=${activity.hasWindowFocus()}, popupShown=${popup.isShown}, popupFocus=${popup.hasWindowFocus()}"
                            }
                        }.getOrElse { "detailError=$it" }
                    },
                ) {
                    window.onActivity { popup.isShown && popup.hasWindowFocus() }
                }
                awaitNode("upload paste menu item after dialog dismiss") { it.text?.toString() == uploadPasteLabel }.recycle()
                clickByText(uploadPasteLabel)
                await(
                    "downgraded upload enters AttachmentStatus.Confirm",
                    detail = {
                        "status=${termSession.attachments.value}, calls=${recordedCalls.toList()}, " +
                            "runs=${uploaderRuns.get()}, clipVersion=${controller.clipboardVersion.value}"
                    },
                ) {
                    recordedCalls.size == 1 && termSession.attachments.value == AttachmentStatus.Confirm(1)
                }
                awaitMainIdle(
                    "pre-confirm main thread drain",
                    detail = {
                        "status=${termSession.attachments.value}, calls=${recordedCalls.toList()}, " +
                            "runs=${uploaderRuns.get()}, activeBatch=${attachmentUploads.hasActiveBatch(termSession.id)}"
                    },
                )
                assertEquals(listOf(listOf(externalUri) to false), recordedCalls.toList())
                assertFalse("No upload batch may start before confirm", attachmentUploads.hasActiveBatch(termSession.id))
                assertEquals(0, uploaderRuns.get())
                assertTrue(transport.pasted().isEmpty() && transport.inserted.isEmpty())

                window.onActivity { attachmentUploads.confirm(termSession) }
                await(
                    "confirmed upload finishes and inserts path into session",
                    detail = {
                        "status=${termSession.attachments.value}, calls=${recordedCalls.toList()}, " +
                            "runs=${uploaderRuns.get()}, inserted=${transport.inserted.map { it.first }}"
                    },
                ) {
                    val done = termSession.attachments.value as? AttachmentStatus.Uploaded
                    done != null && done.inserted &&
                        transport.inserted.map { it.first } == listOf("/dir/clip-note.png ")
                }
                assertEquals(1, uploaderRuns.get())
            }
        } finally {
            TerminalAlerts.visibleSessionId = previousVisibleSession
            uploadScope.cancel()
            release(recorded)
        }
    }

    @Test
    fun popupTouchPositiveControlPastesWhilePressTimeFileToTextSwapCancelsWithoutAPaste() {
        val uploads = CopyOnWriteArrayList<Pair<List<Uri>, Boolean>>()
        val externalUri = externalTestUri("swap-note.png")
        var recorded: Pair<TerminalSession, TerminalController>? = null

        try {
            MokeActivityFixture.open().use { window ->
                lateinit var controller: TerminalController
                lateinit var terminalView: TerminalView
                lateinit var session: TerminalSession
                lateinit var transport: RecordingTerminal
                lateinit var clipboard: ClipboardManager
                lateinit var activityDecor: View

                window.onActivity { activity ->
                    activityDecor = activity.window.decorView
                    clipboard = activity.getSystemService(ClipboardManager::class.java)
                    controller = TerminalController(activity)
                    terminalView = TerminalView(activity, null).apply {
                        isFocusable = true
                        isFocusableInTouchMode = true
                        setTextSize(16)
                        setTerminalViewClient(controller)
                    }
                    controller.view = terminalView
                    controller.canUploadAttachments = { true }
                    controller.onAttachments = { uris, announced -> uploads += uris to announced }
                    transport = RecordingTerminal(activity)
                    session = TerminalSession(transport, 200, controller, transport)
                    recorded = session to controller
                    terminalView.attachSession(session)
                    session.initializeEmulator(80, 24, 10, 20)

                    activity.setContent {
                        MokeTheme(darkTheme = true) {
                            Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.TopEnd) {
                                TerminalTopBarOverflowMenu(
                                    sessionKey = "swap-session",
                                    controller = controller,
                                    canSendPaste = true,
                                    isTelnet = false,
                                    fontSizeSp = 14f,
                                    extraKeysVisible = true,
                                    onPaste = { expectedUpload, token ->
                                        controller.pasteFromMenu(session, expectedUpload, token)
                                    },
                                )
                            }
                        }
                    }
                }

                // 1. Positive touch control: dispatching ACTION_DOWN + ACTION_UP to popupDecor on unchanged plain text pastes.
                await("activity has window focus before touch control") { window.onActivity { it.hasWindowFocus() } }
                window.onActivity { clipboard.setPrimaryClip(ClipData.newPlainText("cmd", "echo popup-touch-ok")) }
                clickByDescription(moreLabel)

                val controlBounds = Rect()
                awaitNode("plain paste item before control press") { it.text?.toString() == plainPasteLabel }.also {
                    it.getBoundsInScreen(controlBounds)
                    it.recycle()
                }
                window.onActivity {
                    val popup = WindowInspector.getGlobalWindowViews().first { it !== activityDecor && it.isShown }
                    val loc = IntArray(2)
                    popup.getLocationOnScreen(loc)
                    val x = (controlBounds.centerX() - loc[0]).toFloat()
                    val y = (controlBounds.centerY() - loc[1]).toFloat()
                    val t0 = SystemClock.uptimeMillis()
                    MotionEvent.obtain(t0, t0, MotionEvent.ACTION_DOWN, x, y, 0).also { ev ->
                        assertTrue(popup.dispatchTouchEvent(ev))
                        ev.recycle()
                    }
                    MotionEvent.obtain(t0, t0 + 25L, MotionEvent.ACTION_UP, x, y, 0).also { ev ->
                        assertTrue(popup.dispatchTouchEvent(ev))
                        ev.recycle()
                    }
                }
                await("positive popup touch pasted") {
                    transport.pasted() == listOf("echo popup-touch-ok")
                }
                transport.sent.clear()

                // 2. Press ACTION_DOWN on "Upload and paste" -> swap clipboard to plain text -> await live recomposition
                // to "Paste" -> ACTION_UP cancels click with no paste and zero uploads started.
                await("activity regains window focus") { window.onActivity { it.hasWindowFocus() } }
                window.onActivity { clipboard.setPrimaryClip(fileClip(externalUri)) }
                clickByDescription(moreLabel)

                val bounds = Rect()
                awaitNode("upload paste item before press") { it.text?.toString() == uploadPasteLabel }.also {
                    it.getBoundsInScreen(bounds)
                    it.recycle()
                }

                lateinit var popupDecor: View
                var localX = 0f
                var localY = 0f
                val downTime = SystemClock.uptimeMillis()
                window.onActivity {
                    popupDecor = WindowInspector.getGlobalWindowViews().first { it !== activityDecor && it.isShown }
                    val loc = IntArray(2)
                    popupDecor.getLocationOnScreen(loc)
                    localX = (bounds.centerX() - loc[0]).toFloat()
                    localY = (bounds.centerY() - loc[1]).toFloat()
                    MotionEvent.obtain(downTime, downTime, MotionEvent.ACTION_DOWN, localX, localY, 0).also { ev ->
                        assertTrue(popupDecor.dispatchTouchEvent(ev))
                        ev.recycle()
                    }
                }

                window.onActivity {
                    clipboard.setPrimaryClip(ClipData.newPlainText("osc52", "echo injected\n"))
                }
                awaitNode("menu item recomposed to plain Paste while pressed") {
                    it.text?.toString() == plainPasteLabel
                }.recycle()

                window.onActivity {
                    val upTime = SystemClock.uptimeMillis()
                    MotionEvent.obtain(downTime, upTime, MotionEvent.ACTION_UP, localX, localY, 0).also { ev ->
                        assertTrue(popupDecor.dispatchTouchEvent(ev))
                        ev.recycle()
                    }
                }
                awaitMainIdle("post-cancel main thread drain")
                assertTrue(transport.pasted().isEmpty())
                assertTrue(uploads.isEmpty())
            }
        } finally {
            release(recorded)
        }
    }

    @Test
    fun nativeActionModeDetachesFocusListenersAndRevokesConsentIntoConfirmOnFocusLoss() {
        val pastes = CopyOnWriteArrayList<String>()
        val inserted = CopyOnWriteArrayList<String>()
        var preview: TerminalSession? = null
        var previewController: TerminalController? = null
        val recordedCalls = CopyOnWriteArrayList<Pair<List<Uri>, Boolean>>()
        val uploaderRuns = AtomicInteger(0)
        val externalUri = externalTestUri("actionmode-note.png")
        val uploadScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val previousVisibleSession = TerminalAlerts.visibleSessionId

        try {
            MokeActivityFixture.open().use { window ->
                lateinit var controller: TerminalController
                lateinit var terminalView: TerminalView
                lateinit var session: TerminalSession
                lateinit var termSession: TermSession
                lateinit var attachmentUploads: AttachmentUploads
                lateinit var clipboard: ClipboardManager

                window.onActivity { activity ->
                    clipboard = activity.getSystemService(ClipboardManager::class.java)
                    controller = TerminalController(activity)
                    terminalView = TerminalView(activity, null).apply {
                        isFocusable = true
                        isFocusableInTouchMode = true
                        setTextSize(28)
                        setTerminalViewClient(controller)
                    }
                    controller.view = terminalView
                    // The kernel draws the sample and holds the selection; pastes and insertions are only recorded.
                    val transport = object : PreviewTransport(activity, "plainword   \r\n".toByteArray()) {
                        override fun send(input: VtInput, count: Int, token: ULong?, mode: Long) {
                            if (input is VtInput.Paste) pastes += input.text else super.send(input, count, token, mode)
                        }
                        override suspend fun insert(text: String, expected: TerminalContext?): Boolean {
                            inserted += text
                            return true
                        }
                    }
                    controller.engineId = "am-session"
                    controller.isForegroundVisible = { true }
                    TerminalAlerts.visibleSessionId = "am-session"
                    session = TerminalSession(transport, 200, controller, transport)
                    preview = session
                    previewController = controller
                    terminalView.attachSession(session)
                    val host = Host()
                    termSession = TermSession(
                        id = "am-session",
                        host = host.summary(),
                        keepAliveEligible = true,
                        controller = controller,
                        session = session,
                        transport = transport,
                        jumpHost = null,
                        network = null,
                        scopeKey = TmuxScope("h", "s"),
                        tmuxIntent = TmuxIntent.None,
                        title = MutableStateFlow(""),
                        baseTitleState = MutableStateFlow(""),
                        customTitle = MutableStateFlow(null),
                        displayTitleState = MutableStateFlow(""),
                        alive = MutableStateFlow(true),
                        startedAt = 0L,
                        bindTmux = { (context.applicationContext as MokeApplication).sessions.tmux.bind(it, 0) },
                    ).also {
                        it.dataReady.value = true
                    }
                    TerminalAlerts.visibleSessionId = termSession.id
                    attachmentUploads = AttachmentUploads(activity, uploadScope) { it === termSession }.also { mgr ->
                        mgr.uploaderForTest = { ts, uris, batch ->
                            uploaderRuns.incrementAndGet()
                            val single = uris.single()
                            val described = Attachments.describe(activity, single)
                            recordedUpload(ts, batch, "/dir/${described.displayName}")
                        }
                    }
                    controller.canUploadAttachments = { attachmentUploads.canTake(termSession) }
                    controller.onAttachments = { uris, announced ->
                        recordedCalls += uris to announced
                        attachmentUploads.offer(termSession, uris, announced)
                    }
                    activity.setContentView(terminalView)
                }

                await("terminalView laid out and focused") {
                    window.onActivity {
                        terminalView.width > 0 && terminalView.height > 0 &&
                            session.emulator != null && it.hasWindowFocus()
                    }
                }
                await("sample drawn") {
                    window.onActivity { (session.emulator as KernelScreen).visibleText(0).lines().firstOrNull() == "plainword" }
                }

                fun cursorController(): TextSelectionCursorController =
                    TerminalView::class.java.getDeclaredMethod("getTextSelectionCursorController")
                        .apply { isAccessible = true }
                        .invoke(terminalView) as TextSelectionCursorController

                /**
                 * The window focus listeners on the view's tree, or null where the platform hides that list from
                 * apps. Focus loss revoking consent is checked by behavior below either way.
                 */
                fun windowFocusListenerCount(view: View): Int? = try {
                    val field = ViewTreeObserver::class.java.getDeclaredField("mOnWindowFocusListeners").apply {
                        isAccessible = true
                    }
                    (field.get(view.viewTreeObserver) as? Collection<*>)?.size ?: 0
                } catch (_: ReflectiveOperationException) {
                    null
                }

                fun startSelectionOnWord() {
                    window.onActivity {
                        assertTrue("terminalView must accept focus for ActionMode", terminalView.requestFocus())
                        val now = SystemClock.uptimeMillis()
                        MotionEvent.obtain(now, now, MotionEvent.ACTION_DOWN, 12f, 12f, 0).also { ev ->
                            assertTrue(controller.onLongPress(ev))
                            ev.recycle()
                        }
                    }
                    await("ActionMode active") {
                        window.onActivity { cursorController().actionMode != null }
                    }
                }

                // Cycle 1: Repeated open/dismiss cycles register +1 listener while open and restore baseline on dismiss.
                window.onActivity { clipboard.setPrimaryClip(fileClip(externalUri)) }
                val baselineListeners = window.onActivity { windowFocusListenerCount(terminalView) }
                repeat(3) {
                    startSelectionOnWord()
                    window.onActivity {
                        baselineListeners?.let { assertEquals(it + 1, windowFocusListenerCount(terminalView)) }
                        val am = checkNotNull(cursorController().actionMode)
                        assertNotNull(am.menu.findItem(TerminalController.ITEM_PASTE_UPLOAD))
                        terminalView.dismissTextSelectionMode()
                    }
                    await("selection dismissed") { window.onActivity { !terminalView.isSelectingText } }
                    baselineListeners?.let { assertEquals(it, window.onActivity { windowFocusListenerCount(terminalView) }) }
                }

                // Cycle 2 (MF-R2-5 + SF-R2-3): Real AlertDialog focus theft while ActionMode is open revokes upload
                // consent while keeping ITEM_PASTE_UPLOAD; clicking it enters Confirm(1) without starting upload,
                // and confirming completes upload + path insertion.
                await("activity focused before Cycle 2") { window.onActivity { it.hasWindowFocus() } }
                window.onActivity { clipboard.setPrimaryClip(fileClip(externalUri)) }
                startSelectionOnWord()
                var dialog: AlertDialog? = null
                window.onActivity { activity ->
                    dialog = AlertDialog.Builder(activity).setMessage("am-focus-interrupt").show()
                }
                await("am dialog active") {
                    val root = instrumentation.uiAutomation.rootInActiveWindow
                    if (root == null) false else try {
                        find(root) { it.text?.toString() == "am-focus-interrupt" }?.also { it.recycle() } != null
                    } finally {
                        root.recycle()
                    }
                }
                window.onActivity { dialog?.dismiss() }
                await("activity regains focus after am dialog") { window.onActivity { it.hasWindowFocus() } }
                window.onActivity {
                    val am = checkNotNull(cursorController().actionMode)
                    am.invalidate()
                    assertNull(am.menu.findItem(TerminalController.ITEM_PASTE_PLAIN))
                    val uploadItem = checkNotNull(am.menu.findItem(TerminalController.ITEM_PASTE_UPLOAD))
                    assertTrue(am.menu.performIdentifierAction(uploadItem.itemId, 0))
                }
                await("downgraded ActionMode paste enters Confirm(1)") {
                    recordedCalls.size == 1 && termSession.attachments.value == AttachmentStatus.Confirm(1)
                }
                awaitMainIdle(
                    "pre-confirm ActionMode main thread drain",
                    detail = {
                        "status=${termSession.attachments.value}, calls=${recordedCalls.toList()}, " +
                            "runs=${uploaderRuns.get()}, activeBatch=${attachmentUploads.hasActiveBatch(termSession.id)}"
                    },
                )
                assertEquals(listOf(listOf(externalUri) to false), recordedCalls.toList())
                assertFalse(attachmentUploads.hasActiveBatch(termSession.id))
                assertEquals(0, uploaderRuns.get())
                assertTrue(pastes.isEmpty() && inserted.isEmpty())
                await("ActionMode dismissed after click") { window.onActivity { !terminalView.isSelectingText } }
                baselineListeners?.let { assertEquals(it, window.onActivity { windowFocusListenerCount(terminalView) }) }

                window.onActivity { attachmentUploads.confirm(termSession) }
                await("confirmed ActionMode upload inserts path") {
                    val done = termSession.attachments.value as? AttachmentStatus.Uploaded
                    done != null && done.inserted &&
                        inserted.toList() == listOf("/dir/actionmode-note.png ")
                }
                assertEquals(1, uploaderRuns.get())
            }
        } finally {
            TerminalAlerts.visibleSessionId = previousVisibleSession
            uploadScope.cancel()
            instrumentation.runOnMainSync {
                preview?.dispose()
                previewController?.view = null
            }
            awaitKernelIdle()
        }
    }

    /** Disposing a measured session unregisters its screen from visibility changes. */
    private fun release(recorded: Pair<TerminalSession, TerminalController>?) {
        instrumentation.runOnMainSync {
            recorded?.first?.dispose()
            recorded?.second?.view = null
        }
    }

    private fun clickByDescription(desc: String) {
        val label = awaitNode("desc=$desc") { it.contentDescription?.toString() == desc }
        val button = clickTarget(label)
        try {
            assertTrue(button.isEnabled)
            assertTrue(button.performAction(AccessibilityNodeInfo.ACTION_CLICK))
        } finally {
            button.recycle()
            label.recycle()
        }
    }

    private fun clickByText(text: String) {
        val label = awaitNode("text=$text") { it.text?.toString() == text }
        val button = clickTarget(label)
        try {
            assertTrue(button.isEnabled)
            assertTrue(button.performAction(AccessibilityNodeInfo.ACTION_CLICK))
        } finally {
            button.recycle()
            label.recycle()
        }
    }

    private fun clickTarget(node: AccessibilityNodeInfo): AccessibilityNodeInfo {
        var current = AccessibilityNodeInfo.obtain(node)
        while (!current.isClickable) {
            val parent = current.parent ?: error("Node has no clickable ancestor: ${node.text ?: node.contentDescription}")
            current.recycle()
            current = parent
        }
        return current
    }

    private fun awaitNode(label: String, predicate: (AccessibilityNodeInfo) -> Boolean): AccessibilityNodeInfo {
        var found: AccessibilityNodeInfo? = null
        await(label) {
            val root = instrumentation.uiAutomation.rootInActiveWindow ?: return@await false
            try {
                found = find(root, predicate)
            } finally {
                root.recycle()
            }
            found != null
        }
        return checkNotNull(found)
    }

    private fun find(node: AccessibilityNodeInfo, predicate: (AccessibilityNodeInfo) -> Boolean): AccessibilityNodeInfo? {
        if (predicate(node)) return AccessibilityNodeInfo.obtain(node)
        repeat(node.childCount) { index ->
            val child = node.getChild(index) ?: return@repeat
            try {
                find(child, predicate)?.let { return it }
            } finally {
                child.recycle()
            }
        }
        return null
    }

    private fun await(label: String, detail: () -> String? = { null }, predicate: () -> Boolean) {
        MokeActivityFixture.await(label = label, detail = detail, predicate = predicate)
    }

    /** Waits for the main thread message queue to drain once within [timeoutMillis]. */
    private fun awaitMainIdle(
        label: String,
        timeoutMillis: Long = 10_000L,
        detail: () -> String? = { null },
    ) {
        check(Looper.myLooper() != Looper.getMainLooper()) { "awaitMainIdle must run on the test thread" }
        val idle = CountDownLatch(1)
        val deadlineNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMillis)
        instrumentation.waitForIdle { idle.countDown() }
        while (true) {
            if (idle.count == 0L) return
            val remainingNanos = deadlineNanos - System.nanoTime()
            if (remainingNanos <= 0L) {
                val extra = detail()?.takeIf { it.isNotBlank() }?.let { " ($it)" }.orEmpty()
                throw AssertionError("Timed out waiting for main thread idle: $label$extra")
            }
            try {
                if (idle.await(remainingNanos, TimeUnit.NANOSECONDS)) return
            } catch (error: InterruptedException) {
                Thread.currentThread().interrupt()
                throw AssertionError("Interrupted while waiting for main thread idle: $label", error)
            }
        }
    }

    /** The fixture closed its activity and the preview session; the kernel host reclaims it. */
    private fun awaitKernelIdle() {
        val host = (context.applicationContext as MokeApplication).kernelHost
        await("kernel host idle") { host.idle }
    }
}
