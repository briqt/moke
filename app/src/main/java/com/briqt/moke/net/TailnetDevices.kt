package com.briqt.moke.net

import com.briqt.moke.data.AuthType
import com.briqt.moke.data.Host

/** A visible peer, not a promise that its SSH service or a particular account is accessible. */
data class TailnetDevice(
    val id: String,
    val hostname: String,
    val dnsName: String,
    val ips: List<String>,
    val os: String,
    val online: Boolean,
    val tailscaleSsh: Boolean,
) {
    val address: String get() = dnsName.trimEnd('.').ifBlank { ips.firstOrNull().orEmpty() }
    val name: String get() = hostname.ifBlank { dnsName.trimEnd('.').substringBefore('.') }.ifBlank { address }
}

internal fun filterTailnetDevices(devices: List<TailnetDevice>, query: String): List<TailnetDevice> {
    val needle = query.trim()
    if (needle.isEmpty()) return devices
    return devices.filter { device ->
        listOf(device.hostname, device.dnsName, device.os).any { it.contains(needle, ignoreCase = true) } ||
            device.ips.any { it.contains(needle, ignoreCase = true) }
    }
}

/** Selecting a peer changes the draft only; credentials and the system username are never inferred. */
internal fun selectTailnetDevice(
    draft: Host,
    networkId: String,
    device: TailnetDevice,
    newHost: Boolean,
    automaticLabel: String?,
    authenticationChosen: Boolean,
): Host {
    require(device.address.isNotBlank())
    val suggestSsh = !draft.isTelnet && newHost && !authenticationChosen && draft.password.isEmpty() &&
        draft.keyId.isBlank() && draft.privateKeyPem.isBlank() && device.tailscaleSsh
    return draft.copy(
        networkId = networkId,
        host = device.address,
        label = if (draft.label.isBlank() || draft.label == automaticLabel) device.name else draft.label,
        port = if (suggestSsh) 22 else draft.port,
        authType = if (suggestSsh) AuthType.TAILSCALE_SSH else draft.authType,
    )
}
