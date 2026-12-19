package com.briqt.moke.terminal

import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test

class ReturnsTest {
    @Test(timeout = 10_000)
    fun aStuckCloseLeavesTheReaderFreeAndIsConfirmedOnceAfterItEnds(): Unit = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val returns = Returns(scope)
            val handshake = CompletableDeferred<Unit>()
            val closes = AtomicInteger()
            val confirms = AtomicInteger()
            val confirmed = CompletableDeferred<Unit>()
            val claim = AtomicBoolean()
            val answered = CompletableDeferred<Unit>()
            // One reader: a release whose close hangs, its repeat, then a
            // request from another session.
            val reader = launch {
                repeat(2) {
                    returns.launch(claim, close = {
                        closes.incrementAndGet()
                        handshake.await()
                    }, confirm = {
                        confirms.incrementAndGet()
                        confirmed.complete(Unit)
                    })
                }
                answered.complete(Unit)
            }
            withTimeout(5_000) { answered.await() }
            reader.join()
            assertFalse("confirmed before the close ended", confirmed.isCompleted)
            handshake.complete(Unit)
            confirmed.await()
            assertEquals(1, closes.get())
            assertEquals(1, confirms.get())
        } finally {
            scope.cancel()
        }
    }
}
