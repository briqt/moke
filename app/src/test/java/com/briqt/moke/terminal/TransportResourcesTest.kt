package com.briqt.moke.terminal

import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.*
import org.junit.Test

class TransportResourcesTest {
    private class Handle(private val leases: AtomicInteger) {
        var closes = 0
        init { leases.incrementAndGet() }
        fun close() { closes++; leases.decrementAndGet() }
    }

    @Test fun `duplicate start is rejected and closing before start acquires nothing`() {
        val running = TransportResources()
        assertTrue(running.start())
        assertFalse(running.start())
        running.stop().invoke()
        assertFalse(running.start())
        assertTrue(running.started) // Its already-running worker/waiter still owns completion.
        val cancelled = TransportResources()
        cancelled.stop().invoke()
        assertFalse(cancelled.start())
        assertFalse(cancelled.started)
    }

    @Test fun `stop detaches cleanup without waiting for a blocked writer and establishment is once`() {
        val lifetime = TransportResources()
        val leases = AtomicInteger()
        val handle = lifetime.own(Handle(leases), Handle::close)
        var established = 0
        assertTrue(lifetime.establish { established++ })
        assertFalse(lifetime.establish { established++ })
        val cleanup = lifetime.stop() // UI only changes state; the independent closer runs the returned work.
        assertTrue(lifetime.closed)
        assertEquals(0, handle.closes)
        cleanup()
        cleanup()
        assertFalse(lifetime.establish { established++ })
        assertEquals(1, established)
        assertEquals(1, handle.closes)
        assertEquals(0, leases.get())
    }
}
