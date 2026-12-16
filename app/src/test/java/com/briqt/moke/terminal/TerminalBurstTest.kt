package com.briqt.moke.terminal

import android.app.Application
import android.os.Handler
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import com.termux.terminal.TerminalSession
import com.termux.terminal.TerminalTransport
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
@LooperMode(LooperMode.Mode.PAUSED)
class TerminalBurstTest {
    @Test fun oneWakeupDrainsABurstAndOutputDuringRenderingIsNotLost() {
        val controller = TerminalController(ApplicationProvider.getApplicationContext<Application>())
        val transport = object : TerminalTransport {
            override fun start(session: TerminalSession, columns: Int, rows: Int, cellWidthPixels: Int, cellHeightPixels: Int) {}
            override fun updateSize(columns: Int, rows: Int, cellWidthPixels: Int, cellHeightPixels: Int) {}
            override fun write(data: ByteArray, offset: Int, count: Int) {}
            override fun close() {}
        }
        val session = TerminalSession(transport, 2000, controller, terminalEngineFactory)
        session.initializeEmulator(80, 24, 10, 20)
        val main = Looper.getMainLooper()
        val events = mutableListOf<String>()
        controller.onActivity = {
            events += "render"
            if (events.size == 1) session.processToEmulator("TAIL".toByteArray(), 4)
        }
        val chunk = "abc".toByteArray()
        repeat(1000) { session.processToEmulator(chunk, chunk.size) }
        Handler(main).post { events += "input" }
        shadowOf(main).idle()
        // No redundant wakeup from the burst may consume TAIL before the pending input event.
        assertEquals(listOf("render", "input", "render"), events)
        assertTrue(session.emulator.screen.transcriptText.contains("TAIL"))

        session.processToEmulator("FINAL".toByteArray(), 5)
        session.onTransportFinished(0)
        shadowOf(main).idle()
        assertFalse(session.isRunning)
        assertTrue(session.emulator.screen.transcriptText.contains("FINAL"))
    }
}
