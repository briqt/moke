package com.briqt.moke.terminal

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class MoshBootstrapTest {
    private val prefix = "MOSH_SERVER_NETWORK_TMOUT=86400 mosh-server new -s -c 256 -l LANG=en_US.UTF-8"

    @Test
    fun `starts normal mosh shell when no command is supplied`() {
        assertEquals(prefix, MoshBootstrap.serverCommand())
    }

    @Test
    fun `bounds the lifetime of a server whose client never comes back`() {
        // 失联的 mosh-server 会一直占着进程和 UDP 端口（漫游语义）。正常关会话由 MoshTransport
        // 的退出序列收掉；这条前缀是应用被强停时的兜底，缺了它服务器上就会无限累积。
        assertTrue(MoshBootstrap.serverCommand().startsWith("MOSH_SERVER_NETWORK_TMOUT="))
        assertEquals(86_400, MoshBootstrap.SERVER_NETWORK_TMOUT_SECONDS)
    }

    @Test
    fun `hands a host startup command to mosh-server verbatim`() {
        // 主机自配的启动命令不加任何包装：mosh-server 按 argv 直接 execvp。
        assertEquals("$prefix -- zsh -l", MoshBootstrap.serverCommand(startupCommand = "zsh -l"))
    }

    @Test
    fun `hands the tmux wrapper to mosh-server as its child command`() {
        val cmd = MoshBootstrap.serverCommand(startupCommand = Tmux.attachOrCreateCommand("work"))
        assertTrue(cmd.startsWith("$prefix -- "))
        // mosh-server 直接 execvp 这段 argv（不经 shell），所以必须自带 `sh -c`。
        assertTrue(cmd.contains("-- sh -c '"))
        assertTrue(cmd.endsWith("sh 'work'"))
    }

    @Test
    fun `reads the detached server pid from stderr`() {
        // mosh 1.4.0 原样输出（本机实测）。
        val stderr = "\nmosh-server (mosh 1.4.0) [build mosh 1.4.0]\n\n[mosh-server detached, pid = 1288049]\n"
        assertEquals(1288049, MoshBootstrap.parsePid(stderr))
        assertEquals(null, MoshBootstrap.parsePid("MOSH CONNECT 60001 AAAAAAAAAAAAAAAAAAAAAA"))
        assertEquals(null, MoshBootstrap.parsePid("[mosh-server detached, pid = 1]"))
    }

    @Test
    fun `recognizes a server without mosh-server from any common shell`() {
        val missing = listOf(
            127 to "bash: line 1: mosh-server: command not found",
            127 to "sh: 1: mosh-server: not found",
            127 to "zsh:1: command not found: mosh-server",
            127 to "fish: Unknown command: mosh-server",
            1 to "mosh-server: Command not found.",
            127 to "",
        )
        for ((status, stderr) in missing) {
            assertEquals(stderr, MoshBootstrap.Failure.ServerMissing, MoshBootstrap.classify(status, stderr))
        }
    }

    @Test
    fun `keeps the tail of other mosh-server errors and passes success through`() {
        assertEquals(null, MoshBootstrap.classify(0, "[mosh-server detached, pid = 42]"))
        val noisy = (1..20).joinToString("\n") { "motd line $it" } +
            "\nmosh-server needs a UTF-8 native locale to run.\n\n"
        val failure = MoshBootstrap.classify(1, noisy) as MoshBootstrap.Failure.Exited
        assertEquals(1, failure.status)
        assertTrue(failure.diagnostics.endsWith("mosh-server needs a UTF-8 native locale to run."))
        assertEquals(6, failure.diagnostics.lines().size)
        assertEquals(MoshBootstrap.Failure.Exited(null, ""), MoshBootstrap.classify(null, ""))
        assertEquals(MoshBootstrap.Failure.Exited(null, ""), MoshBootstrap.classify(-1, ""))
        assertEquals(MoshBootstrap.Failure.Exited(null, "detail"), MoshBootstrap.classify(-1, "detail"))
        assertTrue(MoshBootstrap.diagnostics("x".repeat(2000)).length <= 601)
    }
}
