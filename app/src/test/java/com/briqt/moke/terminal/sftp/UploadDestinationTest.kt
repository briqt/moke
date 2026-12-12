package com.briqt.moke.terminal.sftp

import com.briqt.moke.data.summary
import com.briqt.moke.data.Host
import com.briqt.moke.data.NetworkEntry
import com.briqt.moke.data.NetworkKind
import com.briqt.moke.data.Route
import org.junit.Assert.*
import org.junit.Test

class UploadDestinationTest {
    private val host = Host(id = "target", host = "server.example", port = 22, username = "user")

    @Test fun uploadFlagsMatchTheWireProtocol() {
        fun flags(offset: Long, allowOverwrite: Boolean) =
            uploadOpenModes(offset, allowOverwrite).fold(0) { bits, mode -> bits or mode.flag }
        assertEquals(1, SftpOpenMode.READ.flag)
        assertEquals(2, flags(1, false))
        assertEquals(2 or 8 or 32, flags(0, false))
        assertEquals(2 or 8 or 16, flags(0, true))
    }

    @Test fun `an unconfirmed upload can only create a new file atomically`() {
        val modes = uploadOpenModes(0, false)
        assertTrue(SftpOpenMode.EXCL in modes)
        assertTrue(SftpOpenMode.CREAT in modes)
        assertFalse(SftpOpenMode.TRUNC in modes)
    }

    @Test fun `only explicit replacement can truncate an existing file`() {
        val modes = uploadOpenModes(0, true)
        assertTrue(SftpOpenMode.TRUNC in modes)
        assertFalse(SftpOpenMode.EXCL in modes)
    }

    @Test fun `resume never creates a missing file with a hole`() {
        val modes = uploadOpenModes(42, false)
        assertEquals(setOf(SftpOpenMode.WRITE), modes.toSet())
        assertEquals(modes, uploadOpenModes(42, true))
    }

    @Test fun `the checked destination rejects another host port or account`() {
        val checked = UploadDestination.from(host.summary(), null, null)
        assertTrue(checked.matches(Route.Ok(host.summary(), null, null)))
        assertFalse(checked.matches(Route.Ok(host.copy(host = "another.example").summary(), null, null)))
        assertFalse(checked.matches(Route.Ok(host.copy(port = 2222).summary(), null, null)))
        assertFalse(checked.matches(Route.Ok(host.copy(username = "another").summary(), null, null)))
    }

    @Test fun `the checked destination includes the real first hop and proxy revision`() {
        val proxy = NetworkEntry(id = "proxy", name = "Proxy", proxyHost = "proxy.example")
        val jump = host.copy(id = "jump", host = "jump.example")
        val checked = UploadDestination.from(host.summary(), jump.summary(), proxy.summary())
        assertFalse(checked.matches(Route.Ok(host.summary(), null, proxy.summary())))
        assertFalse(checked.matches(Route.Ok(host.summary(), jump.copy(host = "other-jump.example").summary(), proxy.summary())))
        assertFalse(checked.matches(Route.Ok(host.summary(), jump.summary(), proxy.copy(revision = 2).summary())))
        assertFalse(checked.matches(Route.Ok(host.summary(), jump.summary(), proxy.copy(proxyHost = "other-proxy.example").summary())))
    }

    @Test fun `tailnet control server is part of the checked identity`() {
        val network = NetworkEntry(id = "tailnet", name = "Network", kind = NetworkKind.TAILSCALE)
        val checked = UploadDestination.from(host.summary(), null, network.summary())
        assertFalse(checked.matches(Route.Ok(host.summary(), null, network.copy(controlUrl = "https://control.example").summary())))
    }

    @Test fun `labels and SSH credentials do not change the destination identity`() {
        val checked = UploadDestination.from(host.summary(), null, null)
        assertTrue(checked.matches(Route.Ok(host.copy(label = "Renamed", password = "updated", passphrase = " updated ").summary(), null, null)))
    }

    @Test fun `a restored upload without its original destination is refused`() {
        val route = Route.Ok(host.summary(), null, null)
        assertFalse(uploadDestinationMatches(null, route))
        assertTrue(uploadDestinationMatches(UploadDestination.from(host.summary(), null, null), route))
        assertFalse(uploadDestinationMatches(UploadDestination.from(host.copy(port = 2222).summary(), null, null), route))
    }

    @Test fun `document metadata must be a basename not a provider supplied path`() {
        for (name in listOf("", ".", "..", "../config", "/etc/config", "dir/file", "bad\u0000name")) assertFalse(name, validUploadName(name))
        for (name in listOf("file.txt", " name with spaces ", "back\\slash.txt")) assertTrue(name, validUploadName(name))
    }

    @Test fun `all connection identities survive JSON including an empty control URL`() {
        val jump = host.copy(id = "jump", host = "gateway")
        val networks = listOf(null, NetworkEntry(kind = NetworkKind.TAILSCALE, controlUrl = ""),
            NetworkEntry(kind = NetworkKind.TAILSCALE)) + com.briqt.moke.data.ProxyType.entries.map { NetworkEntry(proxyType = it) }
        for (network in networks) for (firstHop in listOf(null, jump)) {
            val source = UploadDestination.from(host.copy(password = "secret").summary(), firstHop?.summary(), network?.summary())
            val json = source.toJson()
            assertFalse(json.toString().contains("secret"))
            assertEquals(network?.kind == NetworkKind.TAILSCALE, json.has("controlUrl"))
            assertEquals(source, UploadDestination.fromJson(org.json.JSONObject(json.toString())))
        }
    }

    @Test fun `malformed identities cannot authorize a transfer`() {
        val source = UploadDestination.from(host.summary(), null, null)
        for (key in listOf("host", "port", "username")) {
            assertNull(UploadDestination.fromJson(source.toJson().apply { remove(key) }))
        }
        for (key in listOf("networkKind", "proxyType")) {
            assertNull(UploadDestination.fromJson(source.toJson().put(key, "UNKNOWN")))
        }
    }
}
