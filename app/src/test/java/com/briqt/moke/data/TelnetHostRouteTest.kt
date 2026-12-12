package com.briqt.moke.data

import com.briqt.moke.net.TailnetDevice
import com.briqt.moke.net.selectTailnetDevice
import com.briqt.moke.sync.BundleMeta
import com.briqt.moke.sync.SyncBundle
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TelnetHostRouteTest {

    @Test
    fun `legacy ssh json defaults to SSH while telnet host round-trips via Host and SyncBundle`() {
        val legacyJson = JSONObject().apply {
            put("id", "h-legacy")
            put("host", "10.0.0.5")
            put("username", "admin")
        }
        val legacy = Host.fromJson(legacyJson)
        assertEquals(HostProtocol.SSH, legacy.hostProtocol)
        assertFalse(legacy.isTelnet)
        assertEquals(22, legacy.port)

        val sw = Host(
            id = "h-sw1",
            label = "Core-SW1",
            hostProtocol = HostProtocol.TELNET,
            host = "192.0.2.10",
            port = 23,
            telnetCharset = TelnetCharset.GB18030,
            telnetBackspace = TelnetBackspace.CTRL_H,
        )
        assertTrue(sw.isTelnet)
        assertEquals("Telnet", sw.protocol)
        assertEquals("telnet 192.0.2.10", sw.connectCommand)
        assertFalse(sw.summary().usesKeyStore())

        val bundle = SyncBundle(
            meta = BundleMeta("0.2.5", "android", "test", "2026-11-28T12:00:00Z"),
            hosts = listOf(legacy, sw),
            hostGroupOrder = emptyList(),
            hostCollapsedGroups = emptyList(),
            networks = emptyList(),
            knownHosts = emptyMap(),
            settings = emptyMap(),
            language = null,
            keys = emptyList(),
        )
        val decoded = SyncBundle.decode(bundle.encode())
        val restoredSw = decoded.hosts.first { it.id == "h-sw1" }
        assertEquals(HostProtocol.TELNET, restoredSw.hostProtocol)
        assertEquals(23, restoredSw.port)
        assertEquals(TelnetCharset.GB18030, restoredSw.telnetCharset)
        assertEquals(TelnetBackspace.CTRL_H, restoredSw.telnetBackspace)
    }

    @Test
    fun `telnet host can use ssh jump host but can never act as a jump host`() {
        val sshBastion = Host(
            id = "bastion",
            hostProtocol = HostProtocol.SSH,
            host = "198.51.100.1",
            port = 22,
            username = "ops",
            authType = AuthType.PASSWORD,
        )
        val telnetSwitchViaBastion = Host(
            id = "sw-via-bastion",
            hostProtocol = HostProtocol.TELNET,
            host = "10.10.0.254",
            port = 23,
            jumpHostId = "bastion",
        )
        val invalidHostUsingTelnetAsJump = Host(
            id = "bad-target",
            hostProtocol = HostProtocol.SSH,
            host = "10.10.0.10",
            port = 22,
            username = "root",
            jumpHostId = "sw-via-bastion",
        )
        val hosts = ListState.Ready(listOf(sshBastion, telnetSwitchViaBastion, invalidHostUsingTelnetAsJump))
        val nets = ListState.Ready(emptyList<NetworkEntry>())

        val okRoute = resolveRouteSummaries("sw-via-bastion", hosts.project { it.summary() }, nets.project { it.summary() })
        assertTrue(okRoute is Route.Ok)
        assertEquals("bastion", (okRoute as Route.Ok).jump?.id)

        val badRoute = resolveRouteSummaries("bad-target", hosts.project { it.summary() }, nets.project { it.summary() })
        assertEquals(Route.Missing(MissingKind.JUMP_HOST), badRoute)
    }

    @Test
    fun `selecting tailnet device for telnet draft preserves port 23 and does not flip to tailscale ssh`() {
        val draft = Host(hostProtocol = HostProtocol.TELNET, port = 23)
        val peer = TailnetDevice(
            id = "n1",
            hostname = "office-sw",
            dnsName = "office-sw.tailnet.ts.net",
            ips = listOf("100.100.1.2"),
            os = "linux",
            online = true,
            tailscaleSsh = true,
        )
        val updated = selectTailnetDevice(
            draft = draft,
            networkId = "net-1",
            device = peer,
            newHost = true,
            automaticLabel = null,
            authenticationChosen = false,
        )
        assertEquals(HostProtocol.TELNET, updated.hostProtocol)
        assertEquals(23, updated.port)
        assertEquals(AuthType.PASSWORD, updated.authType)

        // Malformed JSON carrying SSH credentials on a TELNET host must strip SSH-only fields
        val dirtyTelnetJson = JSONObject().apply {
            put("id", "h-dirty-sw")
            put("hostProtocol", "TELNET")
            put("host", "192.0.2.99")
            put("username", "staleuser")
            put("password", "stalepass")
            put("keyId", "stale-key")
            put("privateKeyPem", "-----BEGIN OPENSSH PRIVATE KEY-----")
            put("forwardPorts", "8080")
        }
        val sanitized = Host.fromJson(dirtyTelnetJson)
        assertTrue(sanitized.isTelnet)
        assertEquals("", sanitized.username)
        assertEquals("", sanitized.password)
        assertEquals("", sanitized.keyId)
        assertEquals("", sanitized.privateKeyPem)
        assertEquals("", sanitized.forwardPorts)
    }
}
