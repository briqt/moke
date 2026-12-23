package com.briqt.moke.data

import com.briqt.moke.core.uniffi.controlUrlHasPrivateParts
import com.briqt.moke.core.uniffi.fingerprintNamespace as routeFingerprintNamespace
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

data class HostSummary(
    val id: String,
    val label: String,
    val group: String,
    val hostProtocol: HostProtocol,
    val host: String,
    val port: Int,
    val username: String,
    val authType: AuthType,
    val keyId: String,
    val hasPassword: Boolean,
    val hasInlineKey: Boolean,
    val useMosh: Boolean,
    val jumpHostId: String,
    val networkId: String,
    val persistence: SessionPersistence,
    val tmuxSessionName: String,
    val tmuxTargetStamp: String,
    val forwardPorts: String,
    val lastConnectedAt: Long,
    val telnetCharset: TelnetCharset,
    val telnetBackspace: TelnetBackspace,
) {
    val isTelnet: Boolean get() = hostProtocol == HostProtocol.TELNET

    val displayName: String get() = label.ifBlank {
        when {
            isTelnet -> host
            host.isNotBlank() && username.isNotBlank() -> "$username@$host"
            host.isNotBlank() -> host
            else -> username
        }
    }

    val fingerprintNamespace: String?
        get() = routeFingerprintNamespace(isTelnet, jumpHostId, networkId)

    val protocol: String get() = when {
        isTelnet -> "Telnet"
        useMosh -> "mosh"
        else -> "SSH"
    }

    val connectCommand: String get() = when {
        isTelnet -> "telnet $host" + (if (port != 23) " $port" else "")
        useMosh -> "mosh ${username}@${host}" + (if (port != 22) " --ssh=\"ssh -p $port\"" else "")
        else -> "ssh " + (if (port != 22) "-p $port " else "") + "${username}@${host}"
    }
}

fun Host.summary() = HostSummary(
    id = id,
    label = label,
    group = group,
    hostProtocol = hostProtocol,
    host = host,
    port = port,
    username = username,
    authType = authType,
    keyId = keyId,
    hasPassword = password.isNotEmpty(),
    hasInlineKey = privateKeyPem.isNotBlank(),
    useMosh = useMosh,
    jumpHostId = jumpHostId,
    networkId = networkId,
    persistence = persistence,
    tmuxSessionName = tmuxSessionName,
    tmuxTargetStamp = tmuxTargetStamp,
    forwardPorts = forwardPorts,
    lastConnectedAt = lastConnectedAt,
    telnetCharset = telnetCharset,
    telnetBackspace = telnetBackspace,
)

data class NetworkSummary(
    val id: String,
    val name: String,
    val kind: NetworkKind,
    val revision: Int,
    val controlUrl: String,
    val invalidControl: Boolean,
    val deviceName: String,
    val proxyType: ProxyType,
    val proxyHost: String,
    val proxyPort: Int,
) {
    val isOfficialControl: Boolean get() = kind == NetworkKind.TAILSCALE && controlUrl == NetworkEntry.OFFICIAL_CONTROL_URL
}

fun NetworkEntry.summary(): NetworkSummary {
    val invalid = kind == NetworkKind.TAILSCALE && controlUrlHasPrivateParts(controlUrl)
    return NetworkSummary(id, name, kind, revision, if (invalid || kind != NetworkKind.TAILSCALE) "" else controlUrl,
        invalid, deviceName, proxyType, proxyHost, proxyPort)
}

data class KeySummary(
    val id: String,
    val name: String,
    val available: Boolean,
    val publicKey: String,
    val fingerprint: String,
    val algorithmLabel: String,
    val createdAt: Long,
)

fun KeyEntry.summary() = KeySummary(id, name, privateKeyPem.isNotBlank(), publicKey, fingerprint, algorithmLabel, createdAt)

internal fun <T, R> ListState<T>.project(transform: (T) -> R): ListState<R> = when (this) {
    ListState.Loading -> ListState.Loading
    ListState.Unreadable -> ListState.Unreadable
    is ListState.Ready -> ListState.Ready(items.map(transform))
}

val HostStore.summaries: Flow<ListState<HostSummary>> get() = state.map { it.project(Host::summary) }
val NetworkStore.summaries: Flow<ListState<NetworkSummary>> get() = state.map { it.project(NetworkEntry::summary) }
val KeyStore.summaries: Flow<ListState<KeySummary>> get() = state.map { it.project(KeyEntry::summary) }
