package com.briqt.moke.terminal

import android.content.Context
import com.briqt.moke.MokeApplication
import com.briqt.moke.R
import com.briqt.moke.core.uniffi.*
import com.briqt.moke.data.ConnectionAccess
import com.briqt.moke.data.HostSummary
import com.briqt.moke.data.NetworkSummary
import com.briqt.moke.localized
import com.briqt.moke.net.NetworkRecovery
import com.termux.terminal.TerminalSession
import kotlinx.coroutines.CoroutineScope

internal fun Context.sshDisconnectText(reason: String?): String {
    val reset = localized(R.string.ssh_connection_reset)
    return if (reason.isNullOrBlank() || reason == reset) reset else localized(R.string.ssh_connection_lost, reason)
}

/** A secure shell terminal served by the kernel. */
internal class KernelSshTransport(
    host: HostSummary,
    context: Context,
    jumpHost: HostSummary? = null,
    network: NetworkSummary? = null,
    onRecovery: (NetworkRecovery) -> Unit = {},
    private val startupCommand: String? = null,
    private val observerNonce: String? = null,
    private val observeDefaultShell: Boolean = false,
    private val suppressLogin: Boolean = false,
    access: ConnectionAccess = (context.applicationContext as MokeApplication).connectionAccess,
    expectedEpoch: Long? = null,
    /** Validated remote ports the kernel forwards once the terminal is ready. */
    private val autoForward: List<Int> = emptyList(),
) : KernelTransport(host, context, jumpHost, network, onRecovery, access, expectedEpoch), ForwardCapable, TmuxConnection, KernelForwardSource {
    @Volatile override var tmuxNonce: String? = null
        private set
    @Volatile override var tmuxObserverCapability: TmuxObserverCapability? = null
        private set
    override val tmuxOwnerRequired = false
    override val reportsTmux = true

    override suspend fun open(kernel: Kernel, op: OperationId, seed: KernelSeed): Admission =
        kernel.openTerminal(op, TerminalOpen(seed.id, target, epoch, startupCommand, observerNonce,
            observeDefaultShell, suppressLogin, seed.text, seed.size, seed.cursor, seed.colors,
            autoForward.map { it.toUShort() }))

    override fun text(): TerminalText {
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
                .replace("%1\$s", "{command}").replace("%2\$d", "{code}"), "", "")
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

    override suspend fun forwardSession(): TerminalHandle? = awaitForwardSession()
    override val forwardScope: CoroutineScope get() = bridge.scope
    override fun overflowed(port: Int) = forwardOverflowed(port)

    override fun acquireForwardClient(): ForwardClient? =
        usableHandle()?.let { KernelForward(it, bridge.scope) { usable } }
    override fun releaseForwardClient(client: ForwardClient) { (client as KernelForward).release() }
}
