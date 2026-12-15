package com.briqt.moke.terminal

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import com.briqt.moke.R
import com.briqt.moke.core.uniffi.NoHandle
import com.briqt.moke.core.uniffi.SshApprovalKind
import com.briqt.moke.core.uniffi.SshChannelRead
import com.briqt.moke.core.uniffi.SshConnection
import com.briqt.moke.core.uniffi.SshCredential
import com.briqt.moke.core.uniffi.SshException
import com.briqt.moke.core.uniffi.SshHop
import com.briqt.moke.core.uniffi.SshHostKeyInfo
import com.briqt.moke.core.uniffi.SshHostKeyVerdict
import com.briqt.moke.core.uniffi.SshIoKind
import com.briqt.moke.core.uniffi.SshStream
import com.briqt.moke.core.uniffi.SshStreamObserver
import com.briqt.moke.data.ConnectionAccess
import com.briqt.moke.data.Host
import com.briqt.moke.data.HostProtocol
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
import com.briqt.moke.terminal.sftp.shouldRetrySftpBrowse
import java.io.IOException
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.Socket
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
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
        com.briqt.moke.core.uniffi.uniffiCallbackInterfaceSshStreamObserver.register(com.briqt.moke.core.uniffi.UniffiLib)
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
    // Fingerprint commits re-check the route, so trust tests need one that still resolves.
    private val liveAccess = ConnectionAccess(Mutex(), { 0 }, { null }, { route },
        { error("unexpected read") }, { error("unexpected read") }, { error("unexpected read") })
    private val liveHooks = RustSshHooks(context, liveAccess, liveAccess.bind(route), known) {}

    @Test fun rethrowTheOriginalRouteFailureBeforeOpeningAnySocket() {
        val error = assertThrows(RouteUnavailable::class.java) { hooks.connect(null, false, null) }
        assertSame(failure, error)
        assertEquals("target", error.networkRecovery()?.targetHostId)
    }

    @Test fun acceptedKeysGiveOneNoticeAndChangedKeysGiveOnlyAnException() {
        val notices = mutableListOf<String>()
        val attempt = RustSshHooks(context, liveAccess, liveAccess.bind(route), known) { notices += it }
        val key = SshHostKeyInfo("ssh-ed25519", "SHA256:first", null)
        val id = KnownHosts.idOf(route.host.host, route.host.port)
        val previous = HostKeyPrompt.autoTrust
        try {
            HostKeyPrompt.autoTrust = true
            assertEquals(SshHostKeyVerdict.TRUST, attempt.verifyHostKey(SshHop.TARGET, key))
            assertTrue(notices.single().contains(key.sha256))
            notices.clear()
            val changed = key.copy(sha256 = "SHA256:changed")
            assertEquals(SshHostKeyVerdict.CHANGED, attempt.verifyHostKey(SshHop.TARGET, changed))
            assertTrue(notices.isEmpty())
            val failure = attempt.translate(SshException.HostKeyChanged())
            assertTrue(failure.message!!.contains(changed.sha256))
            assertFalse(shouldRetrySftpBrowse(failure))
        } finally {
            HostKeyPrompt.autoTrust = previous
            known.forget(id)
            HostKeyChangePrompt.dismiss()
        }
    }

    @Test fun rejectedKeysAndFailedCredentialsDoNotRetryEvenWhenWrapped() {
        for (error in listOf(SshException.HostKeyRejected(), SshException.HostKeyChanged(), SshException.AuthFailed())) {
            val failure = hooks.translate(error)
            assertTrue(failure is SshIdentityException)
            assertFalse(shouldRetrySftpBrowse(failure))
            assertFalse(shouldRetrySftpBrowse(IOException(failure)))
        }
    }

    @Test fun missingExitStatusAndClosedConnectionsDoNotRepeatGenericDiagnostics() {
        val failure = MoshBootstrap.classify(-1, "") as MoshBootstrap.Failure.Exited
        val generic = context.localized(R.string.mosh_bootstrap_unparsed)
        assertEquals(generic, context.moshStartupError(failure.diagnostics, failure.status))
        assertEquals("$generic\ndetail", context.moshStartupError("detail", 1))
        assertEquals("$generic\n" + context.localized(R.string.mosh_server_exit_status, 2), context.moshStartupError("", 2))
        val reset = hooks.translate(SshException.Io(SshIoKind.RESET))
        assertEquals(context.localized(R.string.ssh_connection_reset), context.sshDisconnectText(reset.message))
        assertEquals(context.localized(R.string.ssh_connection_lost, "detail"), context.sshDisconnectText("detail"))
    }

    @Test fun aRouteThatNoLongerResolvesCommitsNoFingerprint() {
        val previous = HostKeyPrompt.autoTrust
        try {
            HostKeyPrompt.autoTrust = true
            assertThrows(SshException.Callback::class.java) {
                hooks.verifyHostKey(SshHop.TARGET, SshHostKeyInfo("ssh-ed25519", "SHA256:first", null))
            }
            assertNull(known.stored(KnownHosts.idOf(route.host.host, route.host.port)))
        } finally {
            HostKeyPrompt.autoTrust = previous
        }
    }

    @Test fun onlyFirstHopUsesTheNetworkFingerprintNamespace() {
        val jump = KnownHosts.idOf("jump.example", 2222, "network")
        val target = KnownHosts.idOf("target.example", 22)
        val key = SshHostKeyInfo("ssh-ed25519", "SHA256:new", "SHA256:old")
        for ((hop, id) in listOf(SshHop.JUMP to jump, SshHop.TARGET to target)) {
            known.store(id, "SHA256:old")
            assertEquals(SshHostKeyVerdict.TRUST, liveHooks.verifyHostKey(hop, key))
            assertEquals("SHA256:new", known.stored(id))
        }
        assertNull(known.stored(KnownHosts.idOf("target.example", 22, "network")))
        assertNull(known.stored(KnownHosts.idOf("jump.example", 2222)))
    }

    @Test fun telnetBindsItsOnlySshHandshakeToTheJumpAccount() {
        val jump = Host(id = "gateway", host = "gateway.example", port = 2222, password = "jump-only")
        val target = Host(id = "device", host = "device.example", port = 23,
            hostProtocol = HostProtocol.TELNET, jumpHostId = jump.id)
        val telnet = Route.Ok(target.summary(), jump.summary(), network)
        val reads = mutableListOf<String>()
        val access = ConnectionAccess(Mutex(), { 0 }, { null }, { telnet },
            { id -> reads += id; jump.takeIf { id == jump.id } }, { error("unexpected key") }, { null })
        val hooks = RustSshHooks(context, access, access.bind(telnet), known) {}
        val key = SshHostKeyInfo("ssh-ed25519", "SHA256:gateway", null)
        val id = KnownHosts.idOf(jump.host, jump.port, network.id)
        known.store(id, key.sha256)
        hooks.beforeDial(SshHop.TARGET)
        assertEquals(SshHostKeyVerdict.TRUST, hooks.verifyHostKey(SshHop.TARGET, key))
        assertTrue(reads.isEmpty())
        assertEquals(SshCredential.Password("jump-only"), hooks.credentials(SshHop.TARGET))
        assertEquals(listOf(jump.id), reads)
        assertNull(known.stored(KnownHosts.idOf(target.host, target.port)))
    }

    @Test fun shellForwardsReuseAuthenticationAndReleaseListenersOnDisconnect() {
        val server = System.getenv("MOKE_SSH_IT")
        val target = System.getenv("MOKE_SSH_IT_TUNNEL")
        assumeTrue(server != null && target != null)
        val host = Host(
            host = server!!.substringBeforeLast(':').removeSurrounding("[", "]"),
            port = server.substringAfterLast(':').toInt(),
            username = checkNotNull(System.getenv("MOKE_SSH_IT_USER")),
            password = checkNotNull(System.getenv("MOKE_SSH_IT_PASS")),
        )
        val route = Route.Ok(host.summary(), null, null)
        var reads = 0
        val access = ConnectionAccess(Mutex(), { 0 }, { null }, { route },
            { reads++; host }, { error("unexpected key") }, { error("unexpected proxy") })
        val savedTrust = HostKeyPrompt.autoTrust
        HostKeyPrompt.autoTrust = true
        try {
            SshConnector(context, access).connect(access.bind(route)).use { connection ->
                val transport = object : ForwardCapable {
                    override fun acquireForwardClient() = connection
                    override fun releaseForwardClient(client: ForwardClient) {}
                }
                val forwards = PortForwards(transport)
                val endpoint = PortForwards.Target(target!!.substringAfterLast(':').toInt(),
                    target.substringBeforeLast(':').removeSurrounding("[", "]"))
                try {
                    val port = checkNotNull(forwards.start(endpoint))
                    repeat(2) {
                        val before = connection.receivedBytes
                        Socket("127.0.0.1", port).use { local ->
                            local.soTimeout = 5000
                            local.getOutputStream().write("GET / HTTP/1.0\r\n\r\n".toByteArray())
                            local.shutdownOutput()
                            assertTrue(local.getInputStream().bufferedReader().readText().contains(" 200 "))
                        }
                        assertTrue(connection.receivedBytes > before)
                    }
                    forwards.stop(endpoint)
                    assertTrue(connection.alive)
                    assertEquals("ok", execTmuxChannel(connection.exec, "printf ok"))
                    assertNotNull(forwards.start(endpoint))
                    connection.close()
                    runBlocking {
                        withTimeout(5000) {
                            forwards.entries.first { it.singleOrNull()?.state == PortForwards.State.FAILED }
                        }
                    }
                    assertEquals(1, reads)
                } finally {
                    forwards.stopAll()
                }
            }
        } finally {
            HostKeyPrompt.autoTrust = savedTrust
        }
    }

    @Test fun earlyResponseIsDeliveredBeforeCleanEofEvenWhenUploadingFails() {
        val body = ByteArray(4 * 1024 * 1024) { (it % 251).toByte() }
        val header = "HTTP/1.1 413 Content Too Large\r\nContent-Length: ${body.size}\r\nConnection: close\r\n\r\n"
        val reply = header.toByteArray() + body
        val uploadStopped = CountDownLatch(1)
        val finished = CountDownLatch(1)
        val stream = object : SshStream(NoHandle) {
            var offset = 0
            override fun write(data: ByteArray) { throw IOException("peer closed") }
            override fun peerClosedCleanly(): Boolean {
                uploadStopped.countDown()
                return true
            }
            override fun read(max: UInt): SshChannelRead {
                check(uploadStopped.await(3, TimeUnit.SECONDS))
                if (offset == reply.size) return SshChannelRead.Eof(null)
                val end = minOf(offset + max.toInt(), reply.size)
                return SshChannelRead.Data(reply.copyOfRange(offset, end)).also { offset = end }
            }
            override fun observeEviction(observer: SshStreamObserver) {}
            override fun evicted() = false
            override fun finish() = finished.countDown()
            override fun cancel() {}
        }
        withForwardedSocket({ stream }) { client ->
            val post = "POST / HTTP/1.1\r\nContent-Length: 134217728\r\n\r\n"
            client.getOutputStream().write(post.toByteArray() + ByteArray(256 * 1024))
            client.shutdownOutput()
            assertArrayEquals(reply, client.getInputStream().readBytes())
            assertTrue(finished.await(3, TimeUnit.SECONDS))
        }
    }

    @Test fun rejectedChannelCannotLookLikeAnEmptySuccessfulResponse() {
        withForwardedSocket({ throw IOException("refused") }) { client ->
            assertThrows(SocketException::class.java) { client.getInputStream().read() }
        }
    }

    private fun withForwardedSocket(open: () -> SshStream, checkClient: (Socket) -> Unit) {
        val done = CountDownLatch(1)
        val native = object : SshConnection(NoHandle) {
            override fun alive() = true
            override fun disconnect() = done.countDown()
            override fun waitDisconnected() = done.await()
            override fun openDirectTcpip(host: String, port: UShort): SshStream = open()
        }
        RustSshConnection(native, hooks).use { connection ->
            val forwards = PortForwards(object : ForwardCapable {
                override fun acquireForwardClient() = connection
                override fun releaseForwardClient(client: ForwardClient) {}
            })
            try {
                val port = checkNotNull(forwards.start(PortForwards.Target(80)))
                Socket("127.0.0.1", port).use { client ->
                    client.soTimeout = 5000
                    checkClient(client)
                }
            } finally {
                forwards.stopAll()
            }
        }
    }

    @Test fun failedDisconnectWaitStopsListenersWithoutAnUncaughtDaemonException() {
        val listening = CountDownLatch(1)
        val stopped = CountDownLatch(1)
        val uncaught = AtomicReference<Throwable?>()
        val watcher = AtomicReference<Thread>()
        val native = object : SshConnection(NoHandle) {
            override fun alive() = true
            override fun disconnect() {}
            override fun waitDisconnected() {
                val thread = Thread.currentThread()
                thread.uncaughtExceptionHandler = Thread.UncaughtExceptionHandler { _, error -> uncaught.set(error) }
                watcher.set(thread)
                check(listening.await(3, TimeUnit.SECONDS))
                throw IllegalStateException("wait failed")
            }
        }
        val listener = object : ForwardListener {
            override fun listen() {
                listening.countDown()
                assertTrue(stopped.await(3, TimeUnit.SECONDS))
            }
            override fun close() { stopped.countDown() }
        }
        RustSshConnection(native, hooks).use { connection ->
            connection.whileConnected(listener, listener::listen)
            val thread = checkNotNull(watcher.get())
            thread.join(3_000)
            assertFalse(thread.isAlive)
            assertNull(uncaught.get())
            assertFalse(connection.alive)
            connection.whileConnected(listener) { fail("second listener cannot wait without a watcher") }
        }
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
        val other = hooks.translate(SshException.Io(SshIoKind.OTHER))
        assertEquals(java.io.IOException::class.java, other.javaClass)
        assertNull(other.networkRecovery())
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
