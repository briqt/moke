package com.briqt.moke.terminal.attach

import android.app.Application
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import com.briqt.moke.data.Host
import com.briqt.moke.data.summary
import com.briqt.moke.terminal.TermSession
import com.briqt.moke.terminal.TerminalController
import com.briqt.moke.terminal.TmuxIntent
import com.briqt.moke.terminal.TmuxScope
import com.briqt.moke.terminal.TmuxScripts
import com.termux.terminal.TerminalSession
import com.termux.terminal.TerminalTransport
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class AttachmentInsertionTest {
    private val app = ApplicationProvider.getApplicationContext<Application>()
    private val scope = MainScope()
    private val controller = TerminalController(app)
    private val attempts = mutableListOf<String>()
    private var accept = false
    private val transport = object : TerminalTransport {
        override fun start(session: TerminalSession, columns: Int, rows: Int, cellWidthPixels: Int, cellHeightPixels: Int) {}
        override fun updateSize(columns: Int, rows: Int, cellWidthPixels: Int, cellHeightPixels: Int) {}
        override fun close() {}
        override fun write(data: ByteArray, offset: Int, count: Int) = error("Expected a checked paste")
        override fun tryWrite(data: ByteArray): Boolean {
            attempts += data.decodeToString()
            return accept
        }
    }
    private val session = TerminalSession(transport, 2000, controller)
    private val ts = TermSession(
        id = "s", host = Host().summary(), controller = controller, session = session, transport = transport,
        jumpHost = null, network = null, scopeKey = TmuxScope("host", "session"), tmuxIntent = TmuxIntent.None,
        title = MutableStateFlow(""), baseTitleState = MutableStateFlow(""), customTitle = MutableStateFlow(null),
        displayTitleState = MutableStateFlow(""), alive = MutableStateFlow(true), startedAt = 0,
        scripts = TmuxScripts("", ""), problemText = { "" },
    )
    private val uploads = AttachmentUploads(app, scope) { it === ts }
    private val receipt = AttachmentStatus.Uploaded(listOf("/dir/图.png", "/dir/b.txt"), "/dir", false)

    @After fun close() = scope.cancel()

    @Test fun readyAndAcceptedAreBothRequiredToDismissTheReceipt() {
        ts.attachments.value = receipt
        assertTrue(uploads.canTake(ts))
        session.initializeEmulator(80, 24, 10, 20)
        uploads.insert(ts)
        assertSame(receipt, ts.attachments.value)
        assertTrue(attempts.isEmpty())

        ts.dataReady.value = true
        uploads.insert(ts)
        assertSame(receipt, ts.attachments.value)
        assertEquals(listOf("/dir/图.png /dir/b.txt "), attempts)

        val enable = "\u001b[?2004h".toByteArray()
        session.emulator.append(enable, enable.size)
        accept = true
        uploads.insert(ts)
        assertNull(ts.attachments.value)
        assertEquals(2, attempts.size)
        assertEquals("\u001b[200~/dir/图.png /dir/b.txt \u001b[201~", attempts.last())
    }

    @Test fun missingEmulatorOrFinishedSessionKeepsPathsAvailable() {
        ts.attachments.value = receipt
        ts.dataReady.value = true
        accept = true
        uploads.insert(ts)
        assertSame(receipt, ts.attachments.value)
        session.initializeEmulator(80, 24, 10, 20)
        session.onTransportFinished(0)
        shadowOf(Looper.getMainLooper()).idle()
        uploads.insert(ts)
        assertSame(receipt, ts.attachments.value)
        assertTrue(attempts.isEmpty())
    }
}
