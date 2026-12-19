package com.briqt.moke.terminal

import android.content.Context
import com.briqt.moke.core.uniffi.*
import com.briqt.moke.data.ConnectionAccess
import com.briqt.moke.data.HostSummary
import com.briqt.moke.data.NetworkSummary
import com.briqt.moke.data.Route
import com.briqt.moke.data.routeSpec
import com.briqt.moke.net.NetworkRecovery
import com.briqt.moke.net.networkRecovery
import com.termux.terminal.TerminalSession
import android.widget.Toast
import com.briqt.moke.R
import com.briqt.moke.localized
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/** Whether the kernel, rather than this host, reports the session's multiplexer Ready and EOF. */
internal val TermSession.tmuxReportedByKernel: Boolean
    get() = (transport as? KernelTransport)?.let { it.admitted && it.reportsTmux } == true

/** A kernel terminal connected to a saved host, bound to its route when created. */
internal abstract class KernelTransport(
    protected val host: HostSummary,
    context: Context,
    protected val jumpHost: HostSummary?,
    protected val network: NetworkSummary?,
    private val onRecovery: (NetworkRecovery) -> Unit,
    protected val access: ConnectionAccess,
    expectedEpoch: Long?,
) : KernelTerminal(context) {
    protected val binding = access.bind(Route.Ok(host, jumpHost, network), expectedEpoch)
    private val attempt = HostAttempt(app, access, binding) { cancelAuthentication() }
    final override val owner: KernelOwner get() = attempt
    internal val authenticationOwner get() = attempt.owner
    internal fun operationAttempt(cancel: () -> Unit) = HostAttempt(app, access, binding, cancel)
    private val cancelledApproval = AtomicBoolean()
    private val forwarding = CompletableDeferred<TerminalHandle?>()

    /** The route this terminal was bound to. */
    protected val target: EffectiveTarget
        get() = EffectiveTarget(host.routeSpec(), jumpHost?.routeSpec(), network?.routeSpec())
    /** The network epoch this terminal was bound to. */
    protected val epoch: ULong get() = binding.networkEpoch.toULong()

    /** Whether the kernel reports this session's multiplexer Ready and EOF once admitted. */
    abstract val reportsTmux: Boolean
    /** Maps a native connection failure to the exception used for recovery advice. A failure the host caught itself takes precedence. */
    protected open fun translate(failure: Throwable): Throwable =
        if (failure is SshException) RustSshHooks(app, access, binding, app.knownHosts) {}.translate(failure) else failure
    /** Runs the admission. A link whose resources outlive the session admits their guard with it. */
    protected open suspend fun <T> admit(attempt: HostAttempt, block: suspend (Kernel, OperationId) -> T): T =
        bridge.submit(attempt, block)
    /** Recovery advice once the session ends, from its final projection and failure. Runs on the main thread. */
    protected open fun recovery(snapshot: TerminalProjection, failure: Throwable?): NetworkRecovery? = failure?.networkRecovery()

    final override suspend fun <T> admit(block: suspend (Kernel, OperationId) -> T): T = admit(attempt, block)

    // The second path for a cancellation that came before the handle; sending it twice is harmless.
    override suspend fun published(terminal: TerminalHandle) {
        if (cancelledApproval.get()) terminal.cancelApproval()
        forwarding.complete(terminal)
    }

    override fun released() {
        forwarding.complete(null)
    }

    /** The admitted session for its forwards, or `null` once the terminal was released first. */
    protected suspend fun awaitForwardSession(): TerminalHandle? = forwarding.await()?.takeIf { it === currentHandle }

    /** Tells the user which automatic forward found no room. */
    protected fun forwardOverflowed(port: Int) {
        bridge.scope.launch(Dispatchers.Main) {
            Toast.makeText(app, app.localized(R.string.fwd_open_failed, port), Toast.LENGTH_LONG).show()
        }
    }

    override suspend fun failureOf(snapshot: TerminalProjection, terminal: TerminalHandle): Throwable? =
        attempt.failure ?: runCatching { terminal.failure() }.exceptionOrNull()?.let(::translate)

    override fun ended(snapshot: TerminalProjection, failure: Throwable?) {
        recovery(snapshot, failure)?.let(onRecovery)
    }

    override fun failed(session: TerminalSession, failure: Throwable) {
        if (cancelledApproval.get()) session.onProjectedEnd(-1) else super.failed(session, failure)
    }

    private fun cancelAuthentication() {
        cancelledApproval.set(true)
        currentHandle?.let { terminal ->
            bridge.scope.launch {
                try { terminal.cancelApproval() } catch (_: KernelException.Closed) { /* Already ended. */ }
            }
        }
    }
}
