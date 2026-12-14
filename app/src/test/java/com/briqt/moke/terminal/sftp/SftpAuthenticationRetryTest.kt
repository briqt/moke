package com.briqt.moke.terminal.sftp

import com.briqt.moke.terminal.SshIdentityException
import com.briqt.moke.terminal.TailscaleSshAuthException
import com.briqt.moke.terminal.TailscaleSshAuthFailureKind
import java.io.IOException
import kotlin.coroutines.cancellation.CancellationException
import org.junit.Assert.*
import org.junit.Test

class SftpAuthenticationRetryTest {
    @Test fun `cancel timeout and rejection do not start another browser approval`() {
        for (kind in TailscaleSshAuthFailureKind.entries) {
            assertFalse(shouldRetrySftpBrowse(TailscaleSshAuthException(kind, "safe localized message")))
        }
    }

    @Test fun identityFailureStopsAtTheFirstHandshake() {
        var attempts = 0
        val failure = SshIdentityException("rejected")
        val thrown = assertThrows(SshIdentityException::class.java) {
            runMutationWithPrecheck<Unit, Unit>(
                client = { attempts++; throw failure },
                isClosed = { false },
                resetConnection = { fail("Unexpected reset") },
                precheckReadOnly = {},
                mutateOnce = { fail("Unexpected mutation") },
            )
        }
        assertSame(failure, thrown)
        assertEquals(1, attempts)
    }

    @Test fun cancelledOperationsDoNotReconnect() {
        assertFalse(shouldRetrySftpBrowse(CancellationException()))
    }

    @Test fun `ordinary disconnected browsing keeps its existing reconnect behavior`() {
        assertTrue(shouldRetrySftpBrowse(IOException("connection lost")))
    }
}
