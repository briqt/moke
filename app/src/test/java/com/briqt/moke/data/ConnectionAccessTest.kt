package com.briqt.moke.data

import com.briqt.moke.net.RecoveryKind
import com.briqt.moke.net.recovery
import com.briqt.moke.terminal.sftp.UploadDestination
import com.briqt.moke.core.uniffi.Block
import com.briqt.moke.core.uniffi.BlockView
import com.briqt.moke.core.uniffi.ReadState
import com.briqt.moke.core.uniffi.StoreView
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.junit.Assert.*
import org.junit.Test

class ConnectionAccessTest {
    private val reads = mutableListOf<List<Block>>()
    private var target = Host(id = "target", host = "target.example", authType = AuthType.KEY, keyId = "key",
        password = "unused-target-password", jumpHostId = "jump", startupCommand = "private-start", loginCommand = "private-login")
    private var jump = Host(id = "jump", host = "jump.example", password = "jump-password", networkId = "network")
    private var key = KeyEntry(id = "key", name = "Key", privateKeyPem = "private-material", passphrase = " pass ")
    private var network = NetworkEntry(id = "network", proxyHost = "proxy.example", password = "proxy-password", extraCaPem = "private-ca")
    private var epoch = 3L
    private fun resolve(id: String): Route = resolveRouteSummaries(id,
        ListState.Ready(listOf(target.summary(), jump.summary())), ListState.Ready(listOf(network.summary())),
        ListState.Ready(listOf(key.summary())))
    private var pending: Block? = null
    private val access = ConnectionAccess { names ->
        reads += names.toList()
        val blocks = names.map { name ->
            val rows = when (name) {
                Block.HOSTS -> listOf(target.toJson(), jump.toJson())
                Block.KEYS -> listOf(key.toJson())
                Block.NETWORKS -> listOf(network.toJson())
                else -> error("unrelated block")
            }
            if (pending == name) BlockView(name, ReadState.PENDING, 0u, null)
            else BlockView(name, ReadState.VALUES, 1u, JSONArray(rows).toString().encodeToByteArray())
        }
        StoreView(blocks, mapOf(network.id to epoch.toULong()), 1u)
    }
    private fun bind() = access.bind(resolve(target.id) as Route.Ok, epoch)
    private val routeBlocks = listOf(Block.HOSTS, Block.NETWORKS, Block.KEYS)

    private suspend fun refused(block: suspend () -> Unit) {
        assertTrue(runCatching { block() }.exceptionOrNull() is RouteUnavailable)
    }

    @Test fun pendingRecordsCannotAuthorizeOrSupplyCommands(): Unit = runBlocking {
        val binding = bind()
        for (block in routeBlocks) {
            pending = block
            refused { access.authenticate(binding, false) { fail() } }
            refused { access.commands(binding) }
        }
        pending = null
        assertEquals(target.loginCommand, access.commands(binding).login)
    }

    @Test fun preflightRetainsNoMaterialAndEachHandshakeUsesOneSnapshot(): Unit = runBlocking {
        val binding = bind()
        access.check(binding)
        val route = binding.route
        val identity = UploadDestination.from(route.host, route.jump, route.network)
        val display = listOf(route, target.summary(), jump.summary(), key.summary(), network.summary(),
            route.host.routeSpec(), route.host.displayName, identity.toJson(), TmuxTargetStamp.of(route.host, route.jump, route.network)).joinToString()
        for (secret in listOf(target.password, jump.password, key.privateKeyPem, key.passphrase,
            network.password, network.extraCaPem, target.startupCommand, target.loginCommand)) {
            assertFalse(display.contains(secret))
        }
        assertEquals(listOf(routeBlocks), reads)
        suspend fun authenticate() {
            access.authenticate(binding, true) {
                assertEquals(jump.password, (it as AuthenticationMaterial.Password).value)
            }
            access.authenticate(binding, false) {
                it as AuthenticationMaterial.Key
                assertEquals(key.privateKeyPem, it.pem)
                assertEquals(key.passphrase, it.passphrase)
            }
        }
        authenticate()
        key = key.copy(privateKeyPem = "replacement", passphrase = "replacement-pass")
        jump = jump.copy(password = "new-password")
        authenticate()
        repeat(2) {
            assertEquals(network.password, access.network(binding)?.password)
        }
        assertEquals(List(7) { routeBlocks }, reads)
    }

    @Test fun failedRechecksNeverDeliverCredentialsToChangedEndpoints(): Unit = runBlocking {
        val binding = bind()
        val old = target
        suspend fun denied() { refused { access.authenticate(binding, false) { fail() } } }
        for (change in listOf(old.copy(username = "different"), old.copy(port = 2222),
            old.copy(keyId = "deleted"), old.copy(authType = AuthType.PASSWORD), old.copy(jumpHostId = ""))) {
            target = change
            denied()
        }
        target = old
        jump = jump.copy(host = "changed.example")
        denied()
        jump = jump.copy(host = "jump.example")
        epoch++
        denied()
        epoch--
        val original = network
        network = network.copy(proxyHost = "replacement.example")
        refused { access.network(binding) }
        network = original.copy(revision = original.revision + 1)
        denied()
        assertTrue(reads.all { it == routeBlocks })
    }

    @Test fun storedLegacyMaterialAndPasswordAreOnlyReadAtAuthentication(): Unit = runBlocking {
        target = target.copy(keyId = "", privateKeyPem = "legacy-inline", passphrase = " legacy-pass ")
        access.authenticate(bind(), false) {
            assertEquals(target.passphrase, (it as AuthenticationMaterial.Key).passphrase)
        }
        target = target.copy(authType = AuthType.PASSWORD)
        access.authenticate(bind(), false) { assertEquals(target.password, (it as AuthenticationMaterial.Password).value) }
        target = target.copy(authType = AuthType.TAILSCALE_SSH, port = 22, jumpHostId = "", networkId = network.id)
        network = network.copy(kind = NetworkKind.TAILSCALE)
        access.authenticate(bind(), false) { assertSame(AuthenticationMaterial.None, it) }
        assertEquals(List(3) { routeBlocks }, reads)
    }

    @Test fun importedPrivateUrlsAreRedactedAndRefusedOnlyOnTheEffectiveRoute(): Unit = runBlocking {
        val binding = bind()
        for (url in listOf("https://sensitive@control.example", "https://control.example/?sensitive", "https://control.example/#sensitive")) {
            network = network.copy(kind = NetworkKind.TAILSCALE, controlUrl = url)
            val denied = resolve(target.id) as Route.InvalidNetwork
            assertEquals(RecoveryKind.EDIT_NETWORK, denied.recovery?.kind)
            assertEquals(network.id, denied.recovery?.network?.id)
            assertFalse(denied.toString().contains("sensitive"))
            refused { access.authenticate(binding, true) { fail() } }
        }
        target = target.copy(networkId = network.id)
        jump = jump.copy(networkId = "")
        assertNull((resolve(target.id) as Route.Ok).network)
        assertTrue(reads.all { it == routeBlocks })
    }
}
