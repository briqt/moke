package com.briqt.moke.terminal

import java.io.IOException
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test

class DialRecordsTest {
    @Test fun aLateAnswerOnlyWritesTheRecordOfItsOwnDial() {
        val records = DialRecords()
        val network = IOException("network")
        val late = IOException("late")
        // The first dial fails with a network reason of the host's.
        records.open(10uL)
        records.note(11uL, network)
        assertSame(network, records.last)
        // A second dial starts clean; a late answer of the first stays with the first.
        records.open(20uL)
        assertNull(records.last)
        records.note(12uL, late)
        assertNull(records.last)
        // Its own failure is kept, and only its first one.
        val identity = SshIdentityException("rejected")
        records.note(21uL, identity)
        records.note(22uL, late)
        assertSame(identity, records.last)
        // A request before any preparation belongs to no dial.
        DialRecords().apply { note(1uL, late); assertNull(last) }
    }
}
