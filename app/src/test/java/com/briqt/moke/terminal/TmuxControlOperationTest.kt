package com.briqt.moke.terminal

import org.junit.Assert.*
import org.junit.Test

class TmuxControlOperationTest {
    private val nonce = "0123456789abcdef0123456789abcdef"
    private val supported = "__MOKE_TMUX_V1__|CAPABILITY|SUPPORTED\n"

    @Test fun `capability distinguishes unsupported from malformed truncated conflicting and failed probes`() {
        assertEquals(TmuxObserverCapability.Supported, parseTmuxObserverCapability(supported))
        assertEquals(TmuxObserverCapability.Supported, parseTmuxObserverCapability("login notice\r\n" + supported.replace("\n", "\r\n")))
        assertEquals(TmuxObserverCapability.Unsupported, parseTmuxObserverCapability(supported.replace("SUPPORTED", "UNSUPPORTED")))
        for (output in listOf(
            "", supported.trimEnd(), " $supported", supported.replace("SUPPORTED", "FAILURE"),
            supported + supported, supported + "__MOKE_TMUX_V1__|CAPABILITY|UNSUPPORTED\n",
            supported + "__MOKE_TMUX_V1__|CAPABILITY|SUPP", supported.replace("SUPPORTED", "SUPPORTED "),
        )) assertEquals(output, TmuxObserverCapability.Failure, parseTmuxObserverCapability(output))
    }

    @Test fun `ordinary SSH and host commands skip the observer probe`() {
        var probes = 0
        val capability = { probes++; TmuxObserverCapability.Supported }
        assertEquals(TmuxStartup(null), sshTmuxStartup(null, null, nonce, capability = capability))
        assertEquals(TmuxStartup("custom"), sshTmuxStartup(null, "custom", nonce, capability = capability))
        assertEquals(TmuxStartup("custom"), sshTmuxStartup("custom", "custom", null, capability = capability))
        assertEquals(TmuxStartup(null), sshTmuxStartup(" ", null, nonce, capability = capability))
        assertEquals(TmuxStartup(null), sshTmuxStartup(null, null, null, observeDefaultShell = true, capability = capability))
        assertEquals(0, probes)
    }

    @Test fun `SSH selection and explicit startup probe once and use the planned carrier`() {
        for (original in listOf(null, "custom")) {
            var probes = 0
            val result = sshTmuxStartup(original, original, nonce, observeDefaultShell = original == null) {
                probes++
                TmuxObserverCapability.Supported
            }
            assertEquals(1, probes)
            assertEquals(TmuxStartup(TmuxRemote.launch(nonce, original), nonce, TmuxObserverCapability.Supported), result)
            assertEquals(TmuxStartup(original, capability = TmuxObserverCapability.Failure),
                sshTmuxStartup(original, original, nonce, observeDefaultShell = original == null) { error("probe failed") })
        }
    }

    @Test fun `shared startup keeps the original command unless the carrier is available`() {
        for (original in listOf(null, "custom")) {
            assertEquals(TmuxStartup(original), tmuxStartup(original, null) { error("no nonce") })
            assertEquals(TmuxStartup(original, capability = TmuxObserverCapability.Unsupported),
                tmuxStartup(original, nonce) { TmuxObserverCapability.Unsupported })
            assertEquals(TmuxStartup(original, capability = TmuxObserverCapability.Failure),
                tmuxStartup(original, "invalid") { TmuxObserverCapability.Supported })
            assertEquals(TmuxStartup(TmuxRemote.launch(nonce, original), nonce, TmuxObserverCapability.Supported),
                tmuxStartup(original, nonce) { TmuxObserverCapability.Supported })
        }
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
            val probe = Command { outcome }
            assertEquals(
                if (success) TmuxObserverCapability.Supported else TmuxObserverCapability.Failure,
                supportsTmuxObserver(probe.exec),
            )
            for (channel in listOf(command, probe)) {
                assertEquals(1, channel.runs)
                assertEquals(1, channel.closes)
            }
        }
    }

    @Test fun `command failure releases the channel and fails the probe without retry`() {
        val error = InterruptedException()
        val command = Command { throw error }
        assertSame(error, assertThrows(InterruptedException::class.java) { execTmuxChannel(command.exec, "operation") })
        val probe = Command { throw error }
        assertEquals(TmuxObserverCapability.Failure, supportsTmuxObserver(probe.exec))
        for (channel in listOf(command, probe)) {
            assertEquals(1, channel.runs)
            assertEquals(1, channel.closes)
        }
    }
}
