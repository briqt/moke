package com.briqt.moke.terminal

import android.util.Log
import com.briqt.moke.core.uniffi.Admission
import com.briqt.moke.core.uniffi.ForwardConclusion
import com.briqt.moke.core.uniffi.ForwardEntry
import com.briqt.moke.core.uniffi.ForwardState
import com.briqt.moke.core.uniffi.ForwardTarget
import com.briqt.moke.core.uniffi.ForwardView
import com.briqt.moke.core.uniffi.TerminalHandle
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** A terminal whose kernel session serves its forwards. */
internal interface KernelForwardSource {
    /** The admitted session, or `null` once the terminal was released first. */
    suspend fun forwardSession(): TerminalHandle?
    /** Where calls run, so that a caller's cancellation does not cut one short. */
    val forwardScope: CoroutineScope
    /** The first automatic port that found no room, shown once. */
    fun overflowed(port: Int)
}

/**
 * Forwards the kernel serves for one session. The panel shows the kernel's projection; a start returns a port only
 * once the projection shows that same forward active, so a later stop or replacement is never answered as success.
 */
internal class KernelForwardBackend(private val source: KernelForwardSource) : ForwardBackend {
    private class Applied(val revision: ULong, val entries: List<ForwardEntry>, val closed: Boolean)

    private val lock = Any()
    private val applied = MutableStateFlow(Applied(0u, emptyList(), false))
    private val shown = MutableStateFlow<List<PortForwards.Entry>>(emptyList())
    override val entries: StateFlow<List<PortForwards.Entry>> = shown.asStateFlow()

    /** Request numbers rise in the order their requests reach the kernel. */
    private val requests = Mutex()
    private var next = 0uL

    init {
        source.forwardScope.launch { project() }
    }

    override suspend fun start(target: PortForwards.Target, localPort: Int?): Int? {
        val wanted = ForwardTarget(target.host, target.port.toUShort())
        val started = source.forwardScope.async { begin(wanted, localPort) }.await() ?: return null
        // Checked last, with nothing to wait for before returning: a stop or a newer generation on the same port
        // may have been published while the request was forgotten or this caller resumed.
        return started.localPort.toInt().takeIf { serves(wanted, started) }
    }

    override suspend fun stop(target: PortForwards.Target) {
        source.forwardScope.async { end(target) }.await()
    }

    override suspend fun stopAll() {
        publish(Applied(0u, emptyList(), true))
        source.forwardScope.async {
            try { source.forwardSession()?.forwardClose() } catch (_: IllegalStateException) { /* Already released. */ }
        }.await()
    }

    private suspend fun project() {
        var after = 0uL
        var evictions = 0uL
        var warned = false
        try {
            val session = source.forwardSession() ?: return
            while (!applied.value.closed) {
                val view: ForwardView = session.forwards(after)
                if (view.closed) return
                if (view.revision <= after) continue
                after = view.revision
                while (evictions < view.evictions) {
                    evictions++
                    Log.w("moke-terminal", "Forward buffer eviction: type=direct-tcpip count=${EVICTIONS.incrementAndGet()}")
                }
                view.autoOverflow?.takeIf { !warned }?.let {
                    warned = true
                    source.overflowed(it.toInt())
                }
                publish(Applied(view.revision, view.entries, false))
            }
        } catch (_: IllegalStateException) {
            // The handle was released.
        } finally {
            publish(Applied(0u, emptyList(), true))
        }
    }

    /** Publishes [next] to the panel before anyone waiting for its revision hears of it. */
    private fun publish(next: Applied) {
        val panel = next.entries.map { entry ->
            val target = PortForwards.Target(entry.target.port.toInt(), entry.target.host)
            val state = when (entry.state) {
                ForwardState.ACTIVE -> PortForwards.State.ACTIVE
                ForwardState.FAILED -> PortForwards.State.FAILED
                ForwardState.OTHER_SERVER -> PortForwards.State.OTHER_SERVER
            }
            PortForwards.Entry(target, entry.localPort.toInt(), state, entry.generation.toLong())
        }
        synchronized(lock) {
            val current = applied.value
            if (current.closed || (!next.closed && next.revision <= current.revision)) return
            shown.value = panel
            applied.value = next
        }
    }

    /** Callers waiting for a later projection, for tests. */
    internal val waiting: StateFlow<Int> get() = applied.subscriptionCount

    /** The projection at or past [revision], or `null` once closed. */
    private suspend fun seen(revision: ULong): Applied? {
        fun reached(view: Applied) = view.closed || view.revision >= revision
        val view = applied.value.takeIf(::reached) ?: applied.first(::reached)
        return view.takeIf { !it.closed }
    }

    /** Whether the published projection still serves the forward that [started] reported for [target]. */
    private fun serves(target: ForwardTarget, started: ForwardConclusion.Started): Boolean = synchronized(lock) {
        val view = applied.value
        !view.closed && view.entries.any {
            it.target == target && it.generation == started.generation &&
                it.localPort == started.localPort && it.state == ForwardState.ACTIVE
        }
    }

    /** The start's conclusion once the projection showed it serving, with its request already forgotten. */
    private suspend fun begin(wanted: ForwardTarget, localPort: Int?): ForwardConclusion.Started? =
        request({ session, number -> session.forwardStart(number, wanted, localPort?.toUShort()) }) { session, number ->
            when (val conclusion = session.forwardOutcome(number)) {
                is ForwardConclusion.Started -> conclusion.takeIf { seen(it.revision) != null && serves(wanted, it) }
                is ForwardConclusion.Failed -> null.also { seen(conclusion.revision) }
                is ForwardConclusion.Removed -> null.also { seen(conclusion.revision) }
                null -> null
            }
        }

    private suspend fun end(target: PortForwards.Target) {
        val wanted = ForwardTarget(target.host, target.port.toUShort())
        request({ session, number -> session.forwardStop(number, wanted) }) { session, number ->
            val revision = when (val conclusion = session.forwardOutcome(number)) {
                is ForwardConclusion.Started -> conclusion.revision
                is ForwardConclusion.Failed -> conclusion.revision
                is ForwardConclusion.Removed -> conclusion.revision
                null -> return@request null
            }
            seen(revision)
        }
    }

    /**
     * Submits a request under the next number and runs [conclude] if the kernel admitted it. The number is forgotten
     * however this ends, also when the caller was cancelled.
     */
    private suspend fun <T> request(
        submit: suspend (TerminalHandle, ULong) -> Admission,
        conclude: suspend (TerminalHandle, ULong) -> T?,
    ): T? {
        val session = source.forwardSession() ?: return null
        if (applied.value.closed) return null
        var number = 0uL
        try {
            val admission = requests.withLock {
                number = ++next
                submit(session, number)
            }
            if (admission != Admission.ACCEPTED && admission != Admission.DUPLICATE) return null
            return conclude(session, number)
        } catch (_: IllegalStateException) {
            return null
        } finally {
            if (number != 0uL) withContext(NonCancellable) {
                try { session.forwardForget(number) } catch (_: IllegalStateException) { /* Already released. */ }
            }
        }
    }

    private companion object {
        val EVICTIONS = AtomicLong()
    }
}
