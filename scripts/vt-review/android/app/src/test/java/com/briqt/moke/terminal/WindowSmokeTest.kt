// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later
package com.briqt.moke.terminal

import android.app.Activity
import android.app.Application
import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Looper
import android.view.KeyEvent
import androidx.test.core.app.ApplicationProvider
import com.briqt.moke.core.uniffi.VtException
import com.briqt.moke.core.uniffi.VtPoint
import com.briqt.moke.core.uniffi.VtSession
import com.briqt.moke.core.uniffi.VtSize
import com.termux.terminal.TerminalSession
import com.termux.terminal.TerminalTransport
import com.termux.view.TerminalView
import java.io.ByteArrayOutputStream
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.LooperMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
@LooperMode(LooperMode.Mode.PAUSED)
class WindowSmokeTest {
    private val output = ByteArrayOutputStream()
    private val transport = object : TerminalTransport {
        override fun start(session: TerminalSession, columns: Int, rows: Int, w: Int, h: Int) {}
        override fun updateSize(columns: Int, rows: Int, w: Int, h: Int) {}
        override fun write(bytes: ByteArray, offset: Int, count: Int) = output.write(bytes, offset, count)
        override fun close() {}
    }

    @After fun resetChoice() { ReviewEngine.enabled = false }

    @Test fun lifecycle() {
        VtSession(VtSize(10, 5, 8, 16), 2000).use { vt ->
            val before = vt.feed("123456789界".toByteArray(), false)
            val projection = WindowProjection()
            val page = projection.decode(vt.readRows(before.version, 0, 2, -1), before.version, 0, 2, 10, IntArray(259))
            val next = vt.feed(byteArrayOf(65), false)
            val delta = vt.readRows(next.version, 0, 2, before.version)
            assertSame(page[0], projection.decode(delta, next.version, 0, 2, 10, IntArray(259))[0])
            val after = vt.resize(VtSize(7, 5, 8, 16), VtPoint(0, 3))
            assertNotNull(after.anchor)
            assertThrows(VtException.Stale::class.java) { vt.readRows(before.version, 0, 1, -1) }
            assertThrows(VtException.Limit::class.java) { vt.readRows(after.version, 0, 257, -1) }
            assertThrows(VtException.Bounds::class.java) { vt.selectedText(after.version, VtPoint(0, -1), VtPoint(0, 1)) }
            assertEquals(1, vt.search(after.version, "9界").size)
            vt.reset()
            vt.shutdown()
            assertThrows(VtException.Closed::class.java) { vt.feed(byteArrayOf(65), false) }
            assertEquals(2, page[1].windowCells.widths[0].toInt())
        }
    }

    @Test @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun inputDrawAndDrain() {
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        val client = TerminalController(activity)
        val session = TerminalSession(transport, 2000, client)
        ReviewEngine.enabled = true
        lateinit var handle: VtSession
        ReviewEngine.inject(session, client) { size, total ->
            object : VtSession(size, total) {
                override fun search(version: Long, query: String) =
                    if (query == "limit") throw VtException.Limit() else super.search(version, query)
            }.also { handle = it }
        }
        ReviewEngine.enabled = false
        val view = TerminalView(activity, null)
        client.view = view
        view.setTerminalViewClient(client)
        view.setTextSize(16)
        view.layout(0, 0, 600, 400)
        view.attachSession(session)
        val main = shadowOf(Looper.getMainLooper())
        assertTrue(session.emulator.hasWindow())
        val data = "\u001b[?1h\u001b[?2027h\u001b[44m界─\u001b[0m👩\u200d💻\u001b[6n".toByteArray()
        session.processToEmulator(data, data.size)
        main.idle()
        val bitmap = Bitmap.createBitmap(600, 400, Bitmap.Config.ARGB_8888)
        view.draw(Canvas(bitmap))
        assertTrue((0 until 40).any { bitmap.getPixel(1, it) != 0 })
        assertEquals("界", session.emulator.getSelectedText(1, 0, 1, 0))
        assertEquals("👩\u200d💻", session.emulator.getSelectedText(4, 0, 4, 0))
        assertTrue(session.emulator.screen.searchWindow("limit").matches.isEmpty())
        assertTrue(session.isRunning)
        val span = session.emulator.screen.searchWindow("💻").matches.single().spans.single()
        assertEquals(3, span.startCol)
        assertEquals(5, span.endCol)
        assertTrue(view.onKeyDown(KeyEvent.KEYCODE_DPAD_UP, KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_UP)))
        assertEquals("\u001b[1;6R\u001bOA", output.toString("UTF-8"))
        session.processToEmulator("tail".toByteArray(), 4)
        session.onTransportFinished(0)
        main.idle()
        assertTrue(session.emulator.screen.transcriptText.contains("tail"))
        val emulator = session.emulator
        val old = emulator.screen.rowAt(0)
        handle.shutdown()
        emulator.append(byteArrayOf(65), 1)
        session.updateSize(old.columns() + 10, emulator.mRows, 8, 16)
        assertEquals(old.columns() + 10, emulator.screen.rowAt(0).columns())
        assertTrue(old.leader(emulator.mColumns - 1) < old.columns())
        session.releaseWindow()
    }

    @Test fun initializationFailureUsesJavaBeforeFirstByte() {
        val client = TerminalController(ApplicationProvider.getApplicationContext<Application>())
        val session = TerminalSession(transport, 2000, client)
        ReviewEngine.enabled = true
        ReviewEngine.inject(session, client) { _, _ -> error("initialization failed") }
        session.updateSize(20, 5, 8, 16)
        assertFalse(ReviewEngine.enabled)
        assertFalse(session.emulator.hasWindow())
        session.processToEmulator("ok\u001b[6n".toByteArray(), 6)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals("\u001b[1;3R", output.toString("UTF-8"))
    }
}
