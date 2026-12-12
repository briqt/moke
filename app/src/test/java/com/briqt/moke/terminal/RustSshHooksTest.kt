package com.briqt.moke.terminal

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import com.briqt.moke.R
import com.briqt.moke.core.uniffi.SshApprovalKind
import com.briqt.moke.core.uniffi.SshException
import com.briqt.moke.core.uniffi.SshHop
import com.briqt.moke.core.uniffi.SshHostKeyInfo
import com.briqt.moke.core.uniffi.SshHostKeyVerdict
import com.briqt.moke.core.uniffi.SshIoKind
import com.briqt.moke.data.ConnectionAccess
import com.briqt.moke.data.Host
import com.briqt.moke.data.NetworkEntry
import com.briqt.moke.data.Route
import com.briqt.moke.data.RouteUnavailable
import com.briqt.moke.data.summary
import com.briqt.moke.localized
import com.briqt.moke.net.NetworkException
import com.briqt.moke.net.RecoveryKind
import com.briqt.moke.net.networkRecovery
import com.briqt.moke.terminal.sftp.SftpStatus
import com.briqt.moke.terminal.sftp.SftpStatusException
import com.briqt.moke.terminal.sftp.isLiveServerSftpStatus
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import kotlinx.coroutines.sync.Mutex
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class RustSshHooksTest {
    // The native callback table is process-wide, but each test class loader has its own handle map.
    @Before fun registerCallbacks() {
        com.briqt.moke.core.uniffi.uniffiCallbackInterfaceSshHooks.register(com.briqt.moke.core.uniffi.UniffiLib)
    }

    private val context = ApplicationProvider.getApplicationContext<Application>()
    private val network = NetworkEntry(id = "network").summary()
    private val route = Route.Ok(
        Host(id = "target", host = "target.example").summary(),
        Host(id = "jump", host = "jump.example", port = 2222).summary(), network,
    )
    private val failure = RouteUnavailable("target")
    private val access = ConnectionAccess(Mutex(), { 0 }, { null }, { throw failure },
        { error("unexpected read") }, { error("unexpected read") }, { error("unexpected read") })
    private val known = KnownHosts(context)
    private val hooks = RustSshHooks(context, access, access.bind(route), known) {}

    @Test fun rethrowTheOriginalRouteFailureBeforeOpeningAnySocket() {
        val error = assertThrows(RouteUnavailable::class.java) { hooks.connect(null, false, null) }
        assertSame(failure, error)
        assertEquals("target", error.networkRecovery()?.targetHostId)
    }

    @Test fun onlyFirstHopUsesTheNetworkFingerprintNamespace() {
        val jump = KnownHosts.idOf("jump.example", 2222, "network")
        val target = KnownHosts.idOf("target.example", 22)
        val key = SshHostKeyInfo("ssh-ed25519", "SHA256:new", "SHA256:old")
        for ((hop, id) in listOf(SshHop.JUMP to jump, SshHop.TARGET to target)) {
            known.store(id, "SHA256:old")
            assertEquals(SshHostKeyVerdict.TRUST, hooks.verifyHostKey(hop, key))
            assertEquals("SHA256:new", known.stored(id))
        }
        assertNull(known.stored(KnownHosts.idOf("target.example", 22, "network")))
        assertNull(known.stored(KnownHosts.idOf("jump.example", 2222)))
    }

    @Test fun dialErrorPreservesTheNetworkDiagnosticForTheMatchingFailureOnly() {
        val original = NetworkException("PROXY_REFUSED", network, "reply 403")
        val code = requireNotNull(hooks.recordDialError(original))
        val error = hooks.translate(SshException.Dial(code))
        assertSame(original, error)
        assertEquals("PROXY_REFUSED: reply 403", error.message)
        assertEquals(RecoveryKind.EDIT_NETWORK, error.networkRecovery()?.kind)

        assertNotSame(original, hooks.translate(SshException.Dial(code)))
        hooks.recordDialError(original)
        val different = hooks.translate(SshException.Dial("TIMEOUT")) as NetworkException
        assertEquals("TIMEOUT", different.code)
        assertFalse(different.message.orEmpty().contains("403"))
    }

    @Test fun sftpFailuresKeepTheWireStatusAndRetryClassification() {
        for (code in 1u..8u) {
            val error = hooks.translate(SshException.Sftp(code)) as SftpStatusException
            assertEquals(code, error.statusCode)
            assertEquals(code !in setOf(SftpStatus.NO_CONNECTION, SftpStatus.CONNECTION_LOST), isLiveServerSftpStatus(error))
        }
        assertEquals(context.localized(R.string.sftp_permission_denied),
            hooks.translate(SshException.Sftp(SftpStatus.PERMISSION_DENIED)).message)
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
            val error = hooks.translate(SshException.Io(kind))
            assertEquals(type, error.javaClass)
            assertEquals(RecoveryKind.RETRY, error.networkRecovery()?.kind)
        }
        val dial = hooks.translate(SshException.Dial("PROXY_AUTH")) as NetworkException
        assertEquals(network, dial.network)
        assertEquals(RecoveryKind.EDIT_NETWORK, dial.networkRecovery()?.kind)
        assertEquals(context.localized(R.string.ssh_auth_failed), hooks.translate(SshException.AuthFailed()).message)
        val rejected = hooks.translate(SshException.TailscaleAuth(SshApprovalKind.REJECTED, "See https://example.org/check?token=secret"))
        assertTrue(rejected is TailscaleSshAuthException)
        assertNull(rejected.cause)
        assertFalse(rejected.toString().contains("secret"))
    }
}
