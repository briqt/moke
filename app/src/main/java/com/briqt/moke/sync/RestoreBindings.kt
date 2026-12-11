package com.briqt.moke.sync

import com.briqt.moke.core.uniffi.RestoreAuthType
import com.briqt.moke.core.uniffi.RestoreHost
import com.briqt.moke.core.uniffi.RestoreHostProtocol
import com.briqt.moke.core.uniffi.RestoreKey
import com.briqt.moke.core.uniffi.RestoreNetwork
import com.briqt.moke.core.uniffi.RestoreNetworkKind
import com.briqt.moke.core.uniffi.RestoreProxyType
import com.briqt.moke.core.uniffi.RestoreSessionPersistence
import com.briqt.moke.core.uniffi.RestoreTelnetBackspace
import com.briqt.moke.core.uniffi.RestoreTelnetCharset
import com.briqt.moke.data.AuthType
import com.briqt.moke.data.Host
import com.briqt.moke.data.HostProtocol
import com.briqt.moke.data.KeyEntry
import com.briqt.moke.data.NetworkEntry
import com.briqt.moke.data.NetworkKind
import com.briqt.moke.data.ProxyType
import com.briqt.moke.data.SessionPersistence
import com.briqt.moke.data.TelnetBackspace
import com.briqt.moke.data.TelnetCharset

internal fun KeyEntry.toCore() = RestoreKey(
    id = id,
    name = name,
    privateKeyPem = privateKeyPem,
    passphrase = passphrase,
    publicKey = publicKey,
    fingerprint = fingerprint,
    algorithmLabel = algorithmLabel,
    createdAt = createdAt,
)

internal fun RestoreKey.toApp() = KeyEntry(
    id = id,
    name = name,
    privateKeyPem = privateKeyPem,
    passphrase = passphrase,
    publicKey = publicKey,
    fingerprint = fingerprint,
    algorithmLabel = algorithmLabel,
    createdAt = createdAt,
)

internal fun NetworkEntry.toCore() = RestoreNetwork(
    id = id,
    name = name,
    kind = RestoreNetworkKind.valueOf(kind.name),
    revision = revision,
    controlUrl = controlUrl,
    deviceName = deviceName,
    proxyType = RestoreProxyType.valueOf(proxyType.name),
    proxyHost = proxyHost,
    proxyPort = proxyPort,
    username = username,
    password = password,
    extraCaPem = extraCaPem,
)

internal fun RestoreNetwork.toApp() = NetworkEntry(
    id = id,
    name = name,
    kind = NetworkKind.valueOf(kind.name),
    revision = revision,
    controlUrl = controlUrl,
    deviceName = deviceName,
    proxyType = ProxyType.valueOf(proxyType.name),
    proxyHost = proxyHost,
    proxyPort = proxyPort,
    username = username,
    password = password,
    extraCaPem = extraCaPem,
)

internal fun Host.toCore() = RestoreHost(
    id = id,
    label = label,
    hostProtocol = RestoreHostProtocol.valueOf(hostProtocol.name),
    host = host,
    port = port,
    username = username,
    authType = RestoreAuthType.valueOf(authType.name),
    password = password,
    keyId = keyId,
    privateKeyPem = privateKeyPem,
    passphrase = passphrase,
    useMosh = useMosh,
    jumpHostId = jumpHostId,
    networkId = networkId,
    startupCommand = startupCommand,
    loginCommand = loginCommand,
    group = group,
    lastConnectedAt = lastConnectedAt,
    persistence = RestoreSessionPersistence.valueOf(persistence.name),
    tmuxSessionName = tmuxSessionName,
    forwardPorts = forwardPorts,
    tmuxTargetStamp = tmuxTargetStamp,
    telnetCharset = when (telnetCharset) {
        TelnetCharset.UTF_8 -> RestoreTelnetCharset.UTF8
        TelnetCharset.GB18030 -> RestoreTelnetCharset.GB18030
    },
    telnetBackspace = RestoreTelnetBackspace.valueOf(telnetBackspace.name),
)

internal fun RestoreHost.toApp() = Host(
    id = id,
    label = label,
    hostProtocol = HostProtocol.valueOf(hostProtocol.name),
    host = host,
    port = port,
    username = username,
    authType = AuthType.valueOf(authType.name),
    password = password,
    keyId = keyId,
    privateKeyPem = privateKeyPem,
    passphrase = passphrase,
    useMosh = useMosh,
    jumpHostId = jumpHostId,
    networkId = networkId,
    startupCommand = startupCommand,
    loginCommand = loginCommand,
    group = group,
    lastConnectedAt = lastConnectedAt,
    persistence = SessionPersistence.valueOf(persistence.name),
    tmuxSessionName = tmuxSessionName,
    forwardPorts = forwardPorts,
    tmuxTargetStamp = tmuxTargetStamp,
    telnetCharset = when (telnetCharset) {
        RestoreTelnetCharset.UTF8 -> TelnetCharset.UTF_8
        RestoreTelnetCharset.GB18030 -> TelnetCharset.GB18030
    },
    telnetBackspace = TelnetBackspace.valueOf(telnetBackspace.name),
)
