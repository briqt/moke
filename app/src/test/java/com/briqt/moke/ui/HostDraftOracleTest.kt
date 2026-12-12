package com.briqt.moke.ui

import com.briqt.moke.core.uniffi.DraftAuth
import com.briqt.moke.core.uniffi.DraftJump
import com.briqt.moke.core.uniffi.DraftNetwork
import com.briqt.moke.core.uniffi.DraftNetworkKind
import com.briqt.moke.core.uniffi.HostDraft
import com.briqt.moke.core.uniffi.LoadState
import com.briqt.moke.core.uniffi.checkHostDraft
import com.briqt.moke.terminal.PortForwards
import kotlin.random.Random
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * The host editor's error rules as they were written in Compose before moving to the core,
 * kept verbatim (codes instead of strings) as an oracle for the shared implementation.
 */
class HostDraftOracleTest {
    private fun legacy(d: HostDraft): List<String?> {
        val isTelnet = d.telnet
        val authType = d.auth
        val keyId = d.keyId
        val jumpHostId = d.jumpHostId
        val networkId = d.networkId
        val jumpHost = d.jump
        val selectedNetwork = d.network
        val hostStoreState = d.hosts
        val keyState = d.keys
        val networkState = d.networks
        val jumpMissing = hostStoreState == LoadState.READY && jumpHostId.isNotEmpty() && (jumpHost == null || jumpHost.telnet)
        val networkMissing = networkState == LoadState.READY && networkId.isNotEmpty() && selectedNetwork == null && jumpHostId.isEmpty()
        val keyMissing = !isTelnet && keyState == LoadState.READY && keyId.isNotEmpty() && (d.keyAvailable == null || d.keyAvailable == false)
        val keepLegacyInline = !isTelnet && (
            (!d.authenticationChosen && keyId == d.savedKeyId && authType == d.savedAuth) ||
                (authType == DraftAuth.KEY && keyId.isEmpty())
            )
        val legacyPemBlank = !(keepLegacyInline && d.savedInlineKey)
        val moshNoUdp = !isTelnet && d.useMosh && jumpHostId.isEmpty() && selectedNetwork?.kind == DraftNetworkKind.PROXY && !selectedNetwork.carriesUdp
        val validPort = legacyPort(d.port)
        val forwardInvalid = if (isTelnet) emptyList() else legacyParsePorts(d.forwardPorts).second
        val hostError = if (!legacyHost(d.host)) "HOST_INVALID" else null
        val portError = if (validPort == null) "PORT_INVALID" else null
        val usernameError = if (isTelnet) null else if (d.username.isBlank() || d.username.any { it.isISOControl() }) "USERNAME_INVALID" else null
        val keyError = if (isTelnet) null else when {
            authType == DraftAuth.KEY && keyState == LoadState.LOADING -> "KEYS_LOADING"
            authType == DraftAuth.KEY && keyState == LoadState.UNREADABLE -> "KEYS_UNREADABLE"
            authType == DraftAuth.KEY && keyMissing -> "KEY_MISSING"
            authType == DraftAuth.KEY && keyId.isBlank() && legacyPemBlank -> "KEY_REQUIRED"
            authType == DraftAuth.TAILSCALE_SSH && (jumpHostId.isNotEmpty() || selectedNetwork?.kind != DraftNetworkKind.TAILSCALE || validPort != 22) ->
                "TAILNET_SSH_ROUTE"
            else -> null
        }
        val jumpNeedsKey = jumpHost != null && !jumpHost.telnet && !jumpHost.chained && jumpHost.usesKeyStore
        val jumpKeyMissing = jumpNeedsKey && keyState == LoadState.READY && !jumpHost!!.keyUsable
        val jumpError = when {
            jumpHostId.isNotEmpty() && hostStoreState == LoadState.LOADING -> "ROUTE_LOADING"
            jumpHostId.isNotEmpty() && hostStoreState == LoadState.UNREADABLE -> "HOSTS_UNREADABLE"
            jumpMissing -> "JUMP_MISSING"
            jumpHost?.chained == true -> "JUMP_CHAIN"
            jumpNeedsKey && keyState == LoadState.LOADING -> "KEYS_LOADING"
            jumpNeedsKey && keyState == LoadState.UNREADABLE -> "KEYS_UNREADABLE"
            jumpKeyMissing -> "JUMP_KEY_MISSING"
            else -> null
        }
        val networkError = when {
            jumpHostId.isNotEmpty() -> null
            networkId.isNotEmpty() && networkState == LoadState.LOADING -> "NETWORKS_LOADING"
            networkId.isNotEmpty() && networkState == LoadState.UNREADABLE -> "NETWORKS_UNREADABLE"
            networkMissing -> "NETWORK_MISSING"
            moshNoUdp -> "MOSH_NEEDS_UDP"
            else -> null
        }
        return listOf(hostError, portError, usernameError, keyError, jumpError, networkError,
            if (forwardInvalid.isNotEmpty()) "FORWARD_PORTS_INVALID" else null,
            "port=$validPort", "keep=$keepLegacyInline", "missing=$keyMissing", "invalid=$forwardInvalid")
    }

    private fun legacyPort(text: String, minimum: Int = 1): Int? {
        val value = text.trim()
        if (value.isEmpty() || value.any { it !in '0'..'9' }) return null
        return value.toIntOrNull()?.takeIf { it in minimum..65535 }
    }

    private fun legacyHost(text: String): Boolean = text.trim().let { value ->
        value.isNotEmpty() && value.toByteArray(Charsets.UTF_8).size <= 253 &&
            value.none { it.isWhitespace() || it in "/\\@\u0000" }
    }

    private fun legacyParsePorts(text: String): Pair<List<Int>, List<String>> {
        val ports = LinkedHashSet<Int>()
        val invalid = ArrayList<String>()
        text.split(',', '，', ' ', '\t', '\n').map { it.trim() }.filter { it.isNotEmpty() }.forEach { token ->
            val p = token.toIntOrNull()
            if (p != null && p in 1..65535) ports.add(p) else invalid.add(token)
        }
        return ports.toList() to invalid
    }

    private fun shared(d: HostDraft): List<String?> = checkHostDraft(d).let { c ->
        c.errors.map { it?.name } +
            listOf("port=${c.port}", "keep=${c.keepLegacyInline}", "missing=${c.keyMissing}", "invalid=${c.forward.invalid}")
    }

    private fun <T> Random.of(vararg values: T): T = values[nextInt(values.size)]

    @Test fun `shared rules match the former editor across random drafts`() {
        val random = Random(20261212)
        val states = LoadState.entries.toTypedArray()
        val auths = DraftAuth.entries.toTypedArray()
        repeat(150_000) {
            val jump = if (random.nextInt(4) == 0) null
            else DraftJump(random.nextBoolean(), random.nextBoolean(), random.nextBoolean(), random.nextBoolean())
            val network = random.of(null, DraftNetwork(DraftNetworkKind.TAILSCALE, false),
                DraftNetwork(DraftNetworkKind.PROXY, true), DraftNetwork(DraftNetworkKind.PROXY, false))
            val draft = HostDraft(
                telnet = random.nextInt(4) == 0,
                host = random.of("example.com", " h ", "", "a b", "u@h", "墨.cn"),
                port = random.of("22", "2222", " 22 ", "x", "0", "65536", "２２"),
                username = random.of("root", "", " ", "a\u0001", " "),
                auth = random.of(*auths),
                keyId = random.of("", "k", " "),
                authenticationChosen = random.nextBoolean(),
                savedAuth = random.of(*auths),
                savedKeyId = random.of("", "k"),
                savedInlineKey = random.nextBoolean(),
                useMosh = random.nextBoolean(),
                jumpHostId = random.of("", "j"),
                networkId = random.of("", "n"),
                forwardPorts = random.of("", "8080", "8080, x", "８０", "0,1", "+22"),
                hosts = random.of(*states),
                keys = random.of(*states),
                networks = random.of(*states),
                keyAvailable = random.of(null, true, false),
                jump = jump,
                network = network,
            )
            assertEquals(draft.toString(), legacy(draft), shared(draft))
        }
    }

    @Test fun `forward port adapter keeps its shape`() {
        assertEquals(PortForwards.Parsed(listOf(8080, 3000), listOf("x")), PortForwards.parsePorts("8080，3000, x 8080"))
    }
}
