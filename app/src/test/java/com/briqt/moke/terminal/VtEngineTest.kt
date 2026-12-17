package com.briqt.moke.terminal

import android.app.Activity
import android.app.Application
import android.content.ClipboardManager
import android.widget.FrameLayout
import com.briqt.moke.core.uniffi.VtFrameRequest
import com.briqt.moke.core.uniffi.VtSession
import com.briqt.moke.core.uniffi.VtSize
import com.termux.terminal.TerminalOutput
import com.termux.view.TerminalView
import org.robolectric.Robolectric
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Typeface
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import com.briqt.moke.core.uniffi.SelectionCaps
import com.briqt.moke.core.uniffi.TextAction
import com.briqt.moke.ui.entityMenuActions
import com.termux.terminal.LegacyEngine
import com.termux.terminal.TerminalEngine
import com.termux.terminal.TerminalSession
import com.termux.terminal.TerminalTransport
import com.termux.view.TerminalRenderer
import java.io.ByteArrayOutputStream
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.LooperMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
@LooperMode(LooperMode.Mode.PAUSED)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class VtEngineTest {
    private class Transport : TerminalTransport {
        val written = ByteArrayOutputStream()
        var starts = 0
        override fun start(session: TerminalSession, columns: Int, rows: Int, cellWidthPixels: Int, cellHeightPixels: Int) {
            starts++
        }
        override fun updateSize(columns: Int, rows: Int, cellWidthPixels: Int, cellHeightPixels: Int) {}
        override fun write(data: ByteArray, offset: Int, count: Int) = written.write(data, offset, count)
        override fun tryWrite(data: ByteArray): Boolean { written.write(data); return true }
        override fun close() {}
    }

    @Test fun defaultAndInitializationFallback() {
        val transport = Transport()
        val previous = legacyTerminalEngine.value
        val session = try {
            legacyTerminalEngine.value = false
            assertSame(VtFactory, terminalEngineFactory)
            val normal = TerminalSession(Transport(), 2000, null, terminalEngineFactory)
            legacyTerminalEngine.value = true
            assertSame(LegacyEngine.FACTORY, terminalEngineFactory)
            val legacy = TerminalSession(Transport(), 2000, null, terminalEngineFactory)
            try {
                normal.updateSize(20, 4, 0, 0)
                assertTrue(normal.emulator is VtEngine)
                legacyTerminalEngine.value = false
                legacy.updateSize(20, 4, 0, 0)
                assertTrue(legacy.emulator is LegacyEngine)
            } finally {
                normal.dispose()
                legacy.dispose()
            }
            TerminalSession(transport, 50001, null, terminalEngineFactory)
        } finally {
            legacyTerminalEngine.value = previous
        }
        session.updateSize(20, 4, 0, 0)
        assertTrue(session.emulator is LegacyEngine)
        assertEquals(1, transport.starts)
        session.dispose()
    }

    @Test fun sessionThroughNativeBindings() {
        val controller = TerminalController(ApplicationProvider.getApplicationContext<Application>())
        val transport = Transport()
        val session = TerminalSession(transport, 2000, controller, VtFactory)
        session.updateSize(32, 4, 0, 0)
        val engine = session.emulator as VtEngine
        engine.viewport(1, 0, 0f)
        val renderer = TerminalRenderer(16, Typeface.MONOSPACE)
        val canvas = Canvas(Bitmap.createBitmap(512, 128, Bitmap.Config.ARGB_8888))
        fun draw(end: Int = -1) {
            val frame = checkNotNull(engine.frame(1, 0, 0f, 0, 0, if (end < 0) -1 else 0, end, null, null, null))
            engine.publishFrame(frame)
            renderer.render(frame, canvas)
        }
        fun feed(s: String) {
            val bytes = s.encodeToByteArray()
            session.processToEmulator(bytes, bytes.size)
            shadowOf(Looper.getMainLooper()).idle()
        }
        try {
            feed("\u001b]8;;https://example.org/\u0007label\u001b]8;;\u0007 界\u001b[6n")
            draw()
            assertTrue(transport.written.size() > 0)
            val hit = checkNotNull(TerminalLinks.hit(engine, 1, 0, session.mHandle, 1, SelectionCaps(true, true, true)))
            assertEquals("label", hit.copyText)
            assertEquals("https://example.org/", hit.url)
            assertTrue(entityMenuActions(hit, alive = true).containsAll(listOf(TextAction.COPY, TextAction.COPY_LINK)))
            draw(4)
            assertEquals("label", engine.getSelectedText(0, 0, 4, 0))
            assertEquals(1, engine.search("label").count())
            draw()
            feed("\u001b[?2004h")
            assertTrue(session.tryPaste("hi"))
            assertTrue(transport.written.toString("UTF-8").endsWith("\u001b[200~hi\u001b[201~"))
            assertEquals(TerminalEngine.ACTION_LOCAL, engine.scrollRoute(TerminalEngine.MODE_SMART))
            session.onTransportFinished(0)
            shadowOf(Looper.getMainLooper()).idle()
            draw()
            assertTrue(engine.visibleText(0).contains("label"))
            assertFalse(session.tryPaste("late"))
            assertFalse(engine.failed())
            engine.detachView(1)
        } finally {
            session.dispose()
            session.dispose()
        }
        assertNull(session.emulator)
    }

    @Test fun corruptedDeltaRetriesOnceThenStopsWithoutSwitching() {
        val size = VtSize(12, 3, 8, 16)
        val bases = mutableListOf<Long>()
        var damaged = false
        val native = object : VtSession(size, 100) {
            override fun framePart(request: VtFrameRequest): ByteArray {
                bases += request.baseId
                return super.framePart(request).also { if (damaged) it[0] = 0 }
            }
        }
        val factory = object : TerminalEngine.Factory by VtFactory {
            override fun create(events: TerminalOutput, columns: Int, rows: Int, cellWidth: Int, cellHeight: Int,
                                transcriptRows: Int?, client: com.termux.terminal.TerminalSessionClient?) =
                VtEngine.connect(events, client, size, native)
        }
        val transport = Transport()
        val session = TerminalSession(transport, 100, null, factory)
        session.updateSize(12, 3, 8, 16)
        val engine = session.emulator
        fun frame() = engine.frame(1, 0, 0f, -1, -1, -1, -1, null, null, null)
        frame().close()
        damaged = true
        engine.append(byteArrayOf(65), 1)
        assertNull(frame())
        assertEquals(3, bases.size)
        assertTrue(bases[1] > 0 && bases[2] == 0L)
        assertTrue(engine.failed())
        assertFalse(session.isRunning)
        assertSame(engine, session.emulator)
        session.dispose()
    }

    @Test fun viewOwnershipChangesRevokePendingClipboard() {
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        val controller = TerminalController(activity)
        val view = TerminalView(activity, null)
        val session = TerminalSession(Transport(), 200, controller, VtFactory)
        val clipboard = activity.getSystemService(ClipboardManager::class.java)
        val original = TerminalAlerts.visibleSessionId
        try {
            controller.view = view
            controller.isForegroundVisible = { TerminalAlerts.visibleSessionId == session.mHandle }
            TerminalAlerts.visibleSessionId = session.mHandle
            view.setTerminalViewClient(controller)
            view.setTextSize(16)
            activity.setContentView(view, FrameLayout.LayoutParams(600, 400))
            view.layout(0, 0, 600, 400)
            view.attachSession(session)
            val engine = session.emulator as VtEngine
            fun feed(value: String) = value.encodeToByteArray().let { engine.append(it, it.size) }
            feed("\u001b]52;c;b2s=\u0007")
            assertEquals("ok", clipboard.primaryClip?.getItemAt(0)?.text?.toString())
            feed("\u001b]52;c;Ym")
            TerminalAlerts.visibleSessionId = null
            TerminalAlerts.visibleSessionId = session.mHandle
            feed("Fk\u0007")
            assertEquals("ok", clipboard.primaryClip?.getItemAt(0)?.text?.toString())
            assertFalse(engine.failed())
        } finally {
            session.dispose()
            controller.view = null
            TerminalAlerts.visibleSessionId = original
            activity.finish()
        }
    }
}
