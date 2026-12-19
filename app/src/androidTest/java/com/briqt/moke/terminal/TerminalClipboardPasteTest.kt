package com.briqt.moke.terminal

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Real clipboard callbacks through the kernel's terminal and Telnet link, read back on the wire. Line endings are
 * what Telnet sends; how a paste is encoded is a terminal rule tested with the engine.
 */
@RunWith(AndroidJUnit4::class)
class TerminalClipboardPasteTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()

    @Test
    fun enabledBracketedPasteWrapsMultilineClipboardExactlyOnce() = withFixture { telnet, clipboard ->
        telnet.output("\u001b[?2004h")
        clipboard.setPlainText("first line\n第二行\r\nlast\r")

        val sent = telnet.input { telnet.onMain { telnet.ts.session.onPasteTextFromClipboard() } }

        assertEquals("\u001b[200~first line\r\n第二行\r\nlast\r\n\u001b[201~", sent)
    }

    @Test
    fun defaultPasteNormalizesNewlinesWithoutAddingBracketsOrAnEnter() = withFixture { telnet, clipboard ->
        clipboard.setPlainText("first line\n第二行\r\nlast")

        val sent = telnet.input { telnet.onMain { telnet.ts.session.onPasteTextFromClipboard() } }

        assertEquals("first line\r\n第二行\r\nlast", sent)
    }

    @Test
    fun missingOrEmptyClipboardDoesNotSendEvenBracketMarkers() = withFixture { telnet, clipboard ->
        telnet.output("\u001b[?2004h")
        val sent = telnet.input {
            telnet.onMain {
                clipboard.clearPrimaryClip()
                telnet.ts.session.onPasteTextFromClipboard()
                clipboard.setPlainText("")
                telnet.ts.session.onPasteTextFromClipboard()
            }
        }
        assertEquals("", sent)
    }

    private fun withFixture(block: (LoopbackTelnet, ClipboardManager) -> Unit) {
        // The fixture has no focused window; adopt only the background clipboard read permission.
        val automation = instrumentation.uiAutomation
        automation.adoptShellPermissionIdentity("android.permission.READ_CLIPBOARD_IN_BACKGROUND")
        try {
            LoopbackTelnet.open().use { telnet ->
                val clipboard = instrumentation.targetContext.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                val savedClip = telnet.onMain { clipboard.primaryClip }
                try {
                    block(telnet, clipboard)
                } finally {
                    telnet.onMain { if (savedClip == null) clipboard.clearPrimaryClip() else clipboard.setPrimaryClip(savedClip) }
                }
            }
        } finally {
            automation.dropShellPermissionIdentity()
        }
    }

    private fun ClipboardManager.setPlainText(text: String) {
        setPrimaryClip(ClipData.newPlainText("paste regression", text))
    }
}
