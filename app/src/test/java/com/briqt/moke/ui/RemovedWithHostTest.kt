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
    private fun removed(host: Host) = removedWithHost(host.summary())

    @Test fun `only what the host holds itself goes with it`() {
        assertEquals(emptyList<Int>(), removed(host))
        assertEquals(listOf(R.string.host_delete_password), removed(host.copy(password = "secret")))
        val inline = host.copy(authType = AuthType.KEY, privateKeyPem = "PEM")
        assertEquals(listOf(R.string.host_delete_private_key), removed(inline))
        assertEquals("a key from the keys page stays", emptyList<Int>(), removed(inline.copy(keyId = "shared")))
        assertEquals(emptyList<Int>(), removed(host.copy(hostProtocol = HostProtocol.TELNET, port = 23)))
    }
}
