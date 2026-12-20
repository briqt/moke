package com.briqt.moke.terminal.sftp

import com.briqt.moke.core.uniffi.HostAnswer
import com.briqt.moke.core.uniffi.LocalRefusal
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test

class CopyResultsTest {
    @Test(timeout = 15_000)
    fun aRetainedDescriptorReportsErrorsOnceAndClosesOnInterruption(): Unit = runBlocking {
        withTimeout(10_000) {
            val copies = CopyResults()
            copies.register(1u, emptySet())
            var closed = 0
            var checked = 0
            val descriptor = java.io.Closeable { closed++ }
            assertTrue(copies.retain(1u, 2u, descriptor) { checked++; throw IOException() })
            repeat(2) {
                assertEquals(HostAnswer.Refused(LocalRefusal.UNREADABLE), copies.finish(1u, 2u, false))
            }
            assertEquals(HostAnswer.Done, copies.finish(1u, 2u, true))
            assertEquals(1, checked)
            assertEquals(1, closed)
            assertTrue(copies.retain(1u, 3u, descriptor) { checked++ })
            copies.drain(1u, pipesOnly = true)
            assertEquals(1, closed)
            copies.drain(1u)
            assertEquals(2, closed)
            copies.forget(1u).forEach { it.close() }
            assertEquals(2, closed)
            assertFalse(copies.retain(1u, 4u, descriptor) { checked++ })
        }
    }

    @Test(timeout = 15_000)
    fun aClippingProviderCannotAcknowledgeAnOversizedDownload(): Unit = runBlocking {
        withTimeout(10_000) {
            val copies = CopyResults()
            copies.register(1u, emptySet())
            suspend fun download(capacity: Long): HostAnswer {
                val sink = object : ByteArrayOutputStream() {
                    override fun write(bytes: ByteArray, offset: Int, length: Int) {
                        // A bounded asset silently drops bytes beyond the declared range.
                        val allowed = if (capacity < 0) length else minOf(length, capacity.toInt() - size())
                        super.write(bytes, offset, allowed)
                    }
                }
                assertTrue(copies.start(1u, 2u, "data".byteInputStream(), sink, outputCapacity = capacity))
                val receipt = copies.finish(1u, 2u, false)
                assertEquals(receipt, copies.finish(1u, 2u, false))
                assertEquals(HostAnswer.Done, copies.finish(1u, 2u, true))
                if (capacity < 0 || capacity >= 4) assertEquals("data", sink.toString())
                return receipt
            }
            for (capacity in listOf(-1L, 4L, 8L)) assertEquals(HostAnswer.Done, download(capacity))
            for (capacity in listOf(2L, 0L)) {
                assertEquals(HostAnswer.Refused(LocalRefusal.UNREADABLE), download(capacity))
            }
        }
    }

    @Test(timeout = 20_000)
    fun aDeclaredLengthRequiresExactlyThatManyBytes(): Unit = runBlocking {
        withTimeout(10_000) {
            val copies = CopyResults()
            copies.register(1u, setOf("item"))
            suspend fun copy(length: Long): HostAnswer {
                assertTrue(copies.start(1u, 1u, "abc".byteInputStream(), ByteArrayOutputStream(), length))
                val result = copies.finish(1u, 1u, false)
                assertEquals(HostAnswer.Done, copies.finish(1u, 1u, true))
                return result
            }
            assertEquals(HostAnswer.Done, copy(3))
            assertEquals(HostAnswer.Done, copy(-1))
            assertEquals(HostAnswer.Refused(LocalRefusal.UNREADABLE), copy(8))
            assertEquals(HostAnswer.Refused(LocalRefusal.UNREADABLE), copy(0))
        }
    }

    @Test(timeout = 20_000)
    fun aCopyMustFinishSuccessfullyAndItsReceiptSurvivesUntilAcknowledged(): Unit = runBlocking {
        withTimeout(10_000) {
            val copies = CopyResults()
            val root = 7uL
            copies.register(root, setOf("item"))
            assertTrue(copies.allowed(root, "item"))
            assertFalse(copies.allowed(8u, "item"))
            assertFalse(copies.allowed(root, "other"))
            val received = ByteArrayOutputStream()
            val broken = object : InputStream() {
                var first = true
                override fun read(): Int = if (first) { first = false; 1 } else throw IOException()
            }
            assertTrue(copies.start(root, 1u, broken, received))
            repeat(2) {
                assertEquals(HostAnswer.Refused(LocalRefusal.UNREADABLE), copies.finish(root, 1u, false))
            }
            assertEquals(HostAnswer.Done, copies.finish(root, 1u, true))
            for (id in 2uL..18uL) {
                val out = ByteArrayOutputStream()
                assertTrue(copies.start(root, id, "ok".byteInputStream(), out))
                assertEquals(HostAnswer.Done, copies.finish(root, id, false))
                assertEquals("ok", out.toString())
                assertEquals(HostAnswer.Done, copies.finish(root, id, true))
            }
            val denied = object : InputStream() { override fun read(): Int = throw SecurityException() }
            assertTrue(copies.start(root, 19u, denied, received))
            assertEquals(HostAnswer.Refused(LocalRefusal.DENIED), copies.finish(root, 19u, false))
            copies.forget(root)
            assertFalse(copies.allowed(root, "item"))
            assertEquals(HostAnswer.Refused(LocalRefusal.OTHER), copies.finish(root, 19u, false))
        }
    }

    @Test(timeout = 20_000)
    fun blockedProvidersKeepTheirPermitsUntilTheyExit(): Unit = runBlocking {
        val entered = CountDownLatch(4)
        val resume = CountDownLatch(1)
        val copies = CopyResults()
        copies.register(1u, setOf("item"))
        try {
            for (id in 1uL..4uL) {
                val input = object : InputStream() {
                    override fun read(): Int {
                        entered.countDown()
                        check(resume.await(10, TimeUnit.SECONDS))
                        return -1
                    }
                }
                assertTrue(copies.start(1u, id, input, ByteArrayOutputStream()))
            }
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            assertFalse(copies.start(1u, 5u, "busy".byteInputStream(), ByteArrayOutputStream()))
        } finally {
            resume.countDown()
        }
        withTimeout(5_000) {
            for (id in 1uL..4uL) assertEquals(HostAnswer.Done, copies.finish(1u, id, false))
        }
    }

    @Test(timeout = 20_000)
    fun sealingADownloadWaitsForTheActualProviderWriteToExit(): Unit = runBlocking {
        withTimeout(10_000) {
            val copies = CopyResults()
            copies.register(1u, emptySet())
            val entered = CompletableDeferred<Unit>()
            val closed = CompletableDeferred<Unit>()
            val resume = CountDownLatch(1)
            val sink = object : java.io.OutputStream() {
                override fun write(value: Int) {
                    entered.complete(Unit)
                    check(resume.await(8, TimeUnit.SECONDS))
                    throw IOException("closed")
                }
                override fun close() { closed.complete(Unit) }
            }
            assertTrue(copies.start(1u, 2u, "x".byteInputStream(), sink))
            try {
                entered.await()
                val drain = async { copies.drain(1u, pipesOnly = true) }
                closed.await()
                assertFalse(drain.isCompleted)
                resume.countDown()
                drain.await()
                assertEquals(HostAnswer.Refused(LocalRefusal.UNREADABLE), copies.finish(1u, 2u, false))
            } finally {
                resume.countDown()
            }
        }
    }
}
