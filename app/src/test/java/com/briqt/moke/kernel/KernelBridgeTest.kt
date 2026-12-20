package com.briqt.moke.kernel

import com.briqt.moke.core.uniffi.Admission
import com.briqt.moke.core.uniffi.Decision
import com.briqt.moke.core.uniffi.Notice
import com.briqt.moke.core.uniffi.OperationId
import com.briqt.moke.core.uniffi.Outcome
import com.briqt.moke.core.uniffi.Phase
import com.briqt.moke.core.uniffi.PlatformReply
import com.briqt.moke.core.uniffi.ReplyKind
import com.briqt.moke.core.uniffi.RequestId
import com.briqt.moke.core.uniffi.ViewBatch
import com.briqt.moke.core.uniffi.applicationKernel
import java.io.File
import java.io.FileInputStream
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class KernelBridgeTest {
    @Test(timeout = 30_000)
    fun cancellationAndRebindingDoNotLoseALateHandle() = runBlocking {
        checkSharedKernel()
        applicationKernel().use { kernel ->
            val instance = kernel.instance()
            val producer = Mutex()
            // The native process may have already served a different application fixture.
            var serial = System.nanoTime().toULong() and Long.MAX_VALUE.toULong()
            val issued = CompletableDeferred<OperationId>()
            val waiting = launch(start = CoroutineStart.UNDISPATCHED) { kernel.nextControl() }
            waiting.cancelAndJoin()

            // The first poll enqueues synchronously. Abandon the receipt and query by ID.
            val submission = launch(start = CoroutineStart.UNDISPATCHED) {
                producer.withLock {
                    val op = OperationId(instance, ++serial)
                    issued.complete(op)
                    assertEquals(Admission.ACCEPTED, kernel.submit(op, ReplyKind.HANDLE, 7uL, 60_000uL))
                }
            }
            submission.cancelAndJoin()
            val op = issued.await()
            assertEquals(Outcome.PENDING, kernel.operation(op)?.outcome)

            val first = checkNotNull(kernel.bind(op, 1uL))
            val batch = kernel.nextControl()
            val replay = kernel.nextControl()
            assertEquals(batch, replay)
            val seen = mutableSetOf<RequestId>()
            val request = (batch.items + replay.items).filterIsInstance<Notice.Request>()
                .filter { seen.add(it.id) }.single()
            assertEquals(op, request.id.owner)
            val file = File.createTempFile("handle", ".tmp")
            var closes = 0
            val opened = CompletableDeferred<FileInputStream>()
            val release = CompletableDeferred<Unit>()
            val host = launch {
                val handle = file.inputStream()
                opened.complete(handle)
                try {
                    release.await()
                    val offer = PlatformReply.Offer(42uL)
                    assertEquals(Decision.REJECTED, kernel.reply(request.id, offer))
                    assertEquals(Decision.REJECTED, kernel.offerStatus(request.id, offer.resource))
                } finally {
                    handle.close()
                    closes++
                }
            }
            try {
                val handle = opened.await()
                assertTrue(kernel.ack(instance, batch.sequence))
                val fresh = checkNotNull(kernel.bind(op, 1uL))
                assertNull(kernel.snapshot(first.binding))
                assertFalse(kernel.unbind(first.binding))
                assertEquals(Phase.REVOKED, kernel.cancel(op)?.phase)
                release.complete(Unit)
                host.join()
                assertEquals(1, closes)
                assertFalse(handle.fd.valid())
                assertEquals(Phase.WORKERS_EXITED, kernel.operation(op)?.phase)
                val done = kernel.nextControl()
                assertEquals(Outcome.CANCELLED, done.items.filterIsInstance<Notice.Terminal>().single().outcome)
                assertFalse(done.items.filterIsInstance<Notice.Handoff>().single().accepted)
                assertTrue(done.items.none { it is Notice.Release })
                assertTrue(kernel.ack(instance, done.sequence))
                val state = checkNotNull(kernel.snapshot(fresh.binding))
                assertEquals(Outcome.CANCELLED, state.state.outcome)
                assertEquals(Phase.RECLAIMED, state.state.phase)
                assertTrue(kernel.read(fresh.binding, fresh.through) is ViewBatch.Delta)
                assertTrue(kernel.dispose(op))
            } finally {
                release.complete(Unit)
                host.cancelAndJoin()
                file.delete()
            }
        }
        Unit
    }
}
