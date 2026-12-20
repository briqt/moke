package com.briqt.moke.terminal

import android.app.Activity
import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.pm.ProviderInfo
import android.graphics.Bitmap
import android.graphics.Canvas
import android.net.Uri
import android.os.Looper
import android.os.SystemClock
import android.view.InputDevice
import android.view.MotionEvent
import android.widget.FrameLayout
import com.briqt.moke.MokeApplication
import com.briqt.moke.core.uniffi.VtInput
import com.briqt.moke.ui.finishTerminalApplication
import com.termux.terminal.TerminalSession
import com.termux.view.TerminalView
import com.termux.view.textselection.TextSelectionCursorController
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** The native toolbar of a selection the engine holds, on a drawn sample, refuses upload callbacks gone stale. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = MokeApplication::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class HeldPasteMenuTest {
    @After fun finishApplication() = finishTerminalApplication()

    private suspend fun until(label: String, condition: () -> Boolean) {
        val limit = System.nanoTime() + 20_000_000_000L
        while (!condition()) {
            check(System.nanoTime() < limit) { label }
            shadowOf(Looper.getMainLooper()).idle()
            yield()
        }
    }

    @Test(timeout = 60_000)
    fun nativeActionModeRejectsSwappedAndStaleUploadCallbacks(): Unit = runBlocking {
        val window = Robolectric.buildActivity(Activity::class.java).setup()
        val activity = window.get()
        val app = activity.application as MokeApplication
        shadowOf(app.packageManager).addOrUpdateProvider(ProviderInfo().apply {
            authority = "com.example.gallery.provider"
            packageName = "com.example.gallery"
            name = "com.example.gallery.Provider"
        })
        val image = Uri.parse("content://com.example.gallery.provider/images/a.png")
        val fileClip = ClipData(ClipDescription("photo", arrayOf("image/png")), ClipData.Item(image))
        val controller = TerminalController(activity)
        val view = TerminalView(activity, null)
        val pastes = CopyOnWriteArrayList<String>()
        // The sample is drawn by the kernel; pastes are only recorded.
        val terminal = object : PreviewTransport(activity, "\r\nplainword ".toByteArray()) {
            override fun send(input: VtInput, count: Int, token: ULong?, mode: Long) {
                if (input is VtInput.Paste) pastes += input.text else super.send(input, count, token, mode)
            }
        }
        val session = TerminalSession(terminal, 200, controller, terminal)
        val uploads = mutableListOf<Pair<List<Uri>, Boolean>>()
        controller.canUploadAttachments = { true }
        controller.onAttachments = { uris, announced -> uploads += uris to announced }
        val canvas = Canvas(Bitmap.createBitmap(600, 400, Bitmap.Config.ARGB_8888))
        fun draw() = view.draw(canvas)
        fun cursors() = TerminalView::class.java.getDeclaredMethod("getTextSelectionCursorController")
            .apply { isAccessible = true }.invoke(view) as TextSelectionCursorController
        fun longPress() {
            val now = SystemClock.uptimeMillis()
            val x = view.mRenderer.fontWidth * 3.5f
            val y = view.getPointY(1) + view.mRenderer.fontLineSpacing / 2f
            val event = MotionEvent.obtain(now, now, MotionEvent.ACTION_DOWN, x, y, 0)
            event.source = InputDevice.SOURCE_TOUCHSCREEN
            try { assertTrue(controller.onLongPress(event)) } finally { event.recycle() }
        }
        try {
            controller.view = view
            view.setTerminalViewClient(controller)
            view.setTextSize(16)
            view.isFocusableInTouchMode = true
            activity.setContentView(view, FrameLayout.LayoutParams(600, 400))
            window.windowFocusChanged(true)
            view.layout(0, 0, 600, 400)
            view.attachSession(session)
            val screen = session.emulator as KernelScreen
            until("sample drawn") { draw(); screen.visibleText(0).lines().getOrNull(1) == "plainword" }
            val cm = activity.getSystemService(ClipboardManager::class.java)

            // A file clip swapped for text without the toolbar refreshing pastes nothing.
            cm.setPrimaryClip(fileClip)
            longPress()
            until("toolbar shown") { draw(); cursors().actionMode != null }
            val mode = checkNotNull(cursors().actionMode)
            val upload = checkNotNull(mode.menu.findItem(TerminalController.ITEM_PASTE_UPLOAD))
            assertEquals(activity.getString(com.briqt.moke.R.string.attach_paste_upload), upload.title.toString())
            cm.setPrimaryClip(ClipData.newPlainText("osc52", "rm -rf /\n"))
            mode.menu.performIdentifierAction(TerminalController.ITEM_PASTE_UPLOAD, 0)
            shadowOf(Looper.getMainLooper()).idle()
            assertTrue(pastes.isEmpty())
            assertTrue(uploads.isEmpty())
            view.dismissTextSelectionMode()

            // The upload item's callback delivered after the toolbar refreshed to plain paste is refused.
            cm.setPrimaryClip(fileClip)
            until("toolbar gone") { draw(); cursors().actionMode == null }
            longPress()
            until("toolbar shown again") { draw(); cursors().actionMode != null }
            val again = checkNotNull(cursors().actionMode)
            val stale = checkNotNull(again.menu.findItem(TerminalController.ITEM_PASTE_UPLOAD))
            cm.setPrimaryClip(ClipData.newPlainText("osc52", "echo stale-callback\n"))
            again.invalidate()
            assertNotNull(again.menu.findItem(TerminalController.ITEM_PASTE_PLAIN))
            val field = again.javaClass.declaredFields.firstOrNull { android.view.ActionMode.Callback::class.java.isAssignableFrom(it.type) }
                ?: checkNotNull(again.javaClass.superclass).declaredFields.first { android.view.ActionMode.Callback::class.java.isAssignableFrom(it.type) }
            field.isAccessible = true
            (field.get(again) as android.view.ActionMode.Callback).onActionItemClicked(again, stale)
            shadowOf(Looper.getMainLooper()).idle()
            assertTrue(pastes.isEmpty())
            assertTrue(uploads.isEmpty())
            view.dismissTextSelectionMode()

            // A small move is still a tap. Keep the toolbar until the cleared frame, but refuse
            // a paste as soon as the finger lifts.
            longPress()
            until("plain paste shown") { draw(); cursors().actionMode != null }
            val plain = checkNotNull(cursors().actionMode)
            assertNotNull(plain.menu.findItem(TerminalController.ITEM_PASTE_PLAIN))
            val toolbar = checkNotNull(shadowOf(app).latestPopupWindow)
            assertTrue(toolbar.isShowing)
            assertTrue(toolbar.contentView !is com.termux.view.textselection.TextSelectionHandleView)
            val serial = screen.gestures
            val down = SystemClock.uptimeMillis()
            fun touch(action: Int, x: Float) {
                val event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, x, 100f, 0)
                event.source = InputDevice.SOURCE_TOUCHSCREEN
                try { view.onTouchEvent(event) } finally { event.recycle() }
            }
            touch(MotionEvent.ACTION_DOWN, 100f)
            touch(MotionEvent.ACTION_MOVE, 101f)
            shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(200))
            assertTrue(toolbar.isShowing)
            assertTrue(checkNotNull(screen.drawn).selectionId() != 0L)
            assertEquals(serial, screen.gestures)
            touch(MotionEvent.ACTION_UP, 101f)
            assertEquals(serial + 1uL, screen.gestures)
            assertTrue(checkNotNull(screen.drawn).selectionId() != 0L)
            assertTrue(plain.menu.performIdentifierAction(TerminalController.ITEM_PASTE_PLAIN, 0))
            until("first frame without the selection") {
                draw()
                val selected = checkNotNull(screen.drawn).selectionId() != 0L
                assertEquals(selected, view.isSelectingText)
                assertEquals(selected, cursors().actionMode != null)
                assertEquals(selected, toolbar.isShowing)
                !selected
            }
            assertTrue(pastes.isEmpty())
            assertTrue(uploads.isEmpty())
        } finally {
            session.dispose()
            until("preview reclaimed") { app.kernelHost.idle }
        }
    }
}
