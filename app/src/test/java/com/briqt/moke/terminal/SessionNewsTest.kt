package com.briqt.moke.terminal

import com.briqt.moke.R
import com.briqt.moke.core.uniffi.ProgramNeed
import com.briqt.moke.core.uniffi.ProgramState
import com.briqt.moke.core.uniffi.ProgramStatus
import org.junit.Assert.assertEquals
import org.junit.Test

class SessionNewsTest {
    private fun of(state: ProgramState, need: ProgramNeed? = null, message: String = "", percent: Int? = null) =
        sessionNews(ProgramStatus(state, need, "tool", "", message, 7u), percent?.toUByte(), Attention("rang before"))

    @Test fun `a state has one mark and its own words before a label`() {
        assertEquals(SessionNews(SessionMark.WANTED, null, R.string.session_waits_permission), of(ProgramState.BLOCKED, ProgramNeed.PERMISSION))
        assertEquals(SessionNews(SessionMark.WANTED, "npm test", R.string.session_waits_permission), of(ProgramState.BLOCKED, ProgramNeed.PERMISSION, "npm test"))
        assertEquals(SessionNews(SessionMark.WANTED, null, R.string.session_needs_you), of(ProgramState.BLOCKED))
        assertEquals(SessionNews(SessionMark.FAILED, "exit 1", R.string.session_failed, 7), of(ProgramState.FAILED, message = "exit 1"))
        assertEquals("what is done says since when", SessionNews(SessionMark.DONE, null, R.string.session_done, 7), of(ProgramState.DONE, message = "ok"))
    }

    @Test fun `how far something is never makes it look at work or hides that it waits`() {
        assertEquals(SessionNews(SessionMark.WORKING, percent = 62), of(ProgramState.WORKING, percent = 62))
        assertEquals(SessionNews(SessionMark.WANTED, null, R.string.session_waits_answer), of(ProgramState.BLOCKED, ProgramNeed.ANSWER, percent = 62))
        assertEquals("no mark", SessionNews(percent = 62), sessionNews(null, 62u, null))
        assertEquals("a bell comes first", SessionMark.WANTED, sessionNews(null, 62u, Attention(null)).mark)
    }

    @Test fun `a program at rest has nothing to say and neither has a bell beside it`() {
        assertEquals(SessionNews(), of(ProgramState.IDLE))
    }
}
