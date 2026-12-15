package com.briqt.moke.data

import com.briqt.moke.core.uniffi.EffectiveTarget
import com.briqt.moke.core.uniffi.sameConnectionTarget
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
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

internal class ConnectionAccess(
    private val mutex: Mutex,
    private val epoch: (String?) -> Long,
    private val loadCommands: suspend (String) -> SessionCommands?,
    private val resolve: suspend (String) -> Route,
    private val loadHost: suspend (String) -> Host?,
    private val loadKey: suspend (String) -> KeyEntry?,
    private val loadNetwork: suspend (String) -> NetworkEntry?,
) {
    constructor(hosts: HostStore, networks: NetworkStore, keys: KeyStore, mutex: Mutex, epoch: (String?) -> Long) : this(
        mutex, epoch,
        { id ->
            hosts.state.first().readyItems().firstOrNull { it.id == id }?.let {
                SessionCommands(it.effectiveStartupCommand.ifBlank { null }, it.loginCommand)
            }
        },
        { id -> resolveRouteSummaries(id, hosts.summaries.first(), networks.summaries.first(), keys.summaries.first()) },
        { id -> hosts.state.first().readyItems().firstOrNull { it.id == id } },
        { id -> keys.state.first().readyItems().firstOrNull { it.id == id } },
        { id -> networks.state.first().readyItems().firstOrNull { it.id == id } },
    )

    private fun Route.Ok.identity() = EffectiveTarget(host.routeSpec(), jump?.routeSpec(), network?.routeSpec())

    fun bind(route: Route.Ok, expectedEpoch: Long? = null) =
        ConnectionBinding(route, expectedEpoch ?: epoch(route.network?.id))

    private suspend fun current(binding: ConnectionBinding): Route.Ok {
        val expected = binding.route
        val now = resolve(expected.host.id)
        if (now !is Route.Ok) throw RouteUnavailable(expected.host.id, now)
        if (binding.networkEpoch != epoch(now.network?.id) || !sameConnectionTarget(expected.identity(), now.identity())) {
            throw RouteUnavailable(expected.host.id)
        }
        return now
    }

    // Called on connection workers. Never hold the store lock over network or user interaction.
    fun check(binding: ConnectionBinding) = runBlocking { mutex.withLock { current(binding); Unit } }

    /** Run a short local commit (no I/O beyond local storage, no UI) while the route is still current. */
    fun <T> commitUnderRoute(binding: ConnectionBinding, commit: () -> T): T =
        runBlocking { mutex.withLock { current(binding); commit() } }

    fun commands(binding: ConnectionBinding): SessionCommands = runBlocking {
        mutex.withLock {
            val target = current(binding)
            loadCommands(target.host.id) ?: throw RouteUnavailable(target.host.id)
        }
    }

    fun <T> authenticate(binding: ConnectionBinding, viaJump: Boolean, perform: (AuthenticationMaterial) -> T): T {
        val material = runBlocking {
            mutex.withLock {
                val route = current(binding)
                val hop = if (viaJump) requireNotNull(route.jump) else route.host
                when {
                    hop.isTelnet -> throw RouteUnavailable(hop.id)
                    hop.authType == AuthType.TAILSCALE_SSH -> AuthenticationMaterial.None
                    hop.authType == AuthType.KEY && hop.keyId.isNotBlank() -> {
                        val key = loadKey(hop.keyId)?.takeIf { it.privateKeyPem.isNotBlank() } ?: throw RouteUnavailable(hop.id)
                        AuthenticationMaterial.Key(key.privateKeyPem, key.passphrase)
                    }
                    else -> {
                        val record = loadHost(hop.id) ?: throw RouteUnavailable(hop.id)
                        if (record.summary().routeSpec() != hop.routeSpec()) throw RouteUnavailable(hop.id)
                        if (hop.authType == AuthType.PASSWORD) AuthenticationMaterial.Password(record.password)
                        else AuthenticationMaterial.Key(record.privateKeyPem, record.passphrase)
                    }
                }
            }
        }
        return perform(material)
    }

    fun <T> proxy(expected: NetworkSummary, configure: (ProxyMaterial) -> T): T {
        val material = runBlocking {
            mutex.withLock {
                val record = loadNetwork(expected.id)?.takeIf {
                    it.kind == NetworkKind.PROXY && it.summary().routeSpec() == expected.routeSpec()
                } ?: throw IOException("Proxy configuration changed or is unavailable")
                ProxyMaterial(record.username, record.password, record.extraCaPem)
            }
        }
        return configure(material)
    }
}
