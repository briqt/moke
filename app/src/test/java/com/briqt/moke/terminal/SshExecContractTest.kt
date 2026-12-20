package com.briqt.moke.terminal

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Test

/** The short-command contract against the narrow interface alone, with no SSH backend. */
class SshExecContractTest {
    private class FakeExec(private val outcome: () -> SshExecOutcome, private val openFails: Boolean = false) : SshExec {
        var opened = 0
        var closed = 0
        val runs = mutableListOf<Pair<String, Long>>()
        override fun open(): SshExecChannel {
            opened++
            if (openFails) error("open failed")
            return object : SshExecChannel {
                override fun run(command: String, timeoutSeconds: Long, readStderr: Boolean): SshExecOutcome {
                    assertFalse(readStderr)
                    runs += command to timeoutSeconds
                    return outcome()
                }
                override fun close() { closed++ }
            }
        }
    }


    @Test fun `success returns stdout once and releases the channel`() {
        val exec = FakeExec({ SshExecOutcome.Closed(0, "ACK\n", null) })
        assertEquals("ACK\n", execTmuxChannel(exec, "operation"))
        assertEquals(listOf("operation" to 10L), exec.runs)
        assertEquals(1, exec.opened)
        assertEquals(1, exec.closed)
    }

    @Test fun `still open nonzero missing status and rejected output are never success`() {
        for (outcome in listOf(
            SshExecOutcome.StillOpen,
            SshExecOutcome.Closed(7, "ACK\n", null),
            SshExecOutcome.Closed(null, "ACK\n", null),
            SshExecOutcome.Closed(0, null, null),
        )) {
            val exec = FakeExec({ outcome })
            assertNull(outcome.toString(), execTmuxChannel(exec, "operation"))
            assertEquals(1, exec.runs.size)
            assertEquals(1, exec.closed)
        }
    }

    @Test fun `failures propagate without replay and release what was opened`() {
        val error = InterruptedException("broken stream")
        val failing = FakeExec({ throw error })
        assertSame(error, assertThrows(InterruptedException::class.java) { execTmuxChannel(failing, "operation") })
        assertEquals(1, failing.runs.size)
        assertEquals(1, failing.closed)
        val unopened = FakeExec({ SshExecOutcome.Closed(0, "", null) }, openFails = true)
        assertThrows(IllegalStateException::class.java) { execTmuxChannel(unopened, "operation") }
        assertEquals(0, unopened.closed)
    }
}
