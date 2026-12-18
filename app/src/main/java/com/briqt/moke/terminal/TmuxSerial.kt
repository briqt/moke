package com.briqt.moke.terminal

import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import com.briqt.moke.core.uniffi.InternalException
import com.briqt.moke.core.uniffi.TmuxAction
import com.briqt.moke.core.uniffi.TmuxBatch
import com.briqt.moke.core.uniffi.TmuxCompletion
import com.briqt.moke.core.uniffi.TmuxEffect
import com.briqt.moke.core.uniffi.TmuxHub
import com.briqt.moke.core.uniffi.TmuxInput
import com.briqt.moke.core.uniffi.TmuxOutcome
import com.briqt.moke.core.uniffi.TmuxRememberCheck
import com.briqt.moke.core.uniffi.TmuxScope as CoreScope
import com.briqt.moke.core.uniffi.TmuxStep
import com.briqt.moke.core.uniffi.TmuxView
import java.util.PriorityQueue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

// A native panic may poison the hub. Even a caller catching a failed request
// must not leave the application running with a damaged coordinator.
internal inline fun <T> tmuxNative(block: () -> T): T = try {
    block()
} catch (failure: InternalException) {
    val fatal = AssertionError("Terminal coordination failed", failure)
    Handler(Looper.getMainLooper()).post { throw fatal }
    throw fatal
}

/** One application-owned delivery order, including empty and rejected batches. */
internal class TmuxSerial(
    private val scope: CoroutineScope,
    private val publish: (TmuxEffect) -> Unit,
    private val execute: suspend (TmuxEffect, CoreScope?) -> Unit,
    private val clock: () -> Long = SystemClock::elapsedRealtimeNanos,
) : TmuxCommands {
    override val native = false
    override suspend fun fact(input: TmuxInput) = send(input).let {
        com.briqt.moke.core.uniffi.TmuxReceipt(it.accepted, it.ticket)
    }
    private val hub = tmuxNative { TmuxHub() }
    private val gate = Mutex()
    private val delivered = MutableStateFlow(0uL)
    private val timers = PriorityQueue<ULong>()
    private var alarm: Job? = null
    private var armed: ULong? = null

    private class Waiter(val source: CoreScope) {
        val result = CompletableDeferred<TmuxOutcome>()
    }

    private val waiters = mutableMapOf<ULong, Waiter>()

    /** Start acquiring the gate before returning to the non-suspending producer. */
    override fun post(input: TmuxInput) = scope.launch(start = CoroutineStart.UNDISPATCHED) { send(input) }

    suspend fun send(input: TmuxInput): TmuxBatch =
        serialized { deliver(tmuxNative { hub.dispatch(input) }) }

    override suspend fun request(source: CoreScope, action: TmuxAction, waiterOnly: Boolean): TmuxOutcome {
        currentCoroutineContext().ensureActive()
        val waiter = Waiter(source)
        val batch = serialized {
            val batch = tmuxNative { hub.dispatch(TmuxInput.Request(source, action)) }
            batch.opId?.let { waiters[it] = waiter }
            deliver(batch)
        }
        val id = batch.opId ?: return TmuxOutcome.Rejected
        return try {
            waiter.result.await()
        } catch (cancelled: CancellationException) {
            post(TmuxInput.Cancelled(source, id, waiterOnly))
            throw cancelled
        }
    }

    // These use only the hub's short native lock. In particular, storage must
    // never wait for a suspended delivery coroutine inside the edit transform.
    fun commitRemember(check: TmuxRememberCheck) = tmuxNative { hub.commitRemember(check) }
    override suspend fun reconnectIntent(key: CoreScope) = tmuxNative { hub.reconnectIntent(key) }

    override suspend fun snapshot(key: CoreScope): TmuxView? {
        val snapshot = tmuxNative { hub.snapshot(key) } ?: return null
        delivered.first { it >= snapshot.lastSeq }
        return snapshot.view
    }

    /** A missing decoder after I/O means the claimed step already settled. */
    fun prepare(step: TmuxStep, frame: String?): TmuxCompletion? = tmuxNative {
        hub.decoder(step)?.use { it.prepare(frame) }
    }

    suspend fun apply(completion: TmuxCompletion): TmuxBatch = completion.use {
        serialized { deliver(tmuxNative { hub.apply(completion) }) }
    }

    private suspend fun <T> serialized(block: () -> T): T = withContext(NonCancellable) {
        gate.withLock {
            val now = clock().toULong()
            while (timers.isNotEmpty() && timers.peek() <= now) timers.remove()
            deliver(tmuxNative { hub.dispatch(TmuxInput.Tick(now)) })
            block()
        }
    }

    private fun deliver(batch: TmuxBatch): TmuxBatch {
        check(batch.batchSeq == delivered.value + 1uL)
        try {
            for (effect in batch.effects) {
                try {
                    when (effect) {
                        is TmuxEffect.PanePublished, is TmuxEffect.Published -> publish(effect)
                        is TmuxEffect.Validated, is TmuxEffect.Broadcast -> Unit
                        is TmuxEffect.Schedule -> timers.add(effect.atNs)
                        is TmuxEffect.Done -> waiters.remove(effect.opId)?.result?.complete(effect.outcome)
                        else -> {
                            val source = effect.stepOrNull()?.let { waiters[it.opId]?.source ?: it.scope }
                            scope.launch {
                                // Cross the gate once before open/close can enqueue derived inputs.
                                gate.withLock { Unit }
                                execute(effect, source)
                            }
                        }
                    }
                } catch (error: Exception) {
                    Log.e("Tmux", "Could not deliver terminal event: " + error.javaClass.simpleName)
                }
            }
        } finally {
            delivered.value = batch.batchSeq
            arm()
        }
        return batch
    }

    private fun arm() {
        val next = timers.peek()
        if (armed == next && alarm?.isActive == true) return
        alarm?.cancel()
        armed = next
        alarm = next?.let { deadline ->
            scope.launch {
                val left = deadline.toLong() - clock()
                if (left > 0) delay((left + 999_999) / 1_000_000)
                serialized {
                    // An early wake (or a changed clock) must re-arm the same deadline.
                    if (armed == deadline) {
                        armed = null
                        arm()
                    }
                }
            }
        }
    }
}

internal fun TmuxEffect.stepOrNull(): TmuxStep? = when (this) {
    is TmuxEffect.Observe -> step
    is TmuxEffect.Operate -> step
    is TmuxEffect.Reuse -> step
    is TmuxEffect.OpenTemp -> step
    is TmuxEffect.OpenSession -> step
    is TmuxEffect.RememberPrepare -> evidence.step
    else -> null
}
