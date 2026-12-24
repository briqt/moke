package com.briqt.moke.terminal

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import com.briqt.moke.R
import com.briqt.moke.core.uniffi.SshApprovalKind
import com.briqt.moke.core.uniffi.SshException
import com.briqt.moke.core.uniffi.SshIoKind
import com.briqt.moke.data.NetworkEntry
import com.briqt.moke.data.summary
import com.briqt.moke.localized
import com.briqt.moke.net.NetworkException
import com.briqt.moke.net.RecoveryKind
import com.briqt.moke.net.networkRecovery
import com.briqt.moke.terminal.sftp.SftpStatus
import com.briqt.moke.terminal.sftp.SftpStatusException
import com.briqt.moke.terminal.sftp.isLiveServerSftpStatus
import com.briqt.moke.terminal.sftp.shouldRetrySftpBrowse
import java.io.IOException
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class SshFailureTest {
    private val context = ApplicationProvider.getApplicationContext<Application>()
    private val network = NetworkEntry(id = "network").summary()
    private fun translate(error: SshException) = context.sshFailure(error, network)

    @Test fun rejectedKeysAndFailedCredentialsDoNotRetryEvenWhenWrapped() {
        for (error in listOf(SshException.HostKeyRejected(), SshException.HostKeyChanged(), SshException.AuthFailed(), SshException.AuthInput())) {
            val failure = translate(error)
            assertTrue(failure is SshIdentityException)
            assertFalse(shouldRetrySftpBrowse(failure))
            assertFalse(shouldRetrySftpBrowse(IOException(failure)))
        }
    }

    @Test fun closedConnectionsDoNotRepeatGenericDiagnostics() {
        val reset = translate(SshException.Io(SshIoKind.RESET))
        assertEquals(context.localized(R.string.ssh_connection_reset), context.sshDisconnectText(reset.message))
        assertEquals(context.localized(R.string.ssh_connection_lost, "detail"), context.sshDisconnectText("detail"))
    }

    @Test fun sftpFailuresKeepTheWireStatusAndRetryClassification() {
        for (code in 1u..8u) {
            val error = translate(SshException.Sftp(code)) as SftpStatusException
            assertEquals(code, error.statusCode)
            assertEquals(code !in setOf(SftpStatus.NO_CONNECTION, SftpStatus.CONNECTION_LOST), isLiveServerSftpStatus(error))
        }
        assertEquals(context.localized(R.string.sftp_missing), translate(SshException.NoSftp()).message)
        assertEquals(context.localized(R.string.sftp_permission_denied),
            translate(SshException.Sftp(SftpStatus.PERMISSION_DENIED)).message)
    }

    @Test fun socketAndNetworkFailuresKeepRecoveryAndAuthDetailsAreSanitized() {
        val kinds = mapOf(
            SshIoKind.TIMEOUT to SocketTimeoutException::class.java,
            SshIoKind.REFUSED to ConnectException::class.java,
            SshIoKind.RESET to SocketException::class.java,
            SshIoKind.UNREACHABLE to NoRouteToHostException::class.java,
            SshIoKind.UNKNOWN_HOST to UnknownHostException::class.java,
        )
        for ((kind, type) in kinds) {
            val error = translate(SshException.Io(kind))
            assertEquals(type, error.javaClass)
            assertEquals(RecoveryKind.RETRY, error.networkRecovery()?.kind)
        }
        val other = translate(SshException.Io(SshIoKind.OTHER))
        assertEquals(java.io.IOException::class.java, other.javaClass)
        assertNull(other.networkRecovery())
        val dial = translate(SshException.Dial("PROXY_AUTH")) as NetworkException
        assertEquals(network, dial.network)
        assertEquals(RecoveryKind.EDIT_NETWORK, dial.networkRecovery()?.kind)
        assertEquals(context.localized(R.string.ssh_auth_failed), translate(SshException.AuthFailed()).message)
        val rejected = translate(SshException.TailscaleAuth(SshApprovalKind.REJECTED, "See https://example.org/check?token=secret"))
        assertTrue(rejected is TailscaleSshAuthException)
        assertNull(rejected.cause)
        assertFalse(rejected.toString().contains("secret"))
    }
}
