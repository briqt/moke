package com.briqt.moke.terminal

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class TmuxTest {
    @Test
    fun `default session name is tmux-safe`() {
        // tmux 的会话名不能含 ':' 与 '.'。
        assertEquals("prod-ssh", Tmux.defaultSessionName("prod ssh"))
        assertEquals("web-1", Tmux.defaultSessionName("web:1"))
        assertEquals("root-10-0-0-1", Tmux.defaultSessionName("root@10.0.0.1"))
        assertEquals("小说写作", Tmux.defaultSessionName("小说写作"))
        assertEquals("moke", Tmux.defaultSessionName("   "))
        assertEquals("moke", Tmux.defaultSessionName("..."))
    }

    @Test
    fun `recognizes only legacy injected stable id login commands`() {
        assertTrue(Tmux.isLegacyInjectedLoginCommand("tmux attach-session -t '\$3'"))
        assertTrue(Tmux.isLegacyInjectedLoginCommand(" tmux attach-session -t \$12 "))
        assertEquals(false, Tmux.isLegacyInjectedLoginCommand("tmux attach-session -t work"))
        assertEquals(false, Tmux.isLegacyInjectedLoginCommand("cd /srv && tmux attach-session -t '\$3'"))
        assertEquals(false, Tmux.isLegacyInjectedLoginCommand("tmux new-session -A -s work"))
    }
}
