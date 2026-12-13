package com.briqt.moke.terminal

import org.junit.Assert.*
import org.junit.Test

class TmuxControlOperationTest {
    private val nonce = "0123456789abcdef0123456789abcdef"
    private val scripts = TmuxScripts("observer test payload", "probe test payload")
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

    @Test fun `ordinary SSH startShell and Windows or host configured commands do not even probe`() {
        var probes = 0
        val capability = { probes++; TmuxObserverCapability.Supported }
        assertEquals(TmuxStartup(null), sshTmuxStartup(null, null, null, scripts, capability = capability))
        assertEquals(TmuxStartup(null), sshTmuxStartup(null, null, nonce, scripts, capability = capability))
        assertEquals(TmuxStartup("powershell.exe"), sshTmuxStartup(null, "powershell.exe", nonce, scripts, capability = capability))
        assertEquals(TmuxStartup("cmd.exe"), sshTmuxStartup("cmd.exe", "cmd.exe", null, scripts, capability = capability))
        assertEquals(TmuxStartup(null), sshTmuxStartup(" ", null, nonce, scripts, capability = capability))
        assertEquals(0, probes)
    }

    @Test fun `explicit default SSH observation keeps startShell and preserves capability outcome`() {
        var probes = 0
        val unsupported = { probes++; TmuxObserverCapability.Unsupported }
        assertEquals(TmuxStartup(null, capability = TmuxObserverCapability.Unsupported),
            sshTmuxStartup(null, null, nonce, scripts, observeDefaultShell = true, capability = unsupported))
        assertEquals(1, probes)
        assertEquals(TmuxStartup(null), sshTmuxStartup(null, null, null, scripts, observeDefaultShell = true) { error("must not probe") })
        assertEquals(TmuxStartup(null, capability = TmuxObserverCapability.Failure),
            sshTmuxStartup(null, null, nonce, scripts, observeDefaultShell = true) { error("probe failed") })
    }

    @Test fun `explicit default SSH observation uses Remote shell carrier not a fabricated login command`() {
        var probes = 0
        val result = sshTmuxStartup(null, null, nonce, scripts, observeDefaultShell = true) { probes++; TmuxObserverCapability.Supported }
        assertEquals(TmuxStartup(TmuxRemote.launch(scripts, nonce, null), nonce, TmuxObserverCapability.Supported), result)
        assertEquals(1, probes)
    }

    @Test fun `unsupported or failed SSH capability leaves protocol exec command unchanged`() {
        val original = "tmux attach-session -t '\$1'"
        assertEquals(TmuxStartup(original, capability = TmuxObserverCapability.Unsupported),
            sshTmuxStartup(original, original, nonce, scripts) { TmuxObserverCapability.Unsupported })
        assertEquals(TmuxStartup(original, capability = TmuxObserverCapability.Failure),
            sshTmuxStartup(original, original, nonce, scripts) { error("unsupported shell") })
        assertEquals(TmuxStartup(original), sshTmuxStartup(original, original, nonce, null) { error("must not probe") })
    }

    @Test fun `supported explicit SSH startup is exactly the Remote launcher and publishes nonce`() {
        val original = "tmux attach-session -t '\$1'"
        val expected = TmuxStartup(TmuxRemote.launch(scripts, nonce, original), nonce, TmuxObserverCapability.Supported)
        assertEquals(expected, sshTmuxStartup(original, original, nonce, scripts) { TmuxObserverCapability.Supported })
    }

    @Test fun `unsupported mosh preserves default null carrier and custom command exactly`() {
        for (original in listOf(null, "printf 'hello'; exec bash -l")) {
            assertEquals(TmuxStartup(original, capability = TmuxObserverCapability.Unsupported),
                tmuxStartup(original, nonce, scripts) { TmuxObserverCapability.Unsupported })
            assertEquals(TmuxStartup(original, capability = TmuxObserverCapability.Failure),
                tmuxStartup(original, nonce, scripts) { error("capability failed") })
            assertEquals(TmuxStartup(original), tmuxStartup(original, null, scripts) { error("no nonce") })
        }
    }

    @Test fun `supported mosh wraps default and command carriers without inventing a shell`() {
        for (original in listOf(null, "exec tmux attach-session -t '\$1'")) {
            assertEquals(TmuxStartup(TmuxRemote.launch(scripts, nonce, original), nonce, TmuxObserverCapability.Supported),
                tmuxStartup(original, nonce, scripts) { TmuxObserverCapability.Supported })
        }
    }

    @Test fun `invalid nonce cannot break fallback terminal`() {
        assertEquals(TmuxStartup(null, capability = TmuxObserverCapability.Failure),
            tmuxStartup(null, "invalid", scripts) { TmuxObserverCapability.Supported })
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
