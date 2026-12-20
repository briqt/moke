package com.briqt.moke.terminal

import com.briqt.moke.core.uniffi.Admission
import com.briqt.moke.core.uniffi.ControlBatch
import com.briqt.moke.core.uniffi.Decision
import com.briqt.moke.core.uniffi.HostAnswer
import com.briqt.moke.core.uniffi.Kernel
import com.briqt.moke.core.uniffi.Notice
import com.briqt.moke.core.uniffi.OperationId
import com.briqt.moke.core.uniffi.PlatformReply
import com.briqt.moke.core.uniffi.ReplyKind
import com.briqt.moke.core.uniffi.RequestId
import com.briqt.moke.core.uniffi.applicationKernel
import com.briqt.moke.kernel.checkSharedKernel
import com.briqt.moke.net.DialTicket
import com.briqt.moke.net.UdpRelay
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.*
import kotlinx.coroutines.selects.select
import org.junit.Assert.*
import org.junit.Test

/** Request disposal against the real kernel, with each interleaving fixed by barriers. */
class ReclaimsTest {
    /** Marks the answering coroutine; its dispose call stops at this barrier. */
    private class Answering(val reached: CompletableDeferred<Unit>, val release: CompletableDeferred<Unit>) :
        AbstractCoroutineContextElement(Answering) {
        companion object Key : CoroutineContext.Key<Answering>
    }

    private class Fixture(val kernel: Kernel, val instance: ULong, val scope: CoroutineScope) {
        private var serial = System.nanoTime().toULong() and Long.MAX_VALUE.toULong()
        val disposed = ConcurrentHashMap<OperationId, AtomicInteger>()
        val reclaimed = ConcurrentHashMap<OperationId, CompletableDeferred<Int>>()
        private val counts = ConcurrentHashMap<OperationId, AtomicInteger>()
        val reclaims = Reclaims(
            scope,
            owns = { true },
            dispose = { op ->
                currentCoroutineContext()[Answering]?.let { gate ->
                    gate.reached.complete(Unit)
                    gate.release.await()
                }
                kernel.dispose(op).also { if (it) disposed.getOrPut(op) { AtomicInteger() }.incrementAndGet() }
            },
            reclaimed = { op ->
                val count = counts.getOrPut(op) { AtomicInteger() }.incrementAndGet()
                reclaimed.getOrPut(op) { CompletableDeferred() }.complete(count)
            },
        )

        fun returnedOnce(op: OperationId) =
            disposed[op]?.get() == 1 && counts[op]?.get() == 1

        suspend fun submit(kind: ReplyKind): OperationId {
            val op = OperationId(instance, ++serial)
            assertEquals(Admission.ACCEPTED, kernel.submit(op, kind, 1uL, 60_000uL))
            return op
        }

        /** The control reader's order: count, handle, acknowledge, then dispose what became ready. */
        suspend fun serve(handle: suspend (Notice) -> Unit = {}): ControlBatch {
            val batch = kernel.nextControl()
            val requests = reclaims.received(batch)
            for (item in batch.items) handle(item)
            assertTrue(kernel.ack(instance, batch.sequence))
            reclaims.acknowledged(requests)
            return batch
        }

        suspend fun request(op: OperationId): RequestId {
            var id: RequestId? = null
            serve { if (it is Notice.Request && it.id.owner == op) id = it.id }
            return checkNotNull(id)
        }

        suspend fun alive(op: OperationId) = kernel.operation(op) != null
    }

    private fun withKernel(test: suspend Fixture.() -> Unit) = runBlocking {
        checkSharedKernel()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            applicationKernel().use { Fixture(it, it.instance(), scope).test() }
        } finally {
            scope.cancel()
        }
    }

    @Test(timeout = 15_000)
    fun cancelledOffersCloseBeforeAbandonmentCanDisposeThem() = withKernel {
        withTimeout(10_000) {
            for (relay in listOf(false, true)) {
                val op = submit(ReplyKind.HANDLE)
                val id = request(op)
                val work = KernelHost.Work(null)
                val leases = AtomicInteger(1)
                val closes = AtomicInteger()
                val finish = CompletableDeferred<Unit>()
                val live = { !work.waiter.isCancelled }
                val book = object : RelayBook {
                    override fun find(resource: ULong): UdpRelay? = null
                    override fun keep(relay: UdpRelay) { work.relay = relay; work.waiter.cancel() }
                }
                val offer = { ticket: DialTicket -> work.ticket = ticket; work.waiter.cancel() }
                assertThrows(IllegalStateException::class.java) {
                    if (relay) registerOffer(UdpRelay("test", 1), book::keep, live)
                    else registerOffer(DialTicket("example", 1, "", ""), offer, live)
                }
                val response = HostAnswer.Failed
                val reached = CompletableDeferred<Unit>()
                val dispose = CompletableDeferred<Unit>()
                assertNotNull(kernel.cancel(op))
                val reader = async(Answering(reached, dispose)) { serve() }
                fun release(): Job? =
                    reclaims.close(op) {
                        finish.await()
                        assertEquals(relay, work.relay != null)
                        assertEquals(!relay, work.ticket != null)
                        closes.incrementAndGet()
                        leases.decrementAndGet()
                    }
                val sending = CompletableDeferred<Unit>()
                val answer = try {
                    // The cancellation batch is acknowledged and disposal has passed
                    // its local checks, but the kernel has not been called yet.
                    reached.await()
                    val worker = async(start = CoroutineStart.UNDISPATCHED) {
                        val decision = work.respond(response, ::release) {
                            sending.complete(Unit)
                            kernel.reply(id, PlatformReply.Abandoned)
                        }
                        reclaims.answered(op, response, decision)
                    }
                    // A premature reply must reach the kernel before disposal resumes.
                    if (sending.isCompleted) worker.await()
                    dispose.complete(Unit)
                    reader.await()
                    assertTrue("disposed while closing", alive(op))
                    assertNull(reclaimed[op])
                    assertFalse(reclaims.idle)
                    assertFalse(sending.isCompleted)
                    assertNull(reclaims.close(op) { fail("duplicate close") })
                    worker
                } finally {
                    dispose.complete(Unit)
                    finish.complete(Unit)
                }
                answer.await()
                assertTrue(sending.isCompleted)
                assertFalse(alive(op))
                assertTrue(reclaims.idle)
                assertEquals(1, closes.get())
                assertEquals(0, leases.get())
                assertTrue(returnedOnce(op))
            }
        }
    }

    @Test(timeout = 30_000)
    fun aSlowCloseKeepsTheRequestUntilItEndsWhileOtherRequestsAreServed() = withKernel {
        val held = submit(ReplyKind.HANDLE)
        val id = request(held)
        assertEquals(Decision.ACCEPTED, kernel.reply(id, PlatformReply.Offer(42uL)))
        serve()
        // Release and Terminal come in one batch; the close hangs on a handshake.
        assertNotNull(kernel.cancel(held))
        val handshake = CompletableDeferred<Unit>()
        val closes = AtomicInteger()
        var closing: Job? = null
        val batch = serve { item ->
            if (item is Notice.Release && item.id.owner == held) {
                closing = reclaims.close(held) {
                    closes.incrementAndGet()
                    handshake.await()
                }
                // A repeated notice reuses the close under way.
                assertNull(reclaims.close(held) { closes.incrementAndGet() })
            }
        }
        assertTrue(batch.items.any { it is Notice.Terminal && it.op == held })
        assertNotNull(closing)
        assertTrue("disposed before its close ended", alive(held))
        assertFalse(reclaims.idle)
        // Another request is answered and disposed meanwhile.
        val other = submit(ReplyKind.PERMISSION)
        serve { item ->
            if (item is Notice.Request && item.id.owner == other) {
                assertEquals(Decision.ACCEPTED, kernel.reply(item.id, PlatformReply.Permission(true)))
                reclaims.attempt(other)
            }
        }
        serve()
        assertEquals(1, reclaimed.getValue(other).await())
        assertFalse(alive(other))
        assertTrue(alive(held))
        handshake.complete(Unit)
        assertEquals(1, reclaimed.getOrPut(held) { CompletableDeferred() }.await())
        checkNotNull(closing).join()
        assertFalse(alive(held))
        assertEquals(1, closes.get())
        assertTrue(returnedOnce(held) && returnedOnce(other))
        assertTrue(reclaims.idle)
    }

    @Test(timeout = 30_000)
    fun aFastCloseOfALateRejectedHandoffWaitsForItsBatchAndDisposesOnce() = withKernel {
        val late = submit(ReplyKind.HANDLE)
        val id = request(late)
        // Revoked first: its Terminal batch is acknowledged while the answer is still out.
        assertNotNull(kernel.cancel(late))
        serve()
        assertTrue(alive(late))
        // The resource comes back afterwards and is refused in a later batch.
        assertEquals(Decision.REJECTED, kernel.reply(id, PlatformReply.Offer(43uL)))
        val batch = kernel.nextControl()
        val requests = reclaims.received(batch)
        val handoff = batch.items.filterIsInstance<Notice.Handoff>().single { it.id.owner == late }
        assertFalse(handoff.accepted)
        val closes = AtomicInteger()
        // The close and the answer's attempt both finish before the batch is acknowledged.
        checkNotNull(reclaims.close(late) { closes.incrementAndGet() }).join()
        reclaims.attempt(late)
        assertTrue("disposed before its batch was acknowledged", alive(late))
        assertNull(reclaimed[late])
        assertTrue(kernel.ack(instance, batch.sequence))
        reclaims.acknowledged(requests)
        assertEquals(1, reclaimed.getValue(late).await())
        assertFalse(alive(late))
        assertEquals(1, closes.get())
        assertTrue(returnedOnce(late))
        assertTrue(reclaims.idle)
    }

    @Test(timeout = 30_000)
    fun anAnswerThatHandsOverAResourceLeavesDisposalToTheReaderAndTheClose() = withKernel {
        val late = submit(ReplyKind.HANDLE)
        val id = request(late)
        assertNotNull(kernel.cancel(late))
        serve()
        // The late resource is refused; the reader has not seen that batch yet.
        val answer = HostAnswer.Relay(43uL, 60001u)
        assertEquals(Decision.REJECTED, kernel.reply(id, PlatformReply.Offer(43uL)))
        // The answering side runs first. Were it to try a disposal, its call
        // would stop at the barrier after passing every check.
        val reached = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val answering = scope.launch(Answering(reached, release)) {
            reclaims.answered(late, answer, Decision.REJECTED)
        }
        select {
            reached.onAwait {}
            answering.onJoin {}
        }
        // The reader registers the refusal, starts a close that hangs, acknowledges.
        val handshake = CompletableDeferred<Unit>()
        val batch = kernel.nextControl()
        val requests = reclaims.received(batch)
        assertFalse(batch.items.filterIsInstance<Notice.Handoff>().single { it.id.owner == late }.accepted)
        val closing = checkNotNull(reclaims.close(late) { handshake.await() })
        assertTrue(kernel.ack(instance, batch.sequence))
        reclaims.acknowledged(requests)
        // The answering side goes on while the close still hangs.
        release.complete(Unit)
        answering.join()
        assertTrue("disposed before its close ended", alive(late))
        assertFalse(reclaims.idle)
        assertNull(reclaimed[late])
        handshake.complete(Unit)
        closing.join()
        assertEquals(1, reclaimed.getValue(late).await())
        assertFalse(alive(late))
        assertTrue(returnedOnce(late))
        assertTrue(reclaims.idle)
    }
}
