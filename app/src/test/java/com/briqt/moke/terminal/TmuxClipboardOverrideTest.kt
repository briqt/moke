package com.briqt.moke.terminal

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.concurrent.TimeUnit

class TmuxClipboardOverrideTest {
    private val server = TmuxServerId(123, 1700000000, "/tmp/tmux-1000/default", "01234567-89ab-cdef-0123-456789abcdef", 45678, 2049, 555)
    private val ref = TmuxSessionRef(server, "\$1", 1_700_000_001, "work")

    @Test fun `attach scripts carry the override only when asked`() {
        assertFalse(TmuxRemote.open(ref).contains("terminal-overrides"))
        assertFalse(TmuxRemote.restore("work").contains("terminal-overrides"))
        val open = TmuxRemote.open(ref, clipboardOverride = true)
        val restore = TmuxRemote.restore("work", clipboardOverride = true)
        for (script in listOf(open, restore)) {
            val override = script.indexOf("set-option -s -a terminal-overrides")
            assertTrue(override >= 0)
            // tmux applies overrides when a client attaches, so the override must come first.
            assertTrue(override < script.lastIndexOf("attach-session"))
        }
    }

    /** Explicit opt-in: a private server without config, never the developer's own. */
    @Test fun `owned local tmux appends once and keeps an existing Ms override`() {
        org.junit.Assume.assumeTrue(java.lang.Boolean.getBoolean("moke.test.localTmux"))
        val dir = Files.createTempDirectory("moke-clip-local-").toFile()
        val socket = File(dir, "socket ' literal").path
        fun process(vararg args: String): Pair<Int, String> {
            val builder = ProcessBuilder(*args).redirectErrorStream(true)
            builder.environment().apply {
                remove("TMUX"); remove("TMUX_PANE")
                put("HOME", dir.path); put("ENV", "/dev/null"); put("LC_ALL", "C"); put("TERM", "xterm-256color")
            }
            val process = builder.start()
            assertTrue("local tmux timeout", process.waitFor(10, TimeUnit.SECONDS))
            return process.exitValue() to process.inputStream.bufferedReader().readText()
        }
        fun tmux(vararg args: String): String {
            val (rc, output) = process("tmux", "-N", "-u", "-S", socket, *args)
            assertEquals(output, 0, rc)
            return output
        }
        val quoted = "'" + socket.replace("'", "'\\''") + "'"
        fun apply() {
            val (rc, output) = process("/bin/sh", "-c", "moke_socket=$quoted\n" + TmuxRemote.clipboardOverride())
            assertEquals(output, 0, rc)
            assertEquals("", output)
        }
        try {
            val (rc, output) = process("tmux", "-u", "-S", socket, "-f", "/dev/null",
                "new-session", "-d", "-s", "work", "exec sleep 60")
            assertEquals(output, 0, rc)
            apply()
            apply()
            val overrides = tmux("show-options", "-s", "-v", "terminal-overrides")
            assertEquals(1, Regex("Ms=").findAll(overrides).count())
            assertTrue(overrides, overrides.contains("xterm-256color:Ms=\\E]52;c;%p1%.0s%p2%s\\007"))

            tmux("set-option", "-s", "terminal-overrides", "screen*:Ms=custom")
            apply()
            assertEquals("screen*:Ms=custom\n", tmux("show-options", "-s", "-v", "terminal-overrides"))
        } finally {
            process("tmux", "-N", "-S", socket, "kill-server")
            dir.deleteRecursively()
        }
    }
}
