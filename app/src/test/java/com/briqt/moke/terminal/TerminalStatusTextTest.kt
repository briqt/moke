package com.briqt.moke.terminal

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import com.briqt.moke.R
import com.briqt.moke.localized
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class TerminalStatusTextTest {
    private val app = ApplicationProvider.getApplicationContext<Application>()

    @Test
    fun aConnectionSaysWhereItGoesBeforeWhatItGoesThrough() {
        val target = TerminalStatusText.connectingTo(app, "me", "server", 2222)
        assertEquals(app.localized(R.string.ssh_connecting, "me@server:2222"), target)
        assertEquals(app.localized(R.string.ssh_connecting, "server"), TerminalStatusText.connectingTo(app, "", "server", 22))
        assertEquals(target, TerminalStatusText.connecting(app, target, null, null))
        assertEquals(
            listOf(target, app.localized(R.string.ssh_via_jump, "jump"), app.localized(R.string.net_via, "net")).joinToString("\r\n"),
            TerminalStatusText.connecting(app, target, "jump", "net"),
        )
        assertEquals(
            listOf(target, app.localized(R.string.net_via, "[2Jnet")).joinToString("\r\n"),
            TerminalStatusText.connecting(app, target, null, "\u001b[2J\r\nnet"),
        )
    }
}
