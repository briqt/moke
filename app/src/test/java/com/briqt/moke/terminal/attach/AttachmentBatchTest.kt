package com.briqt.moke.terminal.attach

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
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

    @Test
    fun pendingProgressCannotReviveCancelledOrReplacedUploads() = runBlocking {
        val status = MutableStateFlow<AttachmentStatus?>(null)
        val first = AttachmentStatus.Uploading(1, 10, 20)
        val latest = first.copy(bytes = 20)
        val replacement = AttachmentStatus.Uploading(2, 0, null)
        val old = AttachmentUploads.Batch().apply { job = Job() }
        val next = AttachmentUploads.Batch().apply { job = Job() }
        var current: AttachmentUploads.Batch? = old
        var checks = 0

        suspend fun publishBeforeMainResumes(change: () -> Unit) = coroutineScope {
            val queued = CountDownLatch(1)
            val main = this
            launch(Dispatchers.IO) {
                for (update in listOf(first, latest)) {
                    old.reportProgress(main, update, status) { checks++; current }
                }
                queued.countDown()
            }
            // Hold this event loop until both IO callbacks have posted, then change ownership.
            assertTrue(queued.await(5, TimeUnit.SECONDS))
            change()
        }

        publishBeforeMainResumes { }
        assertEquals(latest, status.value)
        assertEquals(1, checks)
        publishBeforeMainResumes {
            current = next
            status.value = replacement
        }
        assertEquals(replacement, status.value)
        current = old
        publishBeforeMainResumes {
            current = null
            old.job.cancel()
            status.value = null
        }
        assertEquals(null, status.value)
        assertEquals(3, checks)
        next.job.cancel()
    }
}
