package com.briqt.moke.terminal

import java.io.IOException
import java.net.ServerSocket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.*
import org.junit.Test

class MoshControlConnectorTest {
    private class Connection(
        private val command: (String) -> String = { it },
    ) : ControlConnection {
        @Volatile override var alive = true
        val closed = CountDownLatch(1)
        val closes = AtomicInteger()
        val calls = AtomicInteger()
        override val exec = SshExec {
            object : SshExecChannel {
                override fun run(command: String, timeoutSeconds: Long, readStderr: Boolean): SshExecOutcome {
                    calls.incrementAndGet()
                    return SshExecOutcome.Closed(0, this@Connection.command(command), null)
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
        val active = Connection { entered.countDown(); check(finish.await(5, TimeUnit.SECONDS)); it }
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
