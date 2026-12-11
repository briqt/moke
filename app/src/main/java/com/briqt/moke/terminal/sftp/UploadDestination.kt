package com.briqt.moke.terminal.sftp

import com.briqt.moke.data.Host
import com.briqt.moke.data.NetworkEntry
import com.briqt.moke.data.NetworkKind
import com.briqt.moke.data.ProxyType
import com.briqt.moke.data.Route
import org.json.JSONObject
import java.util.EnumSet
import net.schmizz.sshj.sftp.OpenMode

/** Connection identity captured when a file transfer is requested. */
@ConsistentCopyVisibility
data class UploadDestination private constructor(
    private val host: String,
    private val port: Int,
    private val username: String,
    private val jumpHost: String?,
    private val jumpPort: Int?,
    private val jumpUsername: String?,
    private val networkId: String?,
    private val networkKind: NetworkKind?,
    private val networkRevision: Int?,
    private val proxyHost: String?,
    private val proxyPort: Int?,
    private val proxyType: ProxyType?,
    private val controlUrl: String?,
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("host", host)
        put("port", port)
        put("username", username)
        jumpHost?.let { put("jumpHost", it) }
        jumpPort?.let { put("jumpPort", it) }
        jumpUsername?.let { put("jumpUsername", it) }
        networkId?.let { put("networkId", it) }
        networkKind?.let { put("networkKind", it.name) }
        networkRevision?.let { put("networkRevision", it) }
        proxyHost?.let { put("proxyHost", it) }
        proxyPort?.let { put("proxyPort", it) }
        proxyType?.let { put("proxyType", it.name) }
        controlUrl?.let { put("controlUrl", it) }
    }

    companion object {
        fun fromJson(o: JSONObject): UploadDestination? = runCatching {
            fun string(key: String): String? = if (o.has(key) && !o.isNull(key)) o.getString(key) else null
            fun int(key: String): Int? = if (o.has(key) && !o.isNull(key)) o.getInt(key) else null
            UploadDestination(
                host = requireNotNull(string("host")),
                port = requireNotNull(int("port")),
                username = requireNotNull(string("username")),
                jumpHost = string("jumpHost"),
                jumpPort = int("jumpPort"),
                jumpUsername = string("jumpUsername"),
                networkId = string("networkId"),
                networkKind = string("networkKind")?.let(NetworkKind::valueOf),
                networkRevision = int("networkRevision"),
                proxyHost = string("proxyHost"),
                proxyPort = int("proxyPort"),
                proxyType = string("proxyType")?.let(ProxyType::valueOf),
                controlUrl = string("controlUrl"),
            )
        }.getOrNull()

        fun from(host: Host, jumpHost: Host?, network: NetworkEntry?): UploadDestination = UploadDestination(
            host.host, host.port, host.username, jumpHost?.host, jumpHost?.port, jumpHost?.username,
            network?.id, network?.kind, network?.revision,
            network?.takeIf { it.kind == NetworkKind.PROXY }?.proxyHost,
            network?.takeIf { it.kind == NetworkKind.PROXY }?.proxyPort,
            network?.takeIf { it.kind == NetworkKind.PROXY }?.proxyType,
            network?.takeIf { it.kind == NetworkKind.TAILSCALE }?.controlUrl,
        )
    }
    fun matches(route: Route.Ok): Boolean = this == from(route.host, route.jump, route.network)
}

internal fun uploadDestinationMatches(destination: UploadDestination?, route: Route.Ok): Boolean =
    destination?.matches(route) == true

/** Upload metadata is a basename, never an absolute/relative path supplied by a document provider. */
fun validUploadName(name: String): Boolean = name.isNotEmpty() && name != "." && name != ".." && '/' !in name && '\u0000' !in name

internal fun uploadOpenModes(offset: Long, allowOverwrite: Boolean): EnumSet<OpenMode> = when {
    offset > 0 -> EnumSet.of(OpenMode.WRITE)
    allowOverwrite -> EnumSet.of(OpenMode.WRITE, OpenMode.CREAT, OpenMode.TRUNC)
    else -> EnumSet.of(OpenMode.WRITE, OpenMode.CREAT, OpenMode.EXCL)
}
