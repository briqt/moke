package com.briqt.moke.terminal

import com.briqt.moke.core.uniffi.SessionTmuxPresence
import com.briqt.moke.core.uniffi.TmuxAction
import com.briqt.moke.core.uniffi.TmuxEffect
import com.briqt.moke.core.uniffi.TmuxInput
import com.briqt.moke.core.uniffi.TmuxReady
import com.briqt.moke.core.uniffi.TmuxRegistration
import com.briqt.moke.core.uniffi.tmuxReadCommand
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test

class TmuxSerialTest {
    @Test fun preparedReplyCannotPublishAcrossEof() = runBlocking {
        val worker = CoroutineScope(Dispatchers.Default)
        val prepared = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val applied = CompletableDeferred<Boolean>()
        val published = mutableListOf<SessionTmuxPresence>()
        val key = TmuxScope("target", "connection").core()
        lateinit var serial: TmuxSerial
        serial = TmuxSerial(worker, { effect ->
            if (effect is TmuxEffect.Published) published += effect.state.presence
        }, { effect, _ ->
            try {
                val read = effect as TmuxEffect.Observe
                val command = requireNotNull(tmuxReadCommand(read.plan))
                check(serial.send(TmuxInput.Claim(read.step, null)).accepted)
                check(read.plan.requestId in command)
                val data = attachedFrame(read.plan.requestId)
                val reply = requireNotNull(serial.prepare(read.step, data))
                prepared.complete(Unit)
                release.await()
                applied.complete(serial.apply(reply).accepted)
            } catch (failure: Throwable) {
                prepared.completeExceptionally(failure)
                applied.completeExceptionally(failure)
            }
        }, clock = { 10L })
        try {
            withTimeout(5_000) {
                val connection = TmuxRegistration(key, "host", null, TmuxIntent.None.core(),
                    TmuxReady("a".repeat(32), true, null), 0uL, false, false, false)
                serial.send(TmuxInput.Register(connection))
                val read = async(start = CoroutineStart.UNDISPATCHED) { serial.request(key, TmuxAction.Refresh) }
                prepared.await()
                serial.send(TmuxInput.Eof(key))
                release.complete(Unit)
                assertFalse(applied.await())
                read.await()
                val last = requireNotNull(serial.snapshot(key))
                assertTrue(last.presence is SessionTmuxPresence.Ended)
                assertFalse(last.snapshot?.verified == true)
                assertTrue(published.none { it is SessionTmuxPresence.Attached })
            }
        } finally {
            worker.cancel()
        }
    }
}
