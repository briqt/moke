package com.briqt.moke.terminal

import android.content.Context
import android.os.SystemClock
import android.widget.Toast
import com.briqt.moke.MokeApplication
import com.briqt.moke.R
import com.briqt.moke.core.uniffi.*
import com.briqt.moke.localized
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Pending kinds of screen and link commands; a newer command of a kind replaces an older one under pressure. */
internal enum class ScreenCommand { CONTEXT, DETACH, READ, RESIZE, RESET, PALETTE, CURSOR, LINK }
private typealias TerminalCommand = suspend (TerminalHandle) -> Unit

/** What every kernel terminal needs, independent of its link. */
internal class KernelSeed(
    val id: String,
    val text: TerminalText,
    val size: VtSize,
    val cursor: UByte,
    val colors: List<Int>,
)

/** The kernel answered an admission with [decision] instead of accepting it. */
internal class NotAdmitted(val decision: Admission) : IllegalStateException("terminal not admitted: $decision")

/**
 * A terminal the kernel serves: its screen projection, command pump and input, whatever its link. Only the
 * application owns this adapter. The view can detach at any time.
 */
internal abstract class KernelTerminal(context: Context) {
    private val appContext = context.applicationContext
    protected val app: MokeApplication by lazy { appContext as MokeApplication }
    protected val bridge: KernelHost by lazy { app.kernelHost }
    private val closed = AtomicBoolean(false)
    private val started = AtomicBoolean(false)
    private val health = MutableStateFlow<MoshHealth?>(null)
    internal val moshHealth = health.asStateFlow()

    private val programs = MutableStateFlow<ProgramStatus?>(null)
    /** What the programs here report of themselves, or null. Its message is private. */
    internal val program = programs.asStateFlow()
    private val progress = MutableStateFlow<UByte?>(null)
    /** How far a program says its work is, which says nothing of its state. */
    internal val percent = progress.asStateFlow()

    /** Null once nothing of the terminal lasts but its screen. */
    internal fun project(next: TerminalProjection?) {
        synchronized(health) {
            val open = next.takeUnless { closed.get() }
            health.value = open?.mosh
            programs.value = open?.program
            progress.value = open?.percent
        }
    }

    @Volatile private var handle: TerminalHandle? = null
    @Volatile private var admittedRoot: OperationId? = null
    private val admission = CompletableDeferred<OperationId?>()
    @Volatile private var ready = false
    /** The number of the question the server asks to sign in, which what is typed answers, or 0 without one. */
    @Volatile private var question = 0uL
    var registration: Job? = null
    @Volatile var admitted = false
        private set
    internal fun projectedSample(value: ULong) {
        if (!closed.get() && ::engine.isInitialized) engine.sampleChanged(value)
    }
    /** Whether the screen has [value] already, so that nobody has to go to the main thread for it. */
    internal fun sampleTaken(value: ULong) = ::engine.isInitialized && engine.sample >= value
    var onEstablished: (() -> Unit)? = null
    private lateinit var engine: KernelScreen
    protected val screen: KernelScreen get() = engine
    private val commands = Channel<TerminalCommand>(256)
    // A bounded tail for control state under pressure. Later input must not
    // overtake a pending change, even if the consumer just freed a slot.
    private val pendingControl = linkedMapOf<ScreenCommand, TerminalCommand>()
    private val pendingBytes = AtomicInteger()
    private val done = CompletableDeferred<Unit>()
    private val nextWarning = AtomicLong()
    private val barriers = java.util.concurrent.ConcurrentHashMap.newKeySet<CompletableDeferred<Boolean>>()
    /** Set under the command lock once the pump can no longer run; no barrier is queued after it. */
    private var exited = false

    /** The host owner registered with the admission. */
    protected abstract val owner: KernelOwner
    /** Localized lines the kernel shows without asking the view. */
    protected abstract fun text(): TerminalText
    /** Admits the session in the kernel, inside the admission block. */
    protected abstract suspend fun open(kernel: Kernel, op: OperationId, seed: KernelSeed): Admission

    /** Runs the admission, after any registration completed. */
    protected open suspend fun <T> admit(block: suspend (Kernel, OperationId) -> T): T = bridge.submit(owner, block)
    /** The handle and root are published and the terminal is still open; the command pump has not started. */
    protected open suspend fun published(terminal: TerminalHandle) = Unit
    /** Runs on the main thread when the session first reports Ready, before it accepts input. */
    protected open fun onReady(snapshot: TerminalProjection) = Unit
    /** The failure behind a negative display code, read before the end is reported. */
    protected open suspend fun failureOf(snapshot: TerminalProjection, terminal: TerminalHandle): Throwable? = null
    /** Runs on the main thread once the session ends, after the owner is cancelled and before the session hears of it. */
    protected open fun ended(snapshot: TerminalProjection, failure: Throwable?) = Unit
    /** Runs on the main thread when starting failed before the terminal was closed, including a refused admission. */
    protected open fun failed(session: HostTerminalSession, failure: Throwable) = session.onEngineFailure()
    /** Runs when the terminal closes and again once its handle is released; it must tolerate both. */
    protected open fun released() = Unit

    /** The admitted root while the terminal is open. */
    internal val root: OperationId? get() = admittedRoot?.takeIf { !closed.get() }
    /** The root as soon as the kernel admitted the terminal, or null if it closes or fails before that. */
    internal suspend fun admitted(): OperationId? = admission.await()
    /** The server that what is shown comes from, once the terminal is ready, also after its end; null if it never was, or has none. */
    internal suspend fun server(): HostKeys? = admitted()?.let { terminalServer(it) }
    /** The live handle, until it is released. */
    protected val currentHandle: TerminalHandle? get() = handle
    /** The live handle while the session accepts work. */
    protected fun usableHandle(): TerminalHandle? = handle?.takeIf { usable }
    /** Whether input reaches the session now; anything sent before or after that is dropped. */
    internal open val usable: Boolean get() = (ready || question != 0uL) && !closed.get()

    /** Creates the screen [session] shows, before [start]. */
    open fun create(session: HostTerminalSession, controller: TerminalController, size: VtSize): KernelScreen =
        KernelScreen(this, session, controller, size).also { engine = it }

    /** Connects and serves [session] until this closes, reporting its end there. Only the first call counts. */
    open fun start(session: HostTerminalSession) {
        if (closed.get() || !started.compareAndSet(false, true)) return
        val seed = KernelSeed(engine.id, text(), engine.size, engine.cursor(), TerminalPalette.snapshot())
        bridge.scope.launch {
            var root: OperationId? = null
            var commandPump: Job? = null
            try {
                registration?.let {
                    it.join()
                    check(!it.isCancelled)
                    if (closed.get()) return@launch
                }
                val terminal = admit { kernel, op ->
                    val decision = open(kernel, op, seed)
                    if (decision != Admission.ACCEPTED) throw NotAdmitted(decision)
                    admitted = true
                    checkNotNull(kernel.terminal(op)).also {
                        root = op
                        admittedRoot = op
                        admission.complete(op)
                    }
                }
                handle = terminal
                if (closed.get()) return@launch
                published(terminal)
                commandPump = launch { runPump(terminal) }
                var after = 0uL
                var over = false
                while (!closed.get()) {
                    val snapshot = try {
                        terminal.next(after)
                    } catch (_: KernelException.Stopped) {
                        withContext(Dispatchers.Main.immediate) { if (!over) withdrawn(session) }
                        break
                    }
                    after = snapshot.through
                    val failure = if (snapshot.displayCode < 0) failureOf(snapshot, terminal) else null
                    withContext(Dispatchers.Main.immediate) {
                        if (closed.get()) return@withContext
                        if (!over && !ready && snapshot.established) {
                            onReady(snapshot)
                            ready = true
                            onEstablished?.invoke()
                        }
                        if (question != snapshot.question) {
                            question = snapshot.question
                            session.onOtherQuestion(asked = question != 0uL)
                        }
                        engine.project(terminal, snapshot)
                        if (!over && (snapshot.update.eof || snapshot.stage == Stage.ENGINE_FAULT)) {
                            over = true
                            ready = false
                            owner.cancel()
                            ended(snapshot, failure)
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
                    if (!closed.get()) failed(session, failure)
                }
            } finally {
                project(null)
                ready = false
                commandPump?.cancel()
                exit()
                withContext(NonCancellable) {
                    root?.let { bridge.dispose(it) }
                    handle?.close()
                    handle = null
                    admittedRoot = null
                    admission.complete(null)
                }
                released()
            }
        }
    }

    /**
     * The kernel ended [session] by itself, as when the network it uses is retired. That is an ordinary end, even
     * though no last projection tells of it; the host closes the session as soon as it hears why.
     */
    private fun withdrawn(session: HostTerminalSession) {
        if (closed.get()) return
        val code = if (ready) 1 else -1
        ready = false
        project(null)
        owner.cancel()
        session.onProjectedEnd(code)
    }

    private suspend fun runPump(terminal: TerminalHandle) {
        try {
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
        } finally {
            // The pump ends with its terminal, and so does every barrier it did not reach.
            exit()
        }
    }

    /** The pump will not run again: later barriers are refused and every queued one fails. */
    private fun exit() {
        synchronized(pendingControl) { exited = true }
        failBarriers()
    }

    /**
     * Queues a barrier behind every command queued so far, under the rules of [dispatch]. It resolves true
     * once the pump reached it and false when the pump or the terminal ends first. Null when it cannot be
     * queued.
     */
    internal fun barrier(): Deferred<Boolean>? {
        val gate = CompletableDeferred<Boolean>()
        val queued = synchronized(pendingControl) {
            if (exited) return null
            barriers.add(gate)
            (!closed.get() && pendingControl.isEmpty() && commands.trySend { barriers.remove(gate); gate.complete(true) }.isSuccess)
                .also { if (!it) barriers.remove(gate) }
        }
        if (!queued) return null
        if (closed.get()) failBarriers()
        return gate
    }

    private fun failBarriers() {
        for (gate in barriers) {
            barriers.remove(gate)
            gate.complete(false)
        }
    }

    fun dispatch(action: TerminalCommand): Boolean = synchronized(pendingControl) {
        !closed.get() && pendingControl.isEmpty() && commands.trySend(action).isSuccess
    }

    open fun control(kind: ScreenCommand, action: TerminalCommand) = synchronized(pendingControl) {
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

    /** [refused] is called if it does not get to the program. [action] also gets the question that is on show now. The kernel drops input for one that is over by then. */
    private fun enqueue(cost: Int, refused: () -> Unit = {}, action: suspend (TerminalHandle, ULong) -> InputResult) {
        val asked = question
        if (!usable) return refused()
        if (cost > LIMIT) { rejected(); return refused() }
        if (pendingBytes.addAndGet(cost) > LIMIT || !dispatch {
                var result: InputResult? = null
                try {
                    result = action(it, asked)
                    if (result == InputResult.BUSY || result == InputResult.TOO_LARGE) rejected()
                } finally {
                    pendingBytes.addAndGet(-cost)
                    if (result != InputResult.ACCEPTED) refused()
                }
            }) {
            pendingBytes.addAndGet(-cost)
            rejected()
            refused()
        }
    }

    internal open fun send(input: VtInput, count: Int = 1, token: ULong? = null, mode: Long = 0) {
        val cost = if (input is VtInput.Paste) input.text.toByteArray().size else 1
        enqueue(cost) { terminal, asked -> terminal.send(input, count.toUInt(), token, mode, null, asked) }
    }
    /** Sends [text] as it is, without waiting. */
    internal open fun write(text: String) {
        val bytes = text.encodeToByteArray()
        enqueue(bytes.size) { terminal, asked -> terminal.literal(bytes, false, asked) }
    }
    /** Sends [text] as one. [refused] is called on the main thread if it was not taken: there is no connection, or it is too much. */
    internal open fun submit(text: String, enter: Boolean, refused: () -> Unit = {}) {
        val bytes = text.encodeToByteArray()
        enqueue(bytes.size + if (enter) 1 else 0, { bridge.scope.launch(Dispatchers.Main.immediate) { refused() } }) { terminal, asked -> terminal.literal(bytes, enter, asked) }
    }

    internal open suspend fun insert(text: String, expected: TerminalContext?): Boolean = coroutineScope {
        if (!ready) return@coroutineScope false
        val result = CompletableDeferred<Boolean>()
        if (!dispatch { terminal ->
                // The receipt belongs to the upload. Cancellation drops the native
                // receiver so the writer can reject an insertion still in its FIFO.
                if (isActive && result.isActive) launch(Dispatchers.Default, start = CoroutineStart.UNDISPATCHED) {
                    val accepted = runCatching {
                        terminal.send(VtInput.Paste(text), 1u, null, 0, expected, 0uL) == InputResult.ACCEPTED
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

    /** Ends the terminal and releases what it holds. Calls after the first do nothing. */
    fun close() {
        if (!closed.compareAndSet(false, true)) return
        project(null)
        ready = false
        owner.cancel()
        synchronized(pendingControl) {
            pendingControl.clear()
            commands.close()
        }
        done.complete(Unit)
        failBarriers()
        handle?.let { terminal ->
            bridge.scope.launch {
                try { terminal.stop() } catch (_: IllegalStateException) { /* Already disposed. */ }
            }
        }
        admittedRoot = null
        admission.complete(null)
        released()
    }

    private companion object { const val LIMIT = 1 shl 20 }
}
