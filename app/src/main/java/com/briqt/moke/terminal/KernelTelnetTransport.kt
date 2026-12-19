package com.briqt.moke.terminal

import android.content.Context
import com.briqt.moke.MokeApplication
import com.briqt.moke.R
import com.briqt.moke.core.uniffi.*
import com.briqt.moke.data.ConnectionAccess
import com.briqt.moke.data.HostSummary
import com.briqt.moke.data.NetworkSummary
import com.briqt.moke.data.TelnetBackspace
import com.briqt.moke.data.TelnetCharset
import com.briqt.moke.localized
import com.briqt.moke.net.NetworkRecovery
import com.termux.terminal.TerminalSession

/** Settings a Telnet session applies at once, also while it is connecting. */
interface TelnetControls {
    fun setCharset(charset: TelnetCharset)
    fun setBackspace(backspace: TelnetBackspace)
}

/** A Telnet terminal served by the kernel. It never joins the multiplexer and lends no connection. */
internal class KernelTelnetTransport(
    host: HostSummary,
    context: Context,
    jumpHost: HostSummary? = null,
    network: NetworkSummary? = null,
    onRecovery: (NetworkRecovery) -> Unit = {},
    private val suppressLogin: Boolean = false,
    access: ConnectionAccess = (context.applicationContext as MokeApplication).connectionAccess,
    expectedEpoch: Long? = null,
) : KernelTransport(host, context, jumpHost, network, onRecovery, access, expectedEpoch), TelnetControls {
    @Volatile private var charset = host.telnetCharset
    @Volatile private var backspace = host.telnetBackspace
    override val reportsTmux = false

    override suspend fun open(kernel: Kernel, op: OperationId, seed: KernelSeed): Admission =
        kernel.openTelnet(op, TelnetOpen(seed.id, seed.target, seed.epoch, suppressLogin, seed.text, seed.size,
            seed.cursor, seed.colors, charset.ffi(), backspace.ffi()))

    override fun text(): TerminalText {
        val target = if (host.port != 23) "${host.host}:${host.port}" else host.host
        val connecting = listOfNotNull(
            app.localized(R.string.telnet_connecting, target),
            jumpHost?.let { app.localized(R.string.ssh_via_jump, it.host) },
            network?.let { app.localized(R.string.net_via, it.name) },
        ).joinToString("\r\n")
        val status = TerminalSession.statusText
        val connection = mapOf(
            "Timeout" to R.string.net_err_timeout, "Refused" to R.string.net_err_target_refused,
            "Unreachable" to R.string.net_err_target_unreachable, "UnknownHost" to R.string.ssh_unknown_host,
        )
        // Only a jump host fails as a secure shell.
        val jump = if (jumpHost == null) emptyMap() else mapOf(
            "Auth" to R.string.ssh_auth_failed, "Protocol" to R.string.ssh_protocol_error,
            "Reset" to R.string.ssh_connection_reset,
            "Cancelled" to R.string.tailscale_ssh_auth_cancelled,
            "TimedOut" to R.string.tailscale_ssh_auth_timed_out,
            "Rejected" to R.string.tailscale_ssh_auth_rejected,
        )
        val errors = (connection + jump).mapValues { status.connectFailed(app.localized(it.value)) }
        return TerminalText(connecting, status.connectFailed(app.localized(R.string.session_connect_failed)), errors,
            app.localized(R.string.telnet_connection_lost, app.localized(R.string.telnet_connection_closed)),
            status.sessionEnded(0), status.sessionEnded(1), "", "", "")
    }

    override fun setCharset(charset: TelnetCharset) {
        this.charset = charset
        configure()
    }

    override fun setBackspace(backspace: TelnetBackspace) {
        this.backspace = backspace
        configure()
    }

    // The session takes the latest choice, also while connecting. Before admission, open() carries it.
    private fun configure() = control(ScreenCommand.LINK) { it.telnetCoding(charset.ffi(), backspace.ffi()) }
}

private fun TelnetCharset.ffi() = when (this) {
    TelnetCharset.UTF_8 -> FfiTelnetCharset.UTF8
    TelnetCharset.GB18030 -> FfiTelnetCharset.GB18030
}

private fun TelnetBackspace.ffi() = when (this) {
    TelnetBackspace.DEL -> FfiTelnetBackspace.DEL
    TelnetBackspace.CTRL_H -> FfiTelnetBackspace.CTRL_H
}
