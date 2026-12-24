package com.briqt.moke.terminal

import org.junit.Assert.assertEquals
import org.junit.Test

class TmuxTest {
    @Test
    fun `default session name is tmux-safe`() {
        // tmux 的会话名不能含 ':' 与 '.'。
        assertEquals("prod-ssh", Tmux.defaultSessionName("prod ssh"))
        assertEquals("web-1", Tmux.defaultSessionName("web:1"))
        assertEquals("root-10-0-0-1", Tmux.defaultSessionName("root@10.0.0.1"))
        assertEquals("小说写作", Tmux.defaultSessionName("小说写作"))
        assertEquals("moke-terminal", Tmux.defaultSessionName("   "))
        assertEquals("moke-terminal", Tmux.defaultSessionName("..."))
    }
}
