package com.briqt.moke.data

import com.briqt.moke.net.RecoveryKind
import com.briqt.moke.net.recovery
import com.briqt.moke.terminal.sftp.UploadDestination
import kotlinx.coroutines.sync.Mutex
import org.junit.Assert.*
import org.junit.Test

class ConnectionAccessTest {
    private val reads = mutableListOf<String>()
    private var target = Host(id = "target", host = "target.example", authType = AuthType.KEY, keyId = "key",
        password = "unused-target-password", jumpHostId = "jump", startupCommand = "private-start", loginCommand = "private-login")
    private var jump = Host(id = "jump", host = "jump.example", password = "jump-password", networkId = "network")
    private var key = KeyEntry(id = "key", name = "Key", privateKeyPem = "private-material", passphrase = " pass ")
    private var network = NetworkEntry(id = "network", proxyHost = "proxy.example", password = "proxy-password", extraCaPem = "private-ca")
    private var epoch = 3L
    private val mutex = Mutex()
    private fun resolve(id: String): Route = resolveRouteSummaries(id,
        ListState.Ready(listOf(target.summary(), jump.summary())), ListState.Ready(listOf(network.summary())),
        ListState.Ready(listOf(key.summary())))
    private val access = ConnectionAccess(mutex, { epoch },
        { reads += "commands"; SessionCommands(target.startupCommand, target.loginCommand) }, ::resolve,
        { id -> reads += "host/$id"; listOf(target, jump).firstOrNull { it.id == id } },
        { id -> reads += "key/$id"; key.takeIf { it.id == id } },
        { id -> reads += "network/$id"; network.takeIf { it.id == id } })
    private fun bind() = access.bind(resolve(target.id) as Route.Ok)

    @Test fun preflightAndDisplayDoNotFetchMaterialAndEachHandshakeReadsOnlyItsHop() {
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
        assertTrue(reads.isEmpty())
        fun authenticate() {
            access.authenticate(binding, true) {
                assertFalse(mutex.isLocked)
                assertEquals(jump.password, (it as AuthenticationMaterial.Password).value)
            }
            access.authenticate(binding, false) {
                assertFalse(mutex.isLocked)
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
            access.proxy(requireNotNull(route.network)) {
                assertFalse(mutex.isLocked)
                assertEquals(network.password, it.password)
            }
        }
        assertEquals(listOf("host/jump","key/key","host/jump","key/key","network/network","network/network"), reads)
    }

    @Test fun failedRechecksNeverDeliverCredentialsToChangedEndpoints() {
        val binding = bind()
        val old = target
        fun denied() { assertThrows(RouteUnavailable::class.java) { access.authenticate(binding, false) { fail() } } }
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
        network = network.copy(revision = network.revision + 1)
        denied()
        assertTrue(reads.isEmpty())
    }

    @Test fun storedLegacyMaterialAndPasswordAreOnlyReadAtAuthentication() {
        target = target.copy(keyId = "", privateKeyPem = "legacy-inline", passphrase = " legacy-pass ")
        access.authenticate(bind(), false) {
            assertEquals(target.passphrase, (it as AuthenticationMaterial.Key).passphrase)
        }
        target = target.copy(authType = AuthType.PASSWORD)
        access.authenticate(bind(), false) { assertEquals(target.password, (it as AuthenticationMaterial.Password).value) }
        target = target.copy(authType = AuthType.TAILSCALE_SSH, port = 22, jumpHostId = "", networkId = network.id)
        network = network.copy(kind = NetworkKind.TAILSCALE)
        access.authenticate(bind(), false) { assertSame(AuthenticationMaterial.None, it) }
        assertEquals(listOf("host/target", "host/target"), reads)
    }

    @Test fun importedPrivateUrlsAreRedactedAndRefusedOnlyOnTheEffectiveRoute() {
        val binding = bind()
        for (url in listOf("https://sensitive@control.example", "https://control.example/?sensitive", "https://control.example/#sensitive")) {
            network = network.copy(kind = NetworkKind.TAILSCALE, controlUrl = url)
            val denied = resolve(target.id) as Route.InvalidNetwork
            assertEquals(RecoveryKind.EDIT_NETWORK, denied.recovery?.kind)
            assertEquals(network.id, denied.recovery?.network?.id)
            assertFalse(denied.toString().contains("sensitive"))
            assertThrows(RouteUnavailable::class.java) { access.authenticate(binding, true) { fail() } }
        }
        target = target.copy(networkId = network.id)
        jump = jump.copy(networkId = "")
        assertNull((resolve(target.id) as Route.Ok).network)
        assertTrue(reads.isEmpty())
    }

    @Test fun editingPreservesConcurrentRotationsAndRejectsConflictingChanges() {
        val base = jump
        val rotated = base.copy(password = "rotated")
        assertEquals(rotated.copy(label = "New"), reconcileHostCredentials(base, base.copy(label = "New"), rotated))
        assertNull(reconcileHostCredentials(base, base.copy(password = "edited"), rotated))
        assertEquals("", reconcileHostCredentials(base, base.copy(password = ""), base)?.password)
    }
}
