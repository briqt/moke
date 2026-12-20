package com.briqt.moke.terminal

import android.app.Activity
import android.app.Application
import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.pm.ProviderInfo
import android.net.Uri
import android.os.Looper
import android.view.View
import android.widget.FrameLayout
import androidx.activity.ComponentActivity
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.node.RootForTest
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import com.briqt.moke.ui.TerminalTopBarOverflowMenu
import com.briqt.moke.ui.theme.MokeTheme
import com.termux.terminal.TerminalSession
import com.termux.view.TerminalView
import java.time.Duration
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import org.junit.Assert.*
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Paste consent from menus: what reaches the terminal is the paste intent it records. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class PasteConsentTest {
    private lateinit var view: TerminalView
    private lateinit var controller: TerminalController
    private lateinit var terminal: RecordingTerminal
    private lateinit var session: TerminalSession
    private val main = shadowOf(Looper.getMainLooper())

    @Before fun setup() {
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        controller = TerminalController(activity)
        view = TerminalView(activity, null)
        controller.view = view
        view.setTerminalViewClient(controller)
        view.setTextSize(16)
        view.isFocusableInTouchMode = true
        activity.setContentView(view, FrameLayout.LayoutParams(600, 400))
        view.layout(0, 0, 600, 400)
        terminal = RecordingTerminal(activity)
        session = TerminalSession(terminal, 2000, controller, terminal)
        view.attachSession(session)
        main.idle()
    }

    /** The measured screen registered for visibility; disposing it unregisters it. */
    @After fun dispose() {
        session.dispose()
        controller.view = null
    }

    private fun registerExternalGalleryProvider(): Pair<Uri, Uri> {
        val pm = shadowOf(view.context.applicationContext.packageManager)
        pm.addOrUpdateProvider(ProviderInfo().apply {
            authority = "com.example.gallery.provider"
            packageName = "com.example.gallery"
            name = "com.example.gallery.Provider"
        })
        return Uri.parse("content://com.example.gallery.provider/images/a.png") to
            Uri.parse("content://com.example.gallery.provider/images/b.png")
    }

    private fun imageClip(vararg uris: Uri): ClipData =
        ClipData(ClipDescription("photo", arrayOf("image/png")), ClipData.Item(uris.first())).also { c ->
            uris.drop(1).forEach { c.addItem(ClipData.Item(it)) }
        }

    @Test fun oneClipboardWriteAdvancesConsentOnceAcrossContexts() {
        // Distinct service handles observe the same clipboard. A second
        // callback could otherwise invalidate a menu opened after the first.
        val context = view.context.createConfigurationContext(android.content.res.Configuration())
        val source = context.getSystemService(ClipboardManager::class.java)
        assertNotSame(context.applicationContext.getSystemService(ClipboardManager::class.java), source)
        val owner = TerminalController(context).apply { canUploadAttachments = { true } }
        val clip = imageClip(registerExternalGalleryProvider().first)
        val before = owner.clipboardVersion.value
        source.setPrimaryClip(clip)
        assertEquals(before + 1, owner.clipboardVersion.value)

        val menu = owner.createBoundPasteSession(bound = true, awaitPopupFocus = true)
        menu.onHostFocusChanged(false)
        menu.onPopupFocusChanged(true)
        assertNotNull(menu.activeToken(popupFocused = true))
        // A real second write, even of identical data, must revoke consent.
        source.setPrimaryClip(clip)
        assertEquals(before + 2, owner.clipboardVersion.value)
        assertNull(menu.activeToken(popupFocused = true))
    }

    @Test fun uploadPasteConsentBindsToExactClipboardGenerationAndOverflowFocusHandoff() {
        val (imageA, imageB) = registerExternalGalleryProvider()
        val uploads = mutableListOf<Pair<List<Uri>, Boolean>>()
        controller.canUploadAttachments = { true }
        controller.onAttachments = { uris, announced -> uploads += uris to announced }
        val cm = view.context.getSystemService(ClipboardManager::class.java)

        // 1. Direct generation-bound token checks across unchanged, same-MIME, multi-file, text->file, and file->text swaps.
        cm.setPrimaryClip(imageClip(imageA))
        val consentA = controller.selectionPasteState()
        assertTrue(consentA.canPaste && consentA.announcesUpload)
        assertNotNull(consentA.token)
        controller.pasteFromMenu(view.currentSession, expectedUpload = true, token = consentA.token)
        assertEquals(listOf(listOf(imageA) to true), uploads)
        uploads.clear()

        cm.setPrimaryClip(imageClip(imageA))
        val beforeSameMimeSwap = controller.selectionPasteState()
        cm.setPrimaryClip(imageClip(imageB))
        controller.pasteFromMenu(view.currentSession, expectedUpload = true, token = beforeSameMimeSwap.token)
        assertEquals(listOf(listOf(imageB) to false), uploads)
        uploads.clear()

        cm.setPrimaryClip(imageClip(imageA))
        val beforeMultiSwap = controller.selectionPasteState()
        cm.setPrimaryClip(imageClip(imageA, imageB))
        controller.pasteFromMenu(view.currentSession, expectedUpload = true, token = beforeMultiSwap.token)
        assertEquals(listOf(listOf(imageA, imageB) to false), uploads)
        uploads.clear()

        cm.setPrimaryClip(ClipData.newPlainText("note", "echo ok"))
        val beforeTextToFileSwap = controller.selectionPasteState()
        assertFalse(beforeTextToFileSwap.announcesUpload)
        assertNull(beforeTextToFileSwap.token)
        cm.setPrimaryClip(imageClip(imageB))
        controller.pasteFromMenu(view.currentSession, expectedUpload = false, token = beforeTextToFileSwap.token)
        assertEquals(listOf(listOf(imageB) to false), uploads)
        uploads.clear()

        cm.setPrimaryClip(imageClip(imageA))
        val beforeFileToTextSwap = controller.selectionPasteState()
        terminal.sent.clear()
        cm.setPrimaryClip(ClipData.newPlainText("osc52", "rm -rf /\n"))
        controller.pasteFromMenu(view.currentSession, expectedUpload = true, token = beforeFileToTextSwap.token)
        assertTrue(terminal.pasted().isEmpty())
        assertTrue(uploads.isEmpty())

        // 2. Real TerminalTopBarOverflowMenu focus handoff, pre-popup host focus bounce,
        // external popup focus loss, unfocused open, same-MIME swap, lifecycle pause, and disabled states.
        val compController = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        val compActivity = compController.get()
        val frameClock = androidx.compose.runtime.BroadcastFrameClock()
        val recomposerScope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Main.immediate + frameClock)
        val recomposer = androidx.compose.runtime.Recomposer(recomposerScope.coroutineContext)
        recomposerScope.launch { recomposer.runRecomposeAndApplyChanges() }
        var frameNanos = 1_000_000L
        try {
            var sessionKey by mutableStateOf("s1")
            var canSendPaste by mutableStateOf(true)
            val composeView = ComposeView(compActivity).apply {
                setParentCompositionContext(recomposer)
                setContent {
                    MokeTheme(darkTheme = true) {
                        TerminalTopBarOverflowMenu(
                            sessionKey = sessionKey,
                            controller = controller,
                            canSendPaste = canSendPaste,
                            isTelnet = false,
                            fontSizeSp = 14f,
                            extraKeysVisible = true,
                            onPaste = { expectedUpload, token ->
                                if (canSendPaste) {
                                    controller.pasteFromMenu(view.currentSession, expectedUpload, token)
                                }
                            },
                        )
                    }
                }
            }
            compActivity.setContentView(composeView, FrameLayout.LayoutParams(800, 500))
            compController.windowFocusChanged(true)
            assertTrue(composeView.hasWindowFocus())

            fun collectRoots(v: View, out: MutableList<RootForTest>) {
                if (v is RootForTest) out += v
                if (v is android.view.ViewGroup) {
                    for (i in 0 until v.childCount) collectRoots(v.getChildAt(i), out)
                }
            }
            fun searchTag(node: SemanticsNode, target: String): SemanticsNode? {
                if (node.config.getOrNull(SemanticsProperties.TestTag) == target) return node
                for (child in node.children) searchTag(child, target)?.let { return it }
                return null
            }
            fun findPopupDecor(): View =
                android.view.inspector.WindowInspector.getGlobalWindowViews().first { candidate ->
                    if (candidate === compActivity.window.decorView || candidate === view.rootView) return@first false
                    val roots = mutableListOf<RootForTest>()
                    collectRoots(candidate, roots)
                    roots.any { searchTag(it.semanticsOwner.unmergedRootSemanticsNode, "menu_paste") != null }
                }
            fun setPopupWindowFocus(focused: Boolean) {
                val popup = findPopupDecor()
                val viewRoot = checkNotNull(popup.parent)
                val wf = viewRoot.javaClass.methods.first { it.name == "windowFocusChanged" }
                when (wf.parameterCount) {
                    1 -> wf.invoke(viewRoot, focused)
                    2 -> wf.invoke(viewRoot, focused, true)
                    else -> error("Unexpected windowFocusChanged signature: $wf")
                }
                main.idleFor(Duration.ofMillis(16))
                assertEquals(focused, popup.hasWindowFocus())
            }
            fun measureCompose() {
                repeat(3) {
                    androidx.compose.runtime.snapshots.Snapshot.sendApplyNotifications()
                    frameNanos += 16_000_000L
                    frameClock.sendFrame(frameNanos)
                    main.idleFor(Duration.ofMillis(16))
                }
                composeView.measure(
                    View.MeasureSpec.makeMeasureSpec(800, View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(500, View.MeasureSpec.EXACTLY),
                )
                composeView.layout(0, 0, 800, 500)
                for (popup in android.view.inspector.WindowInspector.getGlobalWindowViews()) {
                    if (popup !== compActivity.window.decorView && popup !== view.rootView) {
                        popup.measure(
                            View.MeasureSpec.makeMeasureSpec(800, View.MeasureSpec.AT_MOST),
                            View.MeasureSpec.makeMeasureSpec(500, View.MeasureSpec.AT_MOST),
                        )
                        popup.layout(0, 0, popup.measuredWidth.coerceAtLeast(1), popup.measuredHeight.coerceAtLeast(1))
                    }
                }
                repeat(3) {
                    androidx.compose.runtime.snapshots.Snapshot.sendApplyNotifications()
                    frameNanos += 16_000_000L
                    frameClock.sendFrame(frameNanos)
                    main.idleFor(Duration.ofMillis(16))
                }
            }
            fun findTagAcrossRoots(target: String): SemanticsNode? {
                val roots = mutableListOf<RootForTest>()
                collectRoots(composeView, roots)
                for (popup in android.view.inspector.WindowInspector.getGlobalWindowViews()) {
                    if (popup !== view.rootView) collectRoots(popup, roots)
                }
                for (r in roots) searchTag(r.semanticsOwner.unmergedRootSemanticsNode, target)?.let { return it }
                return null
            }
            measureCompose()

            // Empty clipboard disables menu_paste.
            cm.clearPrimaryClip()
            assertTrue(checkNotNull(findTagAcrossRoots("top_bar_overflow")).config[SemanticsActions.OnClick].action!!.invoke())
            measureCompose()
            assertNotNull(checkNotNull(findTagAcrossRoots("menu_paste")).config.getOrNull(SemanticsProperties.Disabled))

            // Plain text clip pastes normally.
            sessionKey = "s_text"
            terminal.sent.clear()
            cm.setPrimaryClip(ClipData.newPlainText("cmd", "echo menu"))
            measureCompose()
            assertTrue(checkNotNull(findTagAcrossRoots("top_bar_overflow")).config[SemanticsActions.OnClick].action!!.invoke())
            measureCompose()
            assertTrue(checkNotNull(findTagAcrossRoots("menu_paste")).config[SemanticsActions.OnClick].action!!.invoke())
            measureCompose()
            assertEquals(listOf("echo menu"), terminal.pasted())
            terminal.sent.clear()

            // Focused file clip with Activity (true -> false) -> Popup (false -> true) handoff grants consent.
            sessionKey = "s2"
            compController.windowFocusChanged(true)
            cm.setPrimaryClip(imageClip(imageA))
            measureCompose()
            assertTrue(checkNotNull(findTagAcrossRoots("top_bar_overflow")).config[SemanticsActions.OnClick].action!!.invoke())
            measureCompose()
            compController.windowFocusChanged(false)
            setPopupWindowFocus(true)
            measureCompose()
            assertTrue(checkNotNull(findTagAcrossRoots("menu_paste")).config[SemanticsActions.OnClick].action!!.invoke())
            measureCompose()
            compController.windowFocusChanged(true)
            assertEquals(listOf(listOf(imageA) to true), uploads)
            uploads.clear()

            // Pre-registered host focus listener catches host false -> true bounce BEFORE Popup composes!
            cm.setPrimaryClip(imageClip(imageA))
            assertTrue(checkNotNull(findTagAcrossRoots("top_bar_overflow")).config[SemanticsActions.OnClick].action!!.invoke())
            // Note: BEFORE measureCompose() composes the Popup content, host loses and regains focus:
            compController.windowFocusChanged(false)
            compController.windowFocusChanged(true)
            measureCompose()
            compController.windowFocusChanged(false)
            setPopupWindowFocus(true)
            measureCompose()
            assertTrue(checkNotNull(findTagAcrossRoots("menu_paste")).config[SemanticsActions.OnClick].action!!.invoke())
            measureCompose()
            compController.windowFocusChanged(true)
            assertEquals(listOf(listOf(imageA) to false), uploads)
            uploads.clear()

            // External popup focus loss (true -> false -> true) permanently revokes upload consent.
            cm.setPrimaryClip(imageClip(imageA))
            assertTrue(checkNotNull(findTagAcrossRoots("top_bar_overflow")).config[SemanticsActions.OnClick].action!!.invoke())
            measureCompose()
            compController.windowFocusChanged(false)
            setPopupWindowFocus(true)
            setPopupWindowFocus(false)
            setPopupWindowFocus(true)
            measureCompose()
            assertTrue(checkNotNull(findTagAcrossRoots("menu_paste")).config[SemanticsActions.OnClick].action!!.invoke())
            measureCompose()
            compController.windowFocusChanged(true)
            assertEquals(listOf(listOf(imageA) to false), uploads)
            uploads.clear()

            // Unfocused host open never mints upload consent when popup later focuses.
            compController.windowFocusChanged(false)
            cm.setPrimaryClip(imageClip(imageA))
            assertTrue(checkNotNull(findTagAcrossRoots("top_bar_overflow")).config[SemanticsActions.OnClick].action!!.invoke())
            measureCompose()
            setPopupWindowFocus(true)
            measureCompose()
            assertTrue(checkNotNull(findTagAcrossRoots("menu_paste")).config[SemanticsActions.OnClick].action!!.invoke())
            measureCompose()
            compController.windowFocusChanged(true)
            assertEquals(listOf(listOf(imageA) to false), uploads)
            uploads.clear()

            // Same-MIME swap while open downgrades consent; file -> text swap without recomposing aborts completely.
            cm.setPrimaryClip(imageClip(imageA))
            assertTrue(checkNotNull(findTagAcrossRoots("top_bar_overflow")).config[SemanticsActions.OnClick].action!!.invoke())
            measureCompose()
            compController.windowFocusChanged(false)
            setPopupWindowFocus(true)
            cm.setPrimaryClip(imageClip(imageB))
            measureCompose()
            assertTrue(checkNotNull(findTagAcrossRoots("menu_paste")).config[SemanticsActions.OnClick].action!!.invoke())
            measureCompose()
            compController.windowFocusChanged(true)
            assertEquals(listOf(listOf(imageB) to false), uploads)
            uploads.clear()

            terminal.sent.clear()
            cm.setPrimaryClip(imageClip(imageA))
            assertTrue(checkNotNull(findTagAcrossRoots("top_bar_overflow")).config[SemanticsActions.OnClick].action!!.invoke())
            measureCompose()
            compController.windowFocusChanged(false)
            setPopupWindowFocus(true)
            measureCompose()
            val staleUploadNode = checkNotNull(findTagAcrossRoots("menu_paste"))
            cm.setPrimaryClip(ClipData.newPlainText("osc52", "rm -rf /\n"))
            assertTrue(staleUploadNode.config[SemanticsActions.OnClick].action!!.invoke())
            measureCompose()
            compController.windowFocusChanged(true)
            assertTrue(terminal.pasted().isEmpty())
            assertTrue(uploads.isEmpty())

            // Lifecycle pause revokes consent; canSendPaste = false disables menu_paste.
            cm.setPrimaryClip(imageClip(imageA))
            assertTrue(checkNotNull(findTagAcrossRoots("top_bar_overflow")).config[SemanticsActions.OnClick].action!!.invoke())
            measureCompose()
            compController.pause()
            compController.resume()
            measureCompose()
            assertTrue(checkNotNull(findTagAcrossRoots("menu_paste")).config[SemanticsActions.OnClick].action!!.invoke())
            measureCompose()
            assertEquals(listOf(listOf(imageA) to false), uploads)
            uploads.clear()

            canSendPaste = false
            measureCompose()
            assertTrue(checkNotNull(findTagAcrossRoots("top_bar_overflow")).config[SemanticsActions.OnClick].action!!.invoke())
            measureCompose()
            assertNotNull(checkNotNull(findTagAcrossRoots("menu_paste")).config.getOrNull(SemanticsProperties.Disabled))
            sessionKey = "closed"
            measureCompose()
        } finally {
            recomposer.cancel()
            recomposerScope.cancel()
            compController.pause().stop().destroy()
            main.idleFor(java.time.Duration.ofMillis(50))
        }
    }

    @Test fun boundPasteSessionFocusHandoffAndRevocationStateMachine() {
        val (imageA, _) = registerExternalGalleryProvider()
        val uploads = mutableListOf<Pair<List<Uri>, Boolean>>()
        controller.canUploadAttachments = { true }
        controller.onAttachments = { uris, announced -> uploads += uris to announced }
        val cm = view.context.getSystemService(ClipboardManager::class.java)

        // BoundPasteSession state machine checks with explicit popupFocused argument.
        cm.setPrimaryClip(imageClip(imageA))
        val prePopupDirect = controller.createBoundPasteSession(bound = true, initiallyFocused = true, awaitPopupFocus = true)
        assertNull(prePopupDirect.activeToken(popupFocused = false))
        assertNull(prePopupDirect.activeToken(popupFocused = true))

        val prePopupFocused = controller.createBoundPasteSession(bound = true, initiallyFocused = true, awaitPopupFocus = true)
        assertNotNull(prePopupFocused.activeToken(popupFocused = true))

        val prePopupUnfocused = controller.createBoundPasteSession(bound = true, initiallyFocused = false, awaitPopupFocus = true)
        assertNull(prePopupUnfocused.activeToken(popupFocused = false))
        assertNull(prePopupUnfocused.activeToken(popupFocused = true))

        val prePopupHostBounce = controller.createBoundPasteSession(bound = true, initiallyFocused = true, awaitPopupFocus = true)
        prePopupHostBounce.onHostFocusChanged(false)
        prePopupHostBounce.onHostFocusChanged(true)
        prePopupHostBounce.onPopupFocusChanged(true)
        assertNull(prePopupHostBounce.activeToken(popupFocused = true))

        val unfocusedSession = controller.createBoundPasteSession(bound = true, initiallyFocused = false)
        val afterFocusState = unfocusedSession.currentState(windowFocused = true, clipVersion = controller.clipboardVersion.value)
        assertTrue(afterFocusState.announcesUpload)
        assertNull(afterFocusState.token)
        controller.pasteFromMenu(view.currentSession, expectedUpload = true, token = afterFocusState.token)
        assertEquals(listOf(listOf(imageA) to false), uploads)
        uploads.clear()

        cm.setPrimaryClip(imageClip(imageA))
        val bounceSession = controller.createBoundPasteSession(bound = true, initiallyFocused = true)
        assertNotNull(bounceSession.activeToken(popupFocused = true))
        bounceSession.revoke()
        assertNull(bounceSession.activeToken(popupFocused = true))
        val afterBounceState = bounceSession.currentState(windowFocused = true, clipVersion = controller.clipboardVersion.value)
        assertTrue(afterBounceState.announcesUpload)
        assertNull(afterBounceState.token)
        controller.pasteFromMenu(view.currentSession, expectedUpload = true, token = bounceSession.activeToken(popupFocused = true))
        assertEquals(listOf(listOf(imageA) to false), uploads)
    }
}
