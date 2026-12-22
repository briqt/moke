package com.briqt.moke.net

import com.briqt.moke.data.summary
import com.briqt.moke.data.MissingKind
import com.briqt.moke.data.NetworkEntry
import com.briqt.moke.data.Route
import com.briqt.moke.data.UnreadableKind
import com.briqt.moke.terminal.moshRecovery
import java.net.SocketTimeoutException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class NetworkRecoveryTest {
    private val network = NetworkEntry(id = "network", name = "name")
    private fun error(code: String) = NetworkException(code, network.summary(), "arbitrary translated text")

    @Test fun `a recovery names its network unless the host is to change`() {
        assertEquals(network.summary(), error("PROXY_TLS").recovery?.network)
        assertEquals(NetworkRecovery(RecoveryKind.EDIT_HOST), error("NAME_NOT_FOUND").recovery)
    }

    @Test fun `mosh offers ssh only when it never got through`() {
        for (key in listOf("MoshServerMissing", "Unanswered")) assertEquals(key, RecoveryKind.USE_SSH, moshRecovery(key)?.kind)
        // An established connection that broke has no key; the other failures are not about mosh reaching the host.
        for (key in listOf("", "MoshConnectFailed:Limit", "MoshTimeout", "MoshUnparsed", "Timeout")) assertNull(key, moshRecovery(key))
    }

    @Test fun `wrapped causes and cycles are handled without string matching`() {
        val original = error("LOGIN_EXPIRED")
        val wrapped = IllegalStateException("wrapper", RuntimeException(original))
        assertEquals(original, wrapped.networkException())
        assertEquals(RecoveryKind.LOGIN_NETWORK, wrapped.networkRecovery()?.kind)
        assertEquals(RecoveryKind.RETRY, RuntimeException(SocketTimeoutException()).networkRecovery()?.kind)
        assertNull(IllegalStateException("NEEDS_LOGIN TIMEOUT PROXY_TLS").networkRecovery())
        class Cyclic : Exception() { var next: Throwable? = null; override val cause: Throwable? get() = next }
        val a = Cyclic(); val b = Cyclic(); a.next = b; b.next = a
        assertNull(a.networkException())
        assertNull(a.networkRecovery())
    }

    @Test fun `route protection distinguishes missing references from unreadable or loading data`() {
        MissingKind.entries.forEach { assertEquals(RecoveryKind.EDIT_HOST, Route.Missing(it).recovery?.kind) }
        assertEquals(
            NetworkRecovery(RecoveryKind.EDIT_HOST, targetHostId = "jump-1"),
            Route.Missing(MissingKind.JUMP_KEY, targetHostId = "jump-1").recovery,
        )
        UnreadableKind.entries.forEach { assertEquals(RecoveryKind.RETRY, Route.Unreadable(it).recovery?.kind) }
        assertEquals(RecoveryKind.RETRY, Route.Loading.recovery?.kind)
    }
}
