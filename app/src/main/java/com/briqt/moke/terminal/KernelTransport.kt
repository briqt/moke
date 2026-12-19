package com.briqt.moke.terminal

import android.content.Context
import android.os.SystemClock
import android.widget.Toast
import com.briqt.moke.MokeApplication
import com.briqt.moke.R
import com.briqt.moke.core.uniffi.*
import com.briqt.moke.data.ConnectionAccess
import com.briqt.moke.data.HostSummary
import com.briqt.moke.data.NetworkSummary
import com.briqt.moke.data.Route
import com.briqt.moke.data.routeSpec
import com.briqt.moke.localized
import com.briqt.moke.net.NetworkRecovery
import com.briqt.moke.net.networkRecovery
import com.termux.terminal.*
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel

/** Pending kinds of screen and link commands; a newer command of a kind replaces an older one under pressure. */
internal enum class ScreenCommand { CONTEXT, DETACH, RESIZE, RESET, PALETTE, CURSOR, LINK }
private typealias TerminalCommand = suspend (TerminalHandle) -> Unit

/** What every kernel terminal needs, independent of its link. */
internal class KernelSeed(
    val id: String,
    val target: EffectiveTarget,
    val epoch: ULong,
    val text: TerminalText,
    val size: VtSize,
    val cursor: UByte,
    val colors: List<Int>,
)

/** Whether the kernel, rather than this host, reports the session's multiplexer Ready and EOF. */
internal val TermSession.tmuxReportedByKernel: Boolean
    get() = (transport as? KernelTransport)?.let { it.admitted && it.reportsTmux } == true

/** Only the application owns this adapter. The view can detach at any time. */
internal abstract class KernelTransport(
    protected val host: HostSummary,
    context: Context,
    protected val jumpHost: HostSummary?,
    protected val network: NetworkSummary?,
    private val onRecovery: (NetworkRecovery) -> Unit,
    protected val access: ConnectionAccess,
    expectedEpoch: Long?,
) : TerminalTransport, TerminalEngine.Factory {
    protected val app = context.applicationContext as MokeApplication
    protected val bridge = app.kernelHost
    protected val binding = access.bind(Route.Ok(host, jumpHost, network), expectedEpoch)
    private val closed = AtomicBoolean(false)
    private val started = AtomicBoolean(false)
    private val attempt = HostAttempt(app, access, binding) { cancelAuthentication() }
    internal val authenticationOwner get() = attempt.owner
    @Volatile private var handle: TerminalHandle? = null
    @Volatile private var ready = false
    var registration: Job? = null
    @Volatile var admitted = false
        private set
    internal fun operationAttempt(cancel: () -> Unit) = HostAttempt(app, access, binding, cancel)
    internal fun projectedSample(value: ULong) {
        if (!closed.get() && ::engine.isInitialized) engine.sampleChanged(value)
    }
    var onEstablished: (() -> Unit)? = null
    private lateinit var engine: KernelScreen
    private val commands = Channel<TerminalCommand>(256)
    // A bounded tail for control state under pressure. Later input must not
    // overtake a pending change, even if the consumer just freed a slot.
    private val pendingControl = linkedMapOf<ScreenCommand, TerminalCommand>()
    private val pendingBytes = AtomicInteger()
    private val done = CompletableDeferred<Unit>()
    private val nextWarning = AtomicLong()
    private val cancelledApproval = AtomicBoolean()

    /** Whether the kernel reports this session's multiplexer Ready and EOF once admitted. */
    abstract val reportsTmux: Boolean
    /** Admits the session in the kernel. */
    protected abstract suspend fun open(kernel: Kernel, op: OperationId, seed: KernelSeed): Admission
    /** Localized lines the kernel shows without asking the view. */
    protected abstract fun text(): TerminalText
    /** Runs on the main thread when the session first reports Ready. */
    protected open fun onReady(snapshot: TerminalProjection) = Unit
    /** Maps a native connection failure to the exception used for recovery advice. A failure the host caught itself takes precedence. */
    protected open fun translate(failure: Throwable): Throwable =
        if (failure is SshException) RustSshHooks(app, access, binding, app.knownHosts) {}.translate(failure) else failure
    /** Runs the admission. A link whose resources outlive the session admits their guard with it. */
    protected open suspend fun <T> admit(attempt: HostAttempt, block: suspend (Kernel, OperationId) -> T): T =
        bridge.submit(attempt, block)
    /** Recovery advice once the session ends, from its final projection and failure. Runs on the main thread. */
    protected open fun recovery(snapshot: TerminalProjection, failure: Throwable?): NetworkRecovery? = failure?.networkRecovery()

    /** The live handle while the session accepts work. */
    protected fun usableHandle(): TerminalHandle? = handle?.takeIf { usable }
    protected val usable: Boolean get() = ready && !closed.get()

    override fun create(events: TerminalOutput, columns: Int, rows: Int, cellWidth: Int, cellHeight: Int,
                        transcriptRows: Int?, client: TerminalSessionClient): TerminalEngine {
        val session = events as TerminalSession
        engine = KernelScreen(this, session, client, VtSize(columns, rows, cellWidth, cellHeight))
        return engine
    }

    override fun encodeBeforeSize(codePoint: Int, physical: Boolean, control: Boolean, alt: Boolean,
                                  destination: ByteArray): Int = 0

    override fun start(session: TerminalSession, columns: Int, rows: Int, cellWidthPixels: Int, cellHeightPixels: Int) {
        if (closed.get() || !started.compareAndSet(false, true)) return
        val seed = KernelSeed(engine.id, EffectiveTarget(host.routeSpec(), jumpHost?.routeSpec(), network?.routeSpec()),
            binding.networkEpoch.toULong(), text(), engine.size, engine.cursor(), TerminalColors.COLOR_SCHEME.mDefaultColors.toList())
        bridge.scope.launch {
            var root: OperationId? = null
            var commandPump: Job? = null
            try {
                registration?.let {
                    it.join()
                    check(!it.isCancelled)
                    if (closed.get()) return@launch
                }
                val terminal = admit(attempt) { kernel, op ->
                    val decision = open(kernel, op, seed)
                    check(decision == Admission.ACCEPTED)
                    admitted = true
                    checkNotNull(kernel.terminal(op)).also { root = op }
                }
                handle = terminal
                if (closed.get()) return@launch
                if (cancelledApproval.get()) terminal.cancelApproval()
                commandPump = launch {
                    for (action in commands) {
                        if (closed.get()) break
                        refill()
                        try {
                            action(terminal)
                        } catch (_: Exception) {
                            // Only input admission results warrant an input warning.
                            currentCoroutineContext().ensureActive()
                        }
                    }
                }
                var after = 0uL
                var ended = false
                while (!closed.get()) {
                    val snapshot = terminal.next(after)
                    after = snapshot.through
                    val failure = if (snapshot.displayCode < 0) attempt.failure ?:
                        runCatching { terminal.failure() }.exceptionOrNull()?.let(::translate) else null
                    withContext(Dispatchers.Main.immediate) {
                        if (closed.get()) return@withContext
                        if (!ended && !ready && snapshot.established) {
                            onReady(snapshot)
                            ready = true
                            onEstablished?.invoke()
                        }
                        engine.project(terminal, snapshot)
                        if (!ended && (snapshot.update.eof || snapshot.stage == Stage.ENGINE_FAULT)) {
                            ended = true
                            ready = false
                            attempt.cancel()
                            recovery(snapshot, failure)?.let(onRecovery)
                            if (snapshot.stage == Stage.ENGINE_FAULT) session.onEngineFailure()
                            else session.onProjectedEnd(snapshot.displayCode)
                        }
                    }
                    // A retained screen can still be resized and recolored.
                    if (snapshot.stage == Stage.ENGINE_FAULT) break
                }
                done.await()
            } catch (failure: Exception) {
                if (!closed.get()) withContext(NonCancellable + Dispatchers.Main.immediate) {
                    if (!closed.get()) {
                        if (cancelledApproval.get()) session.onProjectedEnd(-1) else session.onEngineFailure()
                    }
                }
            } finally {
                ready = false
                commandPump?.cancel()
                withContext(NonCancellable) {
                    root?.let { bridge.dispose(it) }
                    handle?.close()
                    handle = null
                }
            }
        }
    }

    private fun cancelAuthentication() {
        cancelledApproval.set(true)
        handle?.let { terminal ->
            bridge.scope.launch {
                try { terminal.cancelApproval() } catch (_: KernelException.Closed) { /* Already ended. */ }
            }
        }
    }

    fun dispatch(action: TerminalCommand): Boolean = synchronized(pendingControl) {
        !closed.get() && pendingControl.isEmpty() && commands.trySend(action).isSuccess
    }

    fun control(kind: ScreenCommand, action: TerminalCommand) = synchronized(pendingControl) {
        if (closed.get()) return@synchronized
        if (pendingControl.isEmpty() && commands.trySend(action).isSuccess) return@synchronized
        // Move the newest value to the end to preserve order across different changes.
        pendingControl.remove(kind)
        pendingControl[kind] = action
    }

    private fun refill() = synchronized(pendingControl) {
        if (pendingControl.isEmpty()) return@synchronized
        val iterator = pendingControl.values.iterator()
        while (iterator.hasNext() && commands.trySend(iterator.next()).isSuccess) iterator.remove()
    }

    fun frameTooLarge() {
        if (!closed.get()) Toast.makeText(app, app.localized(R.string.terminal_frame_too_large), Toast.LENGTH_SHORT).show()
    }

    fun paneChanged(revision: Long) {
        bridge.scope.launch(Dispatchers.Main.immediate) {
            if (!closed.get() && ::engine.isInitialized) engine.paneChanged(revision)
        }
    }

    private fun rejected() {
        if (closed.get() || !ready) return
        val now = SystemClock.elapsedRealtime()
        val next = nextWarning.get()
        if (now < next || !nextWarning.compareAndSet(next, now + 2000)) return
        bridge.scope.launch(Dispatchers.Main) {
            if (ready && !closed.get())
                Toast.makeText(app, app.localized(R.string.terminal_input_rejected), Toast.LENGTH_SHORT).show()
        }
    }

    private fun enqueue(cost: Int, action: suspend (TerminalHandle) -> InputResult) {
        if (!ready || closed.get()) return
        if (cost > LIMIT) return rejected()
        if (pendingBytes.addAndGet(cost) > LIMIT || !dispatch {
                try {
                    when (action(it)) {
                        InputResult.BUSY, InputResult.TOO_LARGE -> rejected()
                        else -> Unit
                    }
                } finally { pendingBytes.addAndGet(-cost) }
            }) {
            pendingBytes.addAndGet(-cost)
            rejected()
        }
    }

    fun send(input: VtInput, count: Int = 1, token: ULong? = null, mode: Long = 0) {
        val cost = if (input is VtInput.Paste) input.text.toByteArray().size else 1
        enqueue(cost) { it.send(input, count.toUInt(), token, mode, null) }
    }
    override fun write(data: ByteArray, offset: Int, count: Int) {
        if (!ready) return
        if (count > LIMIT) return rejected()
        val copy = data.copyOfRange(offset, offset + count)
        enqueue(count) { it.literal(copy, false) }
    }
    fun submit(text: String, enter: Boolean) {
        val bytes = text.encodeToByteArray()
        enqueue(bytes.size + if (enter) 1 else 0) { it.literal(bytes, enter) }
    }

    suspend fun insert(text: String, expected: TerminalContext?): Boolean = coroutineScope {
        if (!ready) return@coroutineScope false
        val result = CompletableDeferred<Boolean>()
        if (!dispatch { terminal ->
                // The receipt belongs to the upload. Cancellation drops the native
                // receiver so the writer can reject an insertion still in its FIFO.
                if (isActive && result.isActive) launch(Dispatchers.Default, start = CoroutineStart.UNDISPATCHED) {
                    val accepted = runCatching {
                        terminal.send(VtInput.Paste(text), 1u, null, 0, expected) == InputResult.ACCEPTED
                    }.getOrDefault(false)
                    result.complete(accepted)
                }
            }) return@coroutineScope false
        try {
            kotlinx.coroutines.selects.select {
                result.onAwait { it }
                done.onAwait { false }
            }
        } finally {
            result.cancel()
            coroutineContext.cancelChildren()
        }
    }

    override fun updateSize(columns: Int, rows: Int, cellWidthPixels: Int, cellHeightPixels: Int) = Unit
    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        ready = false
        attempt.cancel()
        synchronized(pendingControl) {
            pendingControl.clear()
            commands.close()
        }
        done.complete(Unit)
        handle?.let { terminal ->
            bridge.scope.launch {
                try { terminal.stop() } catch (_: IllegalStateException) { /* Already disposed. */ }
            }
        }
    }

    private companion object { const val LIMIT = 1 shl 20 }
}
