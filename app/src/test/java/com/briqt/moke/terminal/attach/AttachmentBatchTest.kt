package com.briqt.moke.terminal.attach

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AttachmentBatchTest {
    @Test
    fun cooperativeCancellationLeavesConnectionForCleanup() = runBlocking {
        val batch = AttachmentUploads.Batch()
        val aborts = AtomicInteger()
        batch.abortConnection = { aborts.incrementAndGet() }
        batch.job = launch(start = CoroutineStart.UNDISPATCHED) { awaitCancellation() }

        batch.cancel(this, timeoutMs = 1000).join()

        assertTrue(batch.job.isCompleted)
        assertEquals(0, aborts.get())
    }

    @Test
    fun hungWriteAbortsOnlyTheRemovedBatchOnce() = runBlocking {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val old = AttachmentUploads.Batch()
        val next = AttachmentUploads.Batch()
        val aborts = AtomicInteger()
        val nextAborts = AtomicInteger()
        old.abortConnection = { aborts.incrementAndGet() }
        old.job = launch(Dispatchers.IO) {
            entered.countDown()
            check(release.await(5, TimeUnit.SECONDS))
        }
        try {
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            val watchdog = old.cancel(this, timeoutMs = 30)
            assertFalse(old.job.isActive)
            assertFalse(old.job.isCompleted)
            next.abortConnection = { nextAborts.incrementAndGet() }
            next.job = launch { awaitCancellation() }
            try {
                watchdog.join()
                assertEquals(1, aborts.get())
                assertEquals(0, nextAborts.get())
                assertTrue(next.job.isActive)
            } finally {
                next.job.cancel()
            }
        } finally {
            release.countDown()
            old.job.join()
        }
        assertEquals(1, aborts.get())
    }
}
