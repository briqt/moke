package com.briqt.moke.terminal

import com.briqt.moke.core.uniffi.TmuxProbeCapability
import com.briqt.moke.core.uniffi.tmuxProbeCapability
import org.junit.Assert.*
import org.junit.Test

class TmuxControlOperationTest {
    private val supported = "__MOKE_TMUX_V1__|CAPABILITY|SUPPORTED\n"

    @Test fun `capability distinguishes unsupported from malformed truncated conflicting and failed probes`() {
        assertEquals(TmuxProbeCapability.SUPPORTED, tmuxProbeCapability(supported))
        assertEquals(TmuxProbeCapability.SUPPORTED, tmuxProbeCapability("login notice\r\n" + supported.replace("\n", "\r\n")))
        assertEquals(TmuxProbeCapability.UNSUPPORTED, tmuxProbeCapability(supported.replace("SUPPORTED", "UNSUPPORTED")))
        for (output in listOf(
            "", supported.trimEnd(), " $supported", supported.replace("SUPPORTED", "FAILURE"),
            supported + supported, supported + "__MOKE_TMUX_V1__|CAPABILITY|UNSUPPORTED\n",
            supported + "__MOKE_TMUX_V1__|CAPABILITY|SUPP", supported.replace("SUPPORTED", "SUPPORTED "),
        )) assertEquals(output, TmuxProbeCapability.FAILURE, tmuxProbeCapability(output))
    }

    private class Command(private val result: () -> SshExecOutcome) : SshExecChannel {
        var runs = 0
        var closes = 0
        val exec = SshExec { this }

        override fun run(command: String, timeoutSeconds: Long, readStderr: Boolean): SshExecOutcome {
            runs++
            assertEquals(10L, timeoutSeconds)
            assertFalse(readStderr)
            return result()
        }

        override fun close() { closes++ }
    }

    @Test fun `only complete successful commands produce output and no command is replayed`() {
        for (outcome in listOf(
            SshExecOutcome.Closed(0, supported, null),
            SshExecOutcome.Closed(7, supported, null),
            SshExecOutcome.Closed(null, supported, null),
            SshExecOutcome.Closed(0, null, null),
            SshExecOutcome.StillOpen,
        )) {
            val success = outcome is SshExecOutcome.Closed && outcome.exitStatus == 0 && outcome.stdout != null
            val command = Command { outcome }
            assertEquals(if (success) supported else null, execTmuxChannel(command.exec, "operation"))
            assertEquals(1, command.runs)
            assertEquals(1, command.closes)
        }
    }

    @Test fun `command failure releases the channel without retry`() {
        val error = InterruptedException()
        val command = Command { throw error }
        assertSame(error, assertThrows(InterruptedException::class.java) { execTmuxChannel(command.exec, "operation") })
        assertEquals(1, command.runs)
        assertEquals(1, command.closes)
    }
}
