package com.briqt.moke.terminal

import com.briqt.moke.core.uniffi.Admission
import com.briqt.moke.core.uniffi.ForwardConclusion
import com.briqt.moke.core.uniffi.ForwardEntry
import com.briqt.moke.core.uniffi.ForwardState
import com.briqt.moke.core.uniffi.ForwardTarget
import com.briqt.moke.core.uniffi.ForwardView
import com.briqt.moke.core.uniffi.NoHandle
import com.briqt.moke.core.uniffi.TerminalHandle
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test

class KernelForwardBackendTest {
    private val target = PortForwards.Target(8000)
    private val wanted = ForwardTarget(target.host, 8000u)

    /** A session whose views, conclusions and admissions the test hands out. */
    private class Session(
        private val conclude: suspend (ULong) -> ForwardConclusion?,
    ) : TerminalHandle(NoHandle) {
        val views = Channel<ForwardView>(Channel.UNLIMITED)
        val submitted = MutableStateFlow<List<ULong>>(emptyList())
        val forgotten = MutableStateFlow<List<ULong>>(emptyList())
        val closes = CopyOnWriteArrayList<Unit>()
        /** Forgetting these requests waits until the test completes them. */
        val held = ConcurrentHashMap<ULong, CompletableDeferred<Unit>>()

        override suspend fun forwardStart(request: ULong, target: ForwardTarget, local: UShort?): Admission {
            submitted.value += request
            return Admission.ACCEPTED
        }
        override suspend fun forwardStop(request: ULong, target: ForwardTarget): Admission {
            submitted.value += request
            return Admission.ACCEPTED
        }
        override suspend fun forwardOutcome(request: ULong): ForwardConclusion? = conclude(request)
        override suspend fun forwardForget(request: ULong) {
            forgotten.value += request
            held[request]?.await()
        }
        override suspend fun forwardClose() { closes += Unit }
        override suspend fun forwards(after: ULong): ForwardView = views.receive()
    }

    private class Source(private val session: TerminalHandle?, override val forwardScope: CoroutineScope) : KernelForwardSource {
        override suspend fun forwardSession() = session
        override fun overflowed(port: Int) {}
    }

    private fun view(revision: ULong, vararg entries: ForwardEntry, closed: Boolean = false) =
        ForwardView(revision, entries.toList(), 0u, null, closed)

    private fun entry(generation: ULong, port: UShort, state: ForwardState = ForwardState.ACTIVE, to: ForwardTarget = wanted) =
        ForwardEntry(to, generation, port, state)

    /** Holds a caller's tasks until the test runs them one by one, or releases them all on exit. */
    private class Paused(
        private val fallback: CoroutineDispatcher = Dispatchers.Default,
    ) : CoroutineDispatcher() {
        private val lock = Any()
        private val pending = ArrayDeque<Pair<CoroutineContext, Runnable>>()
        private var released = false
        private val arrived = Channel<Unit>(Channel.CONFLATED)

        override fun dispatch(context: CoroutineContext, block: Runnable) {
            val delegate = synchronized(lock) {
                if (released) {
                    true
                } else {
                    pending.addLast(context to block)
                    false
                }
            }
            if (delegate) {
                fallback.dispatch(context, block)
            } else {
                arrived.trySend(Unit)
            }
        }

        suspend fun awaitPending() {
            while (synchronized(lock) { pending.isEmpty() && !released }) {
                arrived.receive()
            }
        }

        suspend fun runNext() {
            while (true) {
                val next = synchronized(lock) {
                    if (released) return
                    pending.removeFirstOrNull()
                }
                if (next != null) {
                    next.second.run()
                    return
                }
                arrived.receive()
            }
        }

        fun drain() {
            while (true) {
                val next = synchronized(lock) { pending.removeFirstOrNull() } ?: return
                next.second.run()
            }
        }

        fun release() {
            val queued = synchronized(lock) {
                if (released) return
                released = true
                pending.toList().also { pending.clear() }
            }
            arrived.trySend(Unit)
            for ((context, block) in queued) {
                fallback.dispatch(context, block)
            }
        }
    }

    /** Entries whose first reader waits at a gate until the test opens it. */
    private class Gated(private val items: List<ForwardEntry>) : AbstractList<ForwardEntry>() {
        val entered = CountDownLatch(1)
        val open = CountDownLatch(1)
        private val first = AtomicBoolean(true)
        override val size get() = items.size
        override fun get(index: Int) = items[index]
        override fun iterator(): Iterator<ForwardEntry> {
            if (first.compareAndSet(true, false)) {
                entered.countDown()
                check(open.await(5, TimeUnit.SECONDS))
            }
            return items.iterator()
        }
    }

    private fun test(block: suspend CoroutineScope.(CoroutineScope) -> Unit) = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            withTimeout(10_000) { block(scope) }
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun startReturnsOnlyAfterTheProjectionShowsTheSameGeneration() = test { scope ->
        val session = Session { if (it == 1uL) ForwardConclusion.Started(2u, 5000u, 3u) else ForwardConclusion.Started(1u, 6000u, 4u) }
        val backend = KernelForwardBackend(Source(session, scope))
        val started = async { backend.start(target, null) }
        session.submitted.first { it == listOf(1uL) }
        // An older generation, then this one at an older revision, do not answer the start.
        session.views.send(view(1u, entry(1u, 5000u, ForwardState.OTHER_SERVER)))
        backend.entries.first { it.singleOrNull()?.gen == 1L }
        assertTrue(PortForwards(backend).elsewhere(target))
        session.views.send(view(2u, entry(2u, 5000u)))
        backend.entries.first { it.singleOrNull()?.gen == 2L }
        assertFalse(started.isCompleted)
        session.views.send(view(3u, entry(2u, 5000u)))
        assertEquals(5000, started.await())
        assertEquals(PortForwards.Entry(target, 5000, PortForwards.State.ACTIVE, 2), backend.entries.value.single())
        assertFalse(PortForwards(backend).elsewhere(target))
        assertEquals(listOf(1uL), session.forgotten.value)

        // The panel shows a view before a start waiting for that view returns.
        val second = PortForwards.Target(9000)
        val gated = Gated(listOf(entry(2u, 5000u), entry(1u, 6000u, to = ForwardTarget(second.host, 9000u))))
        session.views.send(ForwardView(4u, gated, 0u, null, false))
        assertTrue(withContext(Dispatchers.IO) { gated.entered.await(5, TimeUnit.SECONDS) })
        var shownAtReturn: List<PortForwards.Entry>? = null
        val opened = async { backend.start(second, null).also { shownAtReturn = backend.entries.value } }
        val early = async { session.forgotten.first { 2uL in it } }
        val parked = async { backend.waiting.first { it > 0 } }
        select<Unit> {
            early.onAwait { fail("a start returned before the panel showed its view") }
            parked.onAwait {}
        }
        early.cancel()
        gated.open.countDown()
        assertEquals(6000, opened.await())
        assertEquals(listOf(5000, 6000), shownAtReturn?.map { it.localPort })
    }

    @Test
    fun aSkippedSuccessThatIsAlreadyRemovedOrReplacedReturnsNothing() = test { scope ->
        val session = Session {
            when (it) {
                1uL -> ForwardConclusion.Started(1u, 5000u, 2u)
                2uL -> ForwardConclusion.Started(3u, 5001u, 5u)
                3uL -> ForwardConclusion.Started(5u, 5002u, 7u)
                4uL -> ForwardConclusion.Removed(8u)
                5uL -> ForwardConclusion.Started(6u, 5002u, 9u)
                6uL -> ForwardConclusion.Started(8u, 5003u, 11u)
                7uL -> ForwardConclusion.Removed(12u)
                else -> ForwardConclusion.Started(9u, 5003u, 13u)
            }
        }
        val backend = KernelForwardBackend(Source(session, scope))
        // The success at revision 2 is never seen: the forward was already stopped.
        val removed = async { backend.start(target, null) }
        session.views.send(view(4u))
        assertNull(removed.await())
        // The success at revision 5 is never seen: the same port now carries a newer generation.
        val replaced = async { backend.start(target, 5001) }
        session.views.send(view(6u, entry(4u, 5001u)))
        assertNull(replaced.await())
        assertEquals(4L, backend.entries.value.single().gen)
        assertEquals(listOf(1uL, 2uL), session.forgotten.value)

        // A success that was seen, then stopped while its request was being forgotten, returns nothing.
        val third = PortForwards.Target(8002)
        val other = ForwardTarget(third.host, 8002u)
        session.held[3u] = CompletableDeferred()
        val stopped = async { backend.start(third, null) }
        session.views.send(view(7u, entry(4u, 5001u), entry(5u, 5002u, to = other)))
        session.forgotten.first { 3uL in it }
        val stopping = async { backend.stop(third) }
        session.views.send(view(8u, entry(4u, 5001u)))
        stopping.await()
        session.held.getValue(3u).complete(Unit)
        assertNull(stopped.await())
        // So does one whose port carries a newer generation by then.
        session.held[5u] = CompletableDeferred()
        val renewed = async { backend.start(third, null) }
        session.views.send(view(9u, entry(4u, 5001u), entry(6u, 5002u, to = other)))
        session.forgotten.first { 5uL in it }
        session.views.send(view(10u, entry(4u, 5001u), entry(7u, 5002u, to = other)))
        backend.entries.first { entries -> entries.any { it.gen == 7L } }
        session.held.getValue(5u).complete(Unit)
        assertNull(renewed.await())

        // A caller resumes only after its start finished in the background: a stop, or a newer generation on the
        // same port, published before it resumes still answers nothing.
        val fourth = PortForwards.Target(8003)
        val far = ForwardTarget(fourth.host, 8003u)
        val paused = Paused()
        try {
            val caller = async(paused) { backend.start(fourth, null) }
            paused.runNext()
            session.submitted.first { 6uL in it }
            session.views.send(view(11u, entry(8u, 5003u, to = far)))
            paused.awaitPending()
            assertTrue(6uL in session.forgotten.value)
            val halting = async { backend.stop(fourth) }
            session.views.send(view(12u))
            halting.await()
            paused.runNext()
            paused.drain()
            assertNull(caller.await())
            val again = async(paused) { backend.start(fourth, null) }
            paused.runNext()
            session.submitted.first { 8uL in it }
            session.views.send(view(13u, entry(9u, 5003u, to = far)))
            paused.awaitPending()
            session.views.send(view(14u, entry(10u, 5003u, to = far)))
            backend.entries.first { entries -> entries.any { it.gen == 10L } }
            paused.runNext()
            paused.drain()
            assertNull(again.await())
        } finally {
            paused.release()
        }
    }

    @Test
    fun closedDestroyedOrCancelledCallsNeverHangAndAlwaysForget() = test { scope ->
        // Released before admission settled: nothing is asked.
        val released = KernelForwardBackend(Source(null, scope))
        assertNull(released.start(target, null))
        released.stop(target)
        released.stopAll()

        // Closed while a start waits for its revision.
        val pending = CompletableDeferred<ForwardConclusion?>()
        val session = Session { if (it == 1uL) ForwardConclusion.Started(1u, 5000u, 9u) else pending.await() }
        val backend = KernelForwardBackend(Source(session, scope))
        val waiting = async { backend.start(target, null) }
        session.submitted.first { it.isNotEmpty() }

        // A caller cancelled while its outcome is pending still forgets its request.
        val cancelled = launch { backend.start(PortForwards.Target(9000), null) }
        session.submitted.first { it.size == 2 }
        cancelled.cancelAndJoin()
        pending.complete(ForwardConclusion.Failed(1u))
        session.views.send(view(1u))
        session.forgotten.first { 2uL in it }

        session.views.send(view(0u, closed = true))
        assertNull(waiting.await())
        assertTrue(1uL in session.forgotten.value)
        assertTrue(backend.entries.value.isEmpty())
        // Once closed, nothing more is asked.
        assertNull(backend.start(target, null))
        assertEquals(2, session.submitted.value.size)

        // A destroyed handle ends a call without an answer.
        val destroyed = Session { throw IllegalStateException("destroyed") }
        val gone = KernelForwardBackend(Source(destroyed, scope))
        assertNull(gone.start(target, null))
        assertEquals(listOf(1uL), destroyed.forgotten.value)

        // Closing the session's forwards clears them at once and closes them in the kernel.
        val open = Session { ForwardConclusion.Started(1u, 5000u, 1u) }
        val active = KernelForwardBackend(Source(open, scope))
        val first = async { active.start(target, null) }
        open.views.send(view(1u, entry(1u, 5000u)))
        assertEquals(5000, first.await())
        active.stopAll()
        assertTrue(active.entries.value.isEmpty())
        assertEquals(1, open.closes.size)

        // A success that was seen, then closed while its request was being forgotten, returns nothing.
        val closing = Session { ForwardConclusion.Started(1u, 5000u, 1u) }
        closing.held[1u] = CompletableDeferred()
        val ending = KernelForwardBackend(Source(closing, scope))
        val late = async { ending.start(target, null) }
        closing.views.send(view(1u, entry(1u, 5000u)))
        closing.forgotten.first { 1uL in it }
        closing.views.send(view(2u, closed = true))
        ending.entries.first { it.isEmpty() }
        closing.held.getValue(1u).complete(Unit)
        assertNull(late.await())
    }
}
