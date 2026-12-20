package com.briqt.moke.terminal

import com.briqt.moke.data.AuthType
import com.briqt.moke.data.HostSummary
import com.briqt.moke.data.NetworkKind
import com.briqt.moke.data.NetworkSummary

internal fun KnownHosts.awaitsTrust(host: HostSummary, network: NetworkSummary?): Boolean =
    !HostKeyPrompt.autoTrust && stored(KnownHosts.idOf(host.host, host.port, network?.id)) == null

/** Network-managed authentication requires the first hop on the selected network's SSH port. */
internal fun validTailscaleSshRoute(host: HostSummary, jump: HostSummary?, network: NetworkSummary?): Boolean {
    fun firstHop(h: HostSummary): Boolean = h.port == 22 && h.jumpHostId.isBlank() &&
        network?.kind == NetworkKind.TAILSCALE && h.networkId.isNotBlank() && network.id == h.networkId
    return (host.authType != AuthType.TAILSCALE_SSH || (jump == null && firstHop(host))) &&
        (jump == null || jump.authType != AuthType.TAILSCALE_SSH || firstHop(jump))
}
