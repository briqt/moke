package com.briqt.moke.ui

import com.briqt.moke.R
import com.briqt.moke.data.AuthType
import com.briqt.moke.data.Host
import com.briqt.moke.data.HostProtocol
import com.briqt.moke.data.summary
import org.junit.Assert.assertEquals
import org.junit.Test

class RemovedWithHostTest {
    private val host = Host(id = "a", host = "server", username = "me")
    private fun removed(host: Host, vararg others: Host) =
        removedWithHost(host.summary(), (listOf(host) + others).map { it.summary() })

    @Test fun `only what the host holds itself goes with it`() {
        val fingerprint = R.string.host_delete_fingerprint
        assertEquals(listOf(fingerprint), removed(host))
        assertEquals(listOf(R.string.host_delete_password, fingerprint), removed(host.copy(password = "secret")))
        val inline = host.copy(authType = AuthType.KEY, privateKeyPem = "PEM")
        assertEquals(listOf(R.string.host_delete_private_key, fingerprint), removed(inline))
        assertEquals("a key from the keys page stays", listOf(fingerprint), removed(inline.copy(keyId = "shared")))
        assertEquals(listOf(fingerprint), removed(host.copy(authType = AuthType.TAILSCALE_SSH, networkId = "net")))
        assertEquals(emptyList<Int>(), removed(host.copy(hostProtocol = HostProtocol.TELNET, port = 23)))
    }

    @Test fun `a fingerprint stays while another host connects to the same place`() {
        assertEquals(emptyList<Int>(), removed(host, host.copy(id = "b", username = "other")))
        for (elsewhere in listOf(host.copy(port = 2222), host.copy(networkId = "net"), host.copy(hostProtocol = HostProtocol.TELNET))) {
            assertEquals(listOf(R.string.host_delete_fingerprint), removed(host, elsewhere.copy(id = "b")))
        }
    }
}
