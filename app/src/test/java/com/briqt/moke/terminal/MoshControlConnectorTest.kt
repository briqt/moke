package com.briqt.moke.terminal

import java.io.IOException
import java.net.ServerSocket
import java.net.SocketException
import java.net.SocketTimeoutException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.*
import org.junit.Test

class MoshControlConnectorTest {
    private class Connection(
        private val openFailure: IOException? = null,
        private val pong: Boolean = true,
        private val command: (String) -> SshExecOutcome = { SshExecOutcome.Closed(0, it, null) },
    ) : ControlConnection {
        @Volatile override var alive = true
        val closed = CountDownLatch(1)
        val closes = AtomicInteger()
        val calls = AtomicInteger()
        val probes = AtomicInteger()
        override var receivedBytes = 0uL
        var onProbe: () -> Unit = {}
        override fun ping(): Boolean {
            probes.incrementAndGet()
            onProbe()
            return pong
        }
        override val exec = SshExec {
            openFailure?.let { throw it }
            object : SshExecChannel {
                override fun run(command: String, timeoutSeconds: Long, readStderr: Boolean): SshExecOutcome {
                    calls.incrementAndGet()
                    return this@Connection.command(command)
                }

                override fun close() {}
            }
        }

        override fun listener(socket: ServerSocket, target: PortForwards.Target): ForwardListener =
            error("not a listener test")

        override fun close() {
            closes.incrementAndGet()
            alive = false
            closed.countDown()
        }
    }

    @Test fun transportTimeoutOrResetRetiresAnApparentlyLiveRouteWithoutReplay() {
        val timeout = SocketTimeoutException()
        val reset = SocketException("reset")
        for ((first, expected) in listOf(
            Connection(openFailure = timeout) to timeout,
            Connection { throw reset } to reset,
            Connection { SshExecOutcome.StillOpen } to null,
        )) {
            val replacement = Connection()
            val available = ArrayDeque(listOf(first, replacement))
            MoshControlConnector { available.removeFirst() }.use { control ->
                if (expected == null) assertNull(control.exec("first"))
                else assertSame(expected, assertThrows(IOException::class.java) { control.exec("first") })
                assertEquals(if (expected === timeout) 0 else 1, first.calls.get())
                assertEquals(0, first.probes.get())
                assertEquals(1, first.closes.get())
                assertEquals(0, replacement.calls.get())
                assertEquals("next", control.exec("next"))
                assertEquals(1, replacement.calls.get())
            }
        }
    }

    @Test fun channelRefusalAndCommandFailuresKeepAnUnpinnedRoute() {
        val connection = Connection {
            when (it) {
                "refused" -> throw IOException("channel refused")
                "failed" -> SshExecOutcome.Closed(1, "failed", null)
                "truncated" -> SshExecOutcome.Closed(0, null, null)
                else -> SshExecOutcome.Closed(0, it, null)
            }
        }
        MoshControlConnector { connection }.use { control ->
            assertThrows(IOException::class.java) { control.exec("refused") }
            assertNull(control.exec("failed"))
            assertNull(control.exec("truncated"))
            assertEquals("ok", control.exec("ok"))
            assertEquals(4, connection.calls.get())
            assertEquals(0, connection.closes.get())
        }
    }

    @Test fun inboundTrafficDuringTheCommandOrProbeProtectsBorrowedForwards() {
        for (duringProbe in listOf(false, true)) {
            lateinit var route: Connection
            route = Connection(pong = false) {
                if (!duringProbe) route.receivedBytes += 1uL
                SshExecOutcome.StillOpen
            }
            route.receivedBytes = 100uL
            if (duringProbe) route.onProbe = { route.receivedBytes += 1uL }
            MoshControlConnector { route }.use { control ->
                val lease = control.acquire()
                assertNull(control.exec("slow"))
                assertEquals(if (duringProbe) 1 else 0, route.probes.get())
                assertEquals(1, route.calls.get())
                assertSame(route, lease)
                assertEquals(0, route.closes.get())
                control.release(lease)
            }
        }
    }

    @Test fun silentBorrowedRouteIsClosedAndLateReleasesDoNotUnpinItsReplacement() {
        val stale = Connection(openFailure = SocketTimeoutException(), pong = false)
        val next = Connection()
        val routes = ArrayDeque(listOf(stale, next))
        MoshControlConnector { routes.removeFirst() }.use { control ->
            val old = control.acquire()
            assertThrows(SocketTimeoutException::class.java) { control.exec("timeout") }
            assertEquals(1, stale.probes.get())
            assertEquals(1, stale.closes.get())
            assertEquals(0, next.calls.get())
            assertEquals("fresh", control.exec("fresh"))
            val lease = control.acquire()
            control.release(old)
            assertTrue(lease.alive)
            control.release(lease)
        }
    }

    @Test fun aTimeoutPreservesBorrowedForwardsWhenTheServerAnswers() {
        val pinned = Connection { SshExecOutcome.StillOpen }
        MoshControlConnector { pinned }.use { control ->
            val one = control.acquire()
            val two = control.acquire()
            assertNull(control.exec("slow"))
            assertEquals(1, pinned.calls.get())
            control.release(one)
            assertTrue(pinned.alive)
            assertEquals(0, pinned.closes.get())
            control.release(two)
            assertEquals(1, pinned.probes.get())
            assertEquals(0, pinned.closes.get())
        }
        assertEquals(1, pinned.closes.get())
    }

    @Test fun aResponsiveForwardRouteCanRunTheNextCommand() {
        val pinned = Connection {
            if (it == "slow") throw SocketTimeoutException()
            SshExecOutcome.Closed(0, it, null)
        }
        MoshControlConnector { pinned }.use { control ->
            val lease = control.acquire()
            assertThrows(SocketTimeoutException::class.java) { control.exec("slow") }
            assertTrue(pinned.alive)
            assertEquals("ok", control.exec("ok"))
            control.release(lease)
            assertEquals(0, pinned.closes.get())
        }
    }

    @Test fun bothLeasesPinTheCommandConnectionUntilTheLastRelease() {
        val first = Connection()
        val second = Connection()
        val available = ArrayDeque(listOf(first, second))
        MoshControlConnector(100) { available.removeFirst() }.use { control ->
            val one = control.acquire()
            val two = control.acquire()
            assertSame(first, one)
            assertSame(one, two)
            control.release(one)
            assertEquals("ok", control.exec("ok"))
            assertFalse(first.closed.await(250, TimeUnit.MILLISECONDS))
            control.release(two)
            assertTrue(first.closed.await(3, TimeUnit.SECONDS))
            assertSame(second, control.acquire())
            assertEquals(1, first.closes.get())
        }
        assertEquals(1, second.closes.get())
    }

    @Test fun staleReleaseCannotUnpinAReplacementOrReplayAFailedCommand() {
        val old = Connection()
        val replacement = Connection { throw IOException("refused") }
        val available = ArrayDeque(listOf(old, replacement))
        MoshControlConnector(50) { available.removeFirst() }.use { control ->
            assertSame(old, control.acquire())
            old.alive = false
            assertSame(replacement, control.acquire())
            assertEquals(1, old.closes.get())
            control.release(old)
            assertThrows(IOException::class.java) { control.exec("single attempt") }
            assertEquals(1, replacement.calls.get())
            assertFalse(replacement.closed.await(150, TimeUnit.MILLISECONDS))
            control.release(replacement)
            assertTrue(replacement.closed.await(3, TimeUnit.SECONDS))
        }
        assertEquals(1, replacement.closes.get())
    }

    @Test fun lastReleaseDuringACommandDoesNotStartTheIdleClockEarly() {
        val entered = CountDownLatch(1)
        val finish = CountDownLatch(1)
        val active = Connection {
            entered.countDown()
            check(finish.await(5, TimeUnit.SECONDS))
            SshExecOutcome.Closed(0, it, null)
        }
        val pool = Executors.newSingleThreadExecutor()
        try {
            MoshControlConnector(50) { active }.use { control ->
                val lease = control.acquire()
                val result = pool.submit<String?> { control.exec("done") }
                assertTrue(entered.await(3, TimeUnit.SECONDS))
                control.release(lease)
                assertFalse(active.closed.await(150, TimeUnit.MILLISECONDS))
                finish.countDown()
                assertEquals("done", result.get(3, TimeUnit.SECONDS))
                assertTrue(active.closed.await(3, TimeUnit.SECONDS))
            }
        } finally {
            finish.countDown()
            pool.shutdownNow()
        }
    }

    @Test fun closingDuringConnectDiscardsTheLateRouteWithoutWaitingForAuthentication() {
        val entered = CountDownLatch(1)
        val finish = CountDownLatch(1)
        val late = Connection()
        val pool = Executors.newSingleThreadExecutor()
        val control = MoshControlConnector {
            entered.countDown()
            check(finish.await(5, TimeUnit.SECONDS))
            late
        }
        try {
            val result = pool.submit<Boolean> { runCatching { control.acquire() }.isFailure }
            assertTrue(entered.await(3, TimeUnit.SECONDS))
            control.close()
            control.close()
            finish.countDown()
            assertTrue(result.get(3, TimeUnit.SECONDS))
            assertEquals(1, late.closes.get())
            assertThrows(IllegalStateException::class.java) { control.acquire() }
        } finally {
            finish.countDown()
            pool.shutdownNow()
        }
    }
}
