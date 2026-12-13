package com.briqt.moke.terminal

import android.content.Context
import com.briqt.moke.MokeApplication
import com.briqt.moke.R
import com.briqt.moke.data.ConnectionBinding
import com.briqt.moke.data.ConnectionAccess
import com.briqt.moke.data.AuthType
import com.briqt.moke.data.HostSummary
import com.briqt.moke.data.NetworkSummary
import com.briqt.moke.data.NetworkKind
import com.briqt.moke.localized
import java.io.IOException

/** Native SSH connections share route checks, credentials and host trust with control sessions. */
class SshConnector internal constructor(
    context: Context,
    private val access: ConnectionAccess,
    private val onNotice: (String) -> Unit = {},
) {
    constructor(context: Context, onNotice: (String) -> Unit = {}) : this(
        context, (context.applicationContext as MokeApplication).connectionAccess, onNotice,
    )

    private val appContext = context.applicationContext
    private val knownHosts = (appContext as? MokeApplication)?.knownHosts ?: KnownHosts(appContext)

    internal fun connect(
        binding: ConnectionBinding,
        dialHost: String? = null,
        authOwner: TailscaleSshAuth.Owner? = null,
        heartbeat: Boolean = false,
    ): RustSshConnection {
        val (host, jump, network) = binding.route
        if (!validTailscaleSshRoute(host, jump, network)) {
            throw IOException(appContext.localized(R.string.tailscale_ssh_auth_invalid_route))
        }
        check(!host.isTelnet)
        val direct = network.takeIf { jump == null }
        val trustWait = knownHosts.awaitsTrust(host, direct) || (jump != null && knownHosts.awaitsTrust(jump, network))
        return RustSshHooks(appContext, access, binding, knownHosts, onNotice)
            .connect(dialHost.takeIf { direct != null }, trustWait, authOwner, heartbeat)
    }

    internal class DirectTunnel(
        val channel: RustDirectStream,
        private val jump: RustSshConnection,
    ) : AutoCloseable {
        override fun close() {
            try {
                channel.close()
            } finally {
                jump.close()
            }
        }
    }

    /** Authenticate only the SSH hop, keeping the original Telnet binding for every route check. */
    internal fun openDirectTunnel(
        binding: ConnectionBinding,
        authOwner: TailscaleSshAuth.Owner,
    ): DirectTunnel {
        val (target, jump, network) = binding.route
        require(target.isTelnet && jump != null && !jump.isTelnet)
        if (!validTailscaleSshRoute(jump, null, network)) {
            throw IOException(appContext.localized(R.string.tailscale_ssh_auth_invalid_route))
        }
        val connection = RustSshHooks(appContext, access, binding, knownHosts, onNotice)
            .connect(null, knownHosts.awaitsTrust(jump, network), authOwner, heartbeat = true)
        // Cover the interval between authentication and publishing the open tunnel.
        val release = authOwner.onCancel(connection::close)
        try {
            access.check(binding)
            return DirectTunnel(connection.openDirectTcpip(target.host, target.port), connection)
        } catch (failure: Throwable) {
            connection.close()
            throw failure
        } finally {
            release()
        }
    }

    companion object {
        const val CONNECT_TIMEOUT_MS = 15_000
    }
}

internal fun KnownHosts.awaitsTrust(host: HostSummary, network: NetworkSummary?): Boolean =
    !HostKeyPrompt.autoTrust && stored(KnownHosts.idOf(host.host, host.port, network?.id)) == null

/** Tailscale SSH must itself be the first hop, through its selected tailnet, on the SSH service port. */
internal fun validTailscaleSshRoute(host: HostSummary, jump: HostSummary?, network: NetworkSummary?): Boolean {
    fun firstHop(h: HostSummary): Boolean = h.port == 22 && h.jumpHostId.isBlank() &&
        network?.kind == NetworkKind.TAILSCALE && h.networkId.isNotBlank() && network.id == h.networkId
    return (host.authType != AuthType.TAILSCALE_SSH || (jump == null && firstHop(host))) &&
        (jump == null || jump.authType != AuthType.TAILSCALE_SSH || firstHop(jump))
}
