package com.briqt.moke.data

import com.briqt.moke.core.uniffi.CatalogState
import com.briqt.moke.core.uniffi.RouteAuth
import com.briqt.moke.core.uniffi.RouteEndpoint
import com.briqt.moke.core.uniffi.RouteHost
import com.briqt.moke.core.uniffi.RouteNetwork
import com.briqt.moke.core.uniffi.RouteNetworkConfig
import com.briqt.moke.core.uniffi.RouteUriParts
import java.net.URI
import java.net.URISyntaxException

internal fun HostSummary.routeEndpoint() = RouteEndpoint(host, port, username)

internal fun HostSummary.routeAuth() = when (authType) {
    AuthType.PASSWORD -> RouteAuth.Password
    AuthType.KEY -> RouteAuth.Key(keyId, keyId.isBlank() && hasInlineKey)
    AuthType.TAILSCALE_SSH -> RouteAuth.TailscaleSsh
}

internal fun HostSummary.routeSpec() = RouteHost(
    id = id,
    endpoint = routeEndpoint(),
    telnet = isTelnet,
    useMosh = useMosh,
    auth = routeAuth(),
    jumpId = jumpHostId,
    networkId = networkId,
)

internal fun NetworkSummary.routeSpec() = RouteNetwork(
    id = id,
    revision = revision,
    config = when (kind) {
        NetworkKind.PROXY -> RouteNetworkConfig.Proxy(proxyType.name, proxyHost, proxyPort)
        NetworkKind.TAILSCALE -> if (invalidControl) RouteNetworkConfig.InvalidControl else RouteNetworkConfig.Tailscale(controlUrl, uriParts(controlUrl))
    },
)

// Preserve the platform parser's accepted authorities and raw escaped components.
private fun uriParts(raw: String): RouteUriParts? {
    val uri = try {
        URI(raw.trim())
    } catch (_: URISyntaxException) {
        return null
    }
    return RouteUriParts(uri.scheme ?: return null, uri.host ?: return null, uri.port, uri.rawPath.orEmpty(), uri.rawQuery)
}

internal fun ListState<*>.catalogState() = when (this) {
    ListState.Loading -> CatalogState.LOADING
    ListState.Unreadable -> CatalogState.UNREADABLE
    is ListState.Ready -> CatalogState.READY
}

internal fun <T> ListState<T>.readyItems(): List<T> = (this as? ListState.Ready)?.items.orEmpty()
