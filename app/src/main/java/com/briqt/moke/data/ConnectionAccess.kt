package com.briqt.moke.data

import com.briqt.moke.core.uniffi.EffectiveTarget
import com.briqt.moke.core.uniffi.sameConnectionTarget
import com.briqt.moke.core.uniffi.Block
import com.briqt.moke.core.uniffi.ReadState
import com.briqt.moke.core.uniffi.StoreView
import com.briqt.moke.data.kernel.catalog
import com.briqt.moke.data.kernel.routeOf
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.io.IOException

internal sealed interface AuthenticationMaterial {
    class Password(val value: String) : AuthenticationMaterial
    class Key(val pem: String, val passphrase: String) : AuthenticationMaterial
    data object None : AuthenticationMaterial
}

internal class RouteUnavailable(val hostId: String, val refusal: Route? = null) : IOException("Connection settings changed or are unavailable")

internal class ConnectionBinding(val route: Route.Ok, val networkEpoch: Long)

internal class ProxyMaterial(val username: String, val password: String, val extraCaPem: String)

internal class SessionCommands(val startup: String?, val login: String)

/** All checks and material for a single use come from the same short-lived view. */
internal class ConnectionAccess(
    private val epoch: (String?) -> Long = { 0L },
    private val read: suspend (Array<Block>) -> StoreView?,
) {
    private fun Route.Ok.identity() = EffectiveTarget(host.routeSpec(), jump?.routeSpec(), network?.routeSpec())

    fun bind(route: Route.Ok, expectedEpoch: Long? = null) =
        ConnectionBinding(route, expectedEpoch ?: epoch(route.network?.id))

    private suspend fun <T> authorized(binding: ConnectionBinding, use: (StoreView, Route.Ok) -> T): T {
        val expected = binding.route
        val id = expected.host.id
        val view = read(arrayOf(Block.HOSTS, Block.NETWORKS, Block.KEYS))
        currentCoroutineContext().ensureActive()
        if (view == null || view.blocks.any { it.state == ReadState.PENDING }) {
            throw RouteUnavailable(id, Route.Loading)
        }
        val current = view.routeOf(id)
        val route = current.route as? Route.Ok ?: throw RouteUnavailable(id, current.route)
        if (binding.networkEpoch != current.epoch || !sameConnectionTarget(expected.identity(), route.identity())) {
            throw RouteUnavailable(id)
        }
        return use(view, route)
    }

    private fun StoreView.host(hop: HostSummary): Host =
        catalog(Block.HOSTS, Host::fromJson).readyItems().singleOrNull { it.id == hop.id }
            ?.takeIf { it.summary().routeSpec() == hop.routeSpec() } ?: throw RouteUnavailable(hop.id)

    suspend fun check(binding: ConnectionBinding) = authorized(binding) { _, _ -> Unit }

    suspend fun commands(binding: ConnectionBinding): SessionCommands = authorized(binding) { view, route ->
        val record = view.host(route.host)
        SessionCommands(record.effectiveStartupCommand.ifBlank { null }, record.loginCommand)
    }

    suspend fun <T> authenticate(binding: ConnectionBinding, viaJump: Boolean, perform: (AuthenticationMaterial) -> T): T {
        val material = authorized(binding) { view, route ->
            val hop = if (viaJump) route.jump ?: throw RouteUnavailable(route.host.id) else route.host
            when {
                hop.isTelnet -> throw RouteUnavailable(hop.id)
                hop.authType == AuthType.TAILSCALE_SSH -> AuthenticationMaterial.None
                hop.authType == AuthType.KEY && hop.keyId.isNotBlank() -> {
                    val key = view.catalog(Block.KEYS, KeyEntry::fromJson).readyItems()
                        .singleOrNull { it.id == hop.keyId }?.takeIf { it.privateKeyPem.isNotBlank() }
                        ?: throw RouteUnavailable(hop.id)
                    AuthenticationMaterial.Key(key.privateKeyPem, key.passphrase)
                }
                else -> {
                    val record = view.host(hop)
                    if (hop.authType == AuthType.PASSWORD) AuthenticationMaterial.Password(record.password)
                    else AuthenticationMaterial.Key(record.privateKeyPem, record.passphrase)
                }
            }
        }
        return perform(material)
    }

    /** Resolve proxy material in the same view that revalidates the complete binding. */
    suspend fun network(binding: ConnectionBinding): ProxyMaterial? = authorized(binding) { view, route ->
        val expected = checkNotNull(route.network)
        if (expected.kind != NetworkKind.PROXY) return@authorized null
        val record = view.catalog(Block.NETWORKS, NetworkEntry::fromJson).readyItems()
            .singleOrNull { it.id == expected.id && it.summary().routeSpec() == expected.routeSpec() }
            ?: throw RouteUnavailable(route.host.id)
        ProxyMaterial(record.username, record.password, record.extraCaPem)
    }
}
