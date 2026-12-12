package com.briqt.moke.terminal.sftp

import com.briqt.moke.core.uniffi.RouteEndpoint
import com.briqt.moke.core.uniffi.RouteNetwork
import com.briqt.moke.core.uniffi.RouteNetworkConfig
import com.briqt.moke.core.uniffi.TransferDestination
import com.briqt.moke.core.uniffi.UploadWrite
import com.briqt.moke.core.uniffi.controlUrlHasPrivateParts
import com.briqt.moke.core.uniffi.transferAuthorized
import com.briqt.moke.core.uniffi.transferDestination
import com.briqt.moke.core.uniffi.uploadWrite
import com.briqt.moke.data.HostSummary
import com.briqt.moke.data.NetworkKind
import com.briqt.moke.data.NetworkSummary
import com.briqt.moke.data.ProxyType
import com.briqt.moke.data.Route
import com.briqt.moke.data.routeEndpoint
import com.briqt.moke.data.routeSpec
import java.util.EnumSet
import net.schmizz.sshj.sftp.OpenMode
import org.json.JSONObject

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
    internal val persistable: Boolean get() = controlUrl == null || !controlUrlHasPrivateParts(controlUrl)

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

        fun from(host: HostSummary, jumpHost: HostSummary?, network: NetworkSummary?): UploadDestination {
            require(network?.invalidControl != true) { "Invalid control URL" }
            val target = transferDestination(host.routeEndpoint(), jumpHost?.routeEndpoint(), network?.routeSpec())
            return UploadDestination(
                target.endpoint.address, target.endpoint.port, target.endpoint.username,
                target.jump?.address, target.jump?.port, target.jump?.username,
                target.networkId, target.networkKind?.let(NetworkKind::valueOf), target.networkRevision,
                target.proxyHost, target.proxyPort, target.proxyType?.let(ProxyType::valueOf), target.controlUrl,
            )
        }
    }

    // A partially decoded jump must never become a direct destination.
    internal fun toCore(): TransferDestination? {
        val jump = when {
            jumpHost == null && jumpPort == null && jumpUsername == null -> null
            jumpHost != null && jumpPort != null && jumpUsername != null -> RouteEndpoint(jumpHost, jumpPort, jumpUsername)
            else -> return null
        }
        return TransferDestination(
            RouteEndpoint(host, port, username), jump, networkId, networkKind?.name, networkRevision,
            proxyType?.name, proxyHost, proxyPort, controlUrl,
        )
    }

    fun matches(route: Route.Ok): Boolean = uploadDestinationMatches(this, route)
}

internal fun uploadDestinationMatches(destination: UploadDestination?, route: Route.Ok): Boolean =
    transferAuthorized(
        destination?.toCore(), route.host.isTelnet, route.host.routeEndpoint(), route.jump?.routeEndpoint(),
        route.network?.let {
            if (it.invalidControl) RouteNetwork(it.id, it.revision, RouteNetworkConfig.InvalidControl)
            else it.routeSpec()
        },
    )

/** Upload metadata is a basename, never an absolute/relative path supplied by a document provider. */
fun validUploadName(name: String): Boolean = name.isNotEmpty() && name != "." && name != ".." && '/' !in name && '\u0000' !in name

internal fun uploadOpenModes(offset: Long, allowOverwrite: Boolean): EnumSet<OpenMode> =
    when (uploadWrite(offset, allowOverwrite)) {
        UploadWrite.RESUME -> EnumSet.of(OpenMode.WRITE)
        UploadWrite.REPLACE -> EnumSet.of(OpenMode.WRITE, OpenMode.CREAT, OpenMode.TRUNC)
        UploadWrite.EXCLUSIVE -> EnumSet.of(OpenMode.WRITE, OpenMode.CREAT, OpenMode.EXCL)
    }
