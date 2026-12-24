package com.briqt.moke.terminal

import android.content.Context
import android.util.Log
import com.briqt.moke.LocaleManager
import com.briqt.moke.MokeApplication
import com.briqt.moke.R
import com.briqt.moke.core.uniffi.*
import com.briqt.moke.data.ConnectionAccess
import com.briqt.moke.data.HostSummary
import com.briqt.moke.data.NetworkSummary
import com.briqt.moke.localized
import com.briqt.moke.net.NetworkRecovery
import com.briqt.moke.net.RecoveryKind
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/** A mosh terminal served by the kernel. Its resources have a guard that outlives the session. */
internal class KernelMoshTransport(
    host: HostSummary,
    context: Context,
    jumpHost: HostSummary? = null,
    network: NetworkSummary? = null,
    onRecovery: (NetworkRecovery) -> Unit = {},
    private val startupCommand: String? = null,
    private val observerNonce: String? = null,
    private val suppressLogin: Boolean = false,
    access: ConnectionAccess = (context.applicationContext as MokeApplication).connectionAccess,
    expectedEpoch: Long? = null,
    /** Validated remote ports the kernel forwards once the terminal is ready. */
    private val autoForward: List<Int> = emptyList(),
    /** The only server to connect to, for a terminal opened on behalf of another one. */
    private val server: HostKeys? = null,
) : KernelTransport(host, context, jumpHost, network, onRecovery, access, expectedEpoch), TmuxConnection, KernelForwardSource {
    @Volatile override var tmuxNonce: String? = null
        private set
    @Volatile override var tmuxObserverCapability: TmuxObserverCapability? = null
        private set
    override val tmuxOwnerRequired = true
    override val reportsTmux = true

    /** The guard authenticates its own cleanup after the session is gone. */
    private val guardAttempt = HostAttempt(app, access, binding) {}
    @Volatile private var guardRoot: OperationId? = null

    override suspend fun <T> admit(attempt: HostAttempt, block: suspend (Kernel, OperationId) -> T): T =
        bridge.submitGuarded(attempt, guardAttempt) { kernel, op, guard ->
            guardRoot = guard
            block(kernel, op)
        }

    override suspend fun open(kernel: Kernel, op: OperationId, seed: KernelSeed): Admission {
        val guard = checkNotNull(guardRoot)
        // Its datagrams may go straight to the host, past the network bridge that otherwise starts this watch.
        try {
            app.kernelHost.netRequests?.watchPaths()
        } catch (failure: Exception) {
            currentCoroutineContext().ensureActive()
            // The client still leaves a silent path by itself, only later.
            Log.w("moke-terminal", "Network paths are not watched", failure)
        }
        return kernel.openMosh(op, guard, MoshOpen(seed.id, target, epoch, startupCommand, observerNonce,
            suppressLogin, moshText(), seed.text, seed.size, seed.cursor, seed.colors,
            autoForward.map { it.toUShort() }, server))
    }

    private fun template(id: Int, placeholder: String): String =
        LocaleManager.localizedContext(app).getString(id).replace("%1\$d", placeholder).replace("%1\$s", placeholder)

    private fun moshText(): MoshText {
        return MoshText(
            failed = TerminalStatusText.connectFailed(app, "{reason}"),
            serverMissing = app.localized(R.string.mosh_server_missing),
            bootstrapTimeout = app.localized(R.string.mosh_bootstrap_timeout, BOOTSTRAP_TIMEOUT_SECONDS),
            unparsed = app.localized(R.string.mosh_bootstrap_unparsed),
            serverExitStatus = template(R.string.mosh_server_exit_status, "{code}"),
            clientStarting = template(R.string.mosh_client_starting, "{port}"),
        )
    }

    override fun text(): TerminalText {
        val errors = mapOf(
            "Auth" to R.string.ssh_auth_failed, "Protocol" to R.string.ssh_protocol_error,
            "Timeout" to R.string.net_err_timeout, "Refused" to R.string.net_err_target_refused,
            "Unreachable" to R.string.net_err_target_unreachable, "Reset" to R.string.ssh_connection_reset,
            "UnknownHost" to R.string.ssh_unknown_host,
            "Cancelled" to R.string.tailscale_ssh_auth_cancelled,
            "TimedOut" to R.string.tailscale_ssh_auth_timed_out,
            "Rejected" to R.string.tailscale_ssh_auth_rejected,
            "OtherServer" to R.string.session_other_server,
            UNANSWERED to R.string.mosh_no_answer,
        ).mapValues { TerminalStatusText.connectFailed(app, app.localized(it.value)) }
        val connecting = TerminalStatusText.connecting(app,
            TerminalStatusText.connectingTo(app, host.username, host.host, host.port), jumpHost?.host, network?.name)
        return TerminalText(connecting, TerminalStatusText.connectFailed(app, app.localized(R.string.session_connect_failed)), errors,
            app.localized(R.string.mosh_interrupted), TerminalStatusText.sessionEnded(app, 0), TerminalStatusText.sessionEnded(app, 1), "")
    }

    override fun onReady(snapshot: TerminalProjection) {
        tmuxNonce = snapshot.nonce
        tmuxObserverCapability = when (snapshot.capability) {
            TmuxCapability.SUPPORTED -> TmuxObserverCapability.Supported
            TmuxCapability.UNSUPPORTED -> TmuxObserverCapability.Unsupported
            TmuxCapability.FAILURE -> TmuxObserverCapability.Failure
            null -> null
        }
    }

    override fun recovery(snapshot: TerminalProjection, failure: Throwable?): NetworkRecovery? =
        moshRecovery(snapshot.failureKey) ?: super.recovery(snapshot, failure)

    override fun ended(snapshot: TerminalProjection, failure: Throwable?) {
        // The terminal only says that mosh did not start. The key adds the kernel's own word for why.
        if (snapshot.failureKey.startsWith(CLIENT_FAILED)) Log.w("moke-terminal", "mosh did not start: ${snapshot.failureKey}")
        super.ended(snapshot, failure)
    }

    override suspend fun forwardSession(): TerminalHandle? = awaitForwardSession()
    override val forwardScope: CoroutineScope get() = bridge.scope
    override fun overflowed(port: Int) = forwardOverflowed(port)

    private companion object {
        const val BOOTSTRAP_TIMEOUT_SECONDS = 10L
        const val CLIENT_FAILED = "MoshConnectFailed"
    }
}

private const val SERVER_MISSING = "MoshServerMissing"
/** The server started, but its first screen never arrived. */
private const val UNANSWERED = "Unanswered"

/** Secure shell reached the host although mosh never did, so it is offered for this time. Not for a mosh connection that broke later. */
internal fun moshRecovery(failureKey: String): NetworkRecovery? =
    NetworkRecovery(RecoveryKind.USE_SSH).takeIf { failureKey == SERVER_MISSING || failureKey == UNANSWERED }
