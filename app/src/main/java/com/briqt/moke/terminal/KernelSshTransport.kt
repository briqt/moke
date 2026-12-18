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

internal fun Context.sshDisconnectText(reason: String?): String {
    val reset = localized(R.string.ssh_connection_reset)
    return if (reason.isNullOrBlank() || reason == reset) reset else localized(R.string.ssh_connection_lost, reason)
}

internal enum class ScreenCommand { CONTEXT, DETACH, RESIZE, RESET, PALETTE, CURSOR }
private typealias TerminalCommand = suspend (TerminalHandle) -> Unit

/** Only the application owns this adapter. The view can detach at any time. */
internal class KernelSshTransport(
    private val host: HostSummary,
    context: Context,
    private val jumpHost: HostSummary? = null,
    private val network: NetworkSummary? = null,
    private val onRecovery: (NetworkRecovery) -> Unit = {},
    private val startupCommand: String? = null,
    private val observerNonce: String? = null,
    private val observeDefaultShell: Boolean = false,
    private val suppressLogin: Boolean = false,
    private val access: ConnectionAccess = (context.applicationContext as MokeApplication).connectionAccess,
    expectedEpoch: Long? = null,
) : TerminalTransport, TerminalEngine.Factory, ForwardCapable, TmuxConnection, TerminalObserver {
    private val app = context.applicationContext as MokeApplication
    private val bridge = app.kernelHost
    private val binding = access.bind(Route.Ok(host, jumpHost, network), expectedEpoch)
    private val closed = AtomicBoolean(false)
    private val started = AtomicBoolean(false)
    private val attempt = HostAttempt(app, access, binding) { cancelAuthentication() }
    internal val authenticationOwner get() = attempt.owner
    @Volatile private var handle: TerminalHandle? = null
    @Volatile private var ready = false
    @Volatile override var tmuxNonce: String? = null
        private set
    @Volatile override var tmuxObserverCapability: TmuxObserverCapability? = null
        private set
    override val tmuxOwnerRequired = false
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

    override fun create(events: TerminalOutput, columns: Int, rows: Int, cellWidth: Int, cellHeight: Int,
                        transcriptRows: Int?, client: TerminalSessionClient): TerminalEngine {
        val session = events as TerminalSession
        engine = KernelScreen(this, session, client, VtSize(columns, rows, cellWidth, cellHeight))
        return engine
    }

    override fun encodeBeforeSize(codePoint: Int, physical: Boolean, control: Boolean, alt: Boolean,
                                  destination: ByteArray): Int = 0

    private fun text(): TerminalText {
        val target = buildString {
            if (host.username.isNotBlank()) append(host.username).append('@')
            append(host.host)
            if (host.port != 22) append(':').append(host.port)
        }
        val connecting = listOfNotNull(
            app.localized(R.string.ssh_connecting, target),
            jumpHost?.let { app.localized(R.string.ssh_via_jump, it.host) },
            network?.let { app.localized(R.string.net_via, it.name) },
        ).joinToString("\r\n")
        val status = TerminalSession.statusText
        val errors = mapOf(
            "Auth" to R.string.ssh_auth_failed, "Protocol" to R.string.ssh_protocol_error,
            "Timeout" to R.string.net_err_timeout, "Refused" to R.string.net_err_target_refused,
            "Unreachable" to R.string.net_err_target_unreachable, "Reset" to R.string.ssh_connection_reset,
            "UnknownHost" to R.string.ssh_unknown_host,
            "Cancelled" to R.string.tailscale_ssh_auth_cancelled,
            "TimedOut" to R.string.tailscale_ssh_auth_timed_out,
            "Rejected" to R.string.tailscale_ssh_auth_rejected,
        ).mapValues { status.connectFailed(app.localized(it.value)) }
        return TerminalText(connecting, status.connectFailed(app.localized(R.string.session_connect_failed)), errors, app.sshDisconnectText(null),
            status.sessionEnded(0), status.sessionEnded(1),
            com.briqt.moke.LocaleManager.localizedContext(app).getString(R.string.startup_command_exited)
                .replace("%1\$s", "{command}").replace("%2\$d", "{code}"))
    }

    override fun start(session: TerminalSession, columns: Int, rows: Int, cellWidthPixels: Int, cellHeightPixels: Int) {
        if (closed.get() || !started.compareAndSet(false, true)) return
        val spec = TerminalOpen(engine.id, EffectiveTarget(host.routeSpec(), jumpHost?.routeSpec(), network?.routeSpec()),
            binding.networkEpoch.toULong(), startupCommand, observerNonce, observeDefaultShell, suppressLogin, text(),
            engine.size, engine.cursor(), TerminalColors.COLOR_SCHEME.mDefaultColors.toList())
        bridge.scope.launch {
            var root: OperationId? = null
            var commandPump: Job? = null
            try {
                registration?.let {
                    it.join()
                    check(!it.isCancelled)
                    if (closed.get()) return@launch
                }
                val terminal = bridge.submit(attempt) { kernel, op ->
                    val decision = kernel.openTerminal(op, spec)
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
                        runCatching { terminal.failure() }.exceptionOrNull()?.let {
                            if (it is SshException) RustSshHooks(app, access, binding, app.knownHosts) {}.translate(it) else it
                        } else null
                    withContext(Dispatchers.Main.immediate) {
                        if (closed.get()) return@withContext
                        if (!ended && !ready && snapshot.established) {
                            tmuxNonce = snapshot.nonce
                            tmuxObserverCapability = when (snapshot.capability) {
                                TmuxCapability.SUPPORTED -> TmuxObserverCapability.Supported
                                TmuxCapability.UNSUPPORTED -> TmuxObserverCapability.Unsupported
                                TmuxCapability.FAILURE -> TmuxObserverCapability.Failure
                                null -> null
                            }
                            ready = true
                            onEstablished?.invoke()
                        }
                        engine.project(terminal, snapshot)
                        if (!ended && (snapshot.update.eof || snapshot.stage == Stage.ENGINE_FAULT)) {
                            ended = true
                            ready = false
                            attempt.cancel()
                            failure?.networkRecovery()?.let(onRecovery)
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

    override fun acquireForwardClient(): ForwardClient? =
        handle?.takeIf { ready && !closed.get() }?.let { KernelForward(it, bridge.scope) { ready && !closed.get() } }
    override fun releaseForwardClient(client: ForwardClient) { (client as KernelForward).release() }
    override suspend fun observe(step: TmuxStep, plan: TmuxReadPlan): String? =
        handle?.takeIf { ready && !closed.get() }?.observe(step.scope, plan)

    // Claim already transferred execution to the operation. It owns its connection until the reply.
    override fun execTmuxOperation(command: String): String? =
        runCatching { execTmuxOwned(SshConnector(app, access), binding, command) }.getOrNull()

    private companion object { const val LIMIT = 1 shl 20 }
}
