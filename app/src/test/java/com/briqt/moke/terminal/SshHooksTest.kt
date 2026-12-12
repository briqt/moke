package com.briqt.moke.terminal

import com.briqt.moke.core.uniffi.SshConnect
import com.briqt.moke.core.uniffi.SshConnectSpec
import com.briqt.moke.core.uniffi.SshCredential
import com.briqt.moke.core.uniffi.SshDialTicket
import com.briqt.moke.core.uniffi.SshException
import com.briqt.moke.core.uniffi.SshHooks
import com.briqt.moke.core.uniffi.SshHop
import com.briqt.moke.core.uniffi.SshHostKeyInfo
import com.briqt.moke.core.uniffi.SshHostKeyVerdict
import com.briqt.moke.core.uniffi.SshTarget
import java.io.DataInputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test

/** Exercise the generated callback boundary against the actual host library. */
class SshHooksTest {
    // The native callback table is process-wide, but each test class loader has its own handle map.
    @Before fun registerCallbacks() {
        com.briqt.moke.core.uniffi.uniffiCallbackInterfaceSshHooks.register(com.briqt.moke.core.uniffi.UniffiLib)
    }

    private open class Hooks : SshHooks {
        val events = CopyOnWriteArrayList<String>()
        override fun beforeDial(hop: SshHop) { events += "before $hop" }
        override fun openDial(hop: SshHop): SshDialTicket? {
            events += "dial $hop"
            return null
        }
        override fun dialError(ticket: SshDialTicket): String? {
            events += "error"
            return "TARGET_REFUSED"
        }
        override fun cancelDial(ticket: SshDialTicket) { events += "cancel" }
        override fun verifyHostKey(hop: SshHop, key: SshHostKeyInfo): SshHostKeyVerdict {
            events += "verify $hop"
            check(key.sha256.startsWith("SHA256:") && key.legacySpkiSha256?.startsWith("SHA256:") == true)
            return SshHostKeyVerdict.TRUST
        }
        override fun credentials(hop: SshHop): SshCredential {
            events += "read $hop"
            return SshCredential.Password(checkNotNull(System.getenv("MOKE_SSH_IT_PASS")))
        }
        override fun authBanner(hop: SshHop, text: String) = error("unexpected approval")
    }

    private val target = SshTarget("service.invalid", 2222u, "user")
    private val spec = SshConnectSpec(target, null, false, false)

    @Test fun noCredentialReadsOnConstructionCancellationOrCallbackFailure() {
        val hooks = Hooks()
        SshConnect(spec, hooks).use {
            assertTrue(hooks.events.isEmpty())
            it.cancel()
            assertThrows(SshException.Cancelled::class.java) { it.connect() }
            assertTrue(hooks.events.isEmpty())
        }
        val refused = object : Hooks() {
            override fun openDial(hop: SshHop): SshDialTicket? = throw SshException.Callback()
        }
        SshConnect(spec, refused).use { attempt ->
            assertThrows(SshException.Callback::class.java) { attempt.connect() }
            assertEquals(listOf("before TARGET"), refused.events)
        }
    }

    @Test fun cancellingDuringOpenDialReturnsTheLateTicketOnce() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val returned = CountDownLatch(1)
        val hooks = object : Hooks() {
            override fun openDial(hop: SshHop): SshDialTicket {
                entered.countDown()
                check(release.await(5, TimeUnit.SECONDS))
                return SshDialTicket("127.0.0.1", 1u, "ticket", "pass")
            }
            override fun cancelDial(ticket: SshDialTicket) {
                super.cancelDial(ticket)
                returned.countDown()
            }
        }
        SshConnect(spec, hooks).use { attempt ->
            val result = FutureTask { runCatching { attempt.connect() }.exceptionOrNull() }
            Thread(result).start()
            try {
                assertTrue(entered.await(5, TimeUnit.SECONDS))
                attempt.cancel()
                attempt.cancel()
                assertTrue(result.get(2, TimeUnit.SECONDS) is SshException.Cancelled)
            } finally {
                release.countDown()
            }
            assertTrue(returned.await(5, TimeUnit.SECONDS))
            assertEquals(listOf("before TARGET", "cancel"), hooks.events)
        }
    }

    @Test fun unresolvedNameGoesToGatewayAndClassifiedFailureReturnsLease() {
        ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { server ->
            server.soTimeout = 5000
            val hooks = object : Hooks() {
                override fun openDial(hop: SshHop) = SshDialTicket("127.0.0.1", server.localPort.toUShort(), "u", "p")
            }
            val peer = FutureTask {
                server.accept().use { socket ->
                    socket.soTimeout = 5000
                    val input = DataInputStream(socket.getInputStream())
                    val output = socket.getOutputStream()
                    fun expect(expected: ByteArray) = assertArrayEquals(expected, ByteArray(expected.size).also(input::readFully))
                    expect(byteArrayOf(5, 1, 2))
                    output.write(byteArrayOf(5, 2))
                    expect(byteArrayOf(1, 1, 117, 1, 112))
                    output.write(byteArrayOf(1, 0))
                    expect(byteArrayOf(5, 1, 0, 3, 15) + target.host.toByteArray() + byteArrayOf(8, -82))
                    output.write(byteArrayOf(5, 5, 0, 1, 0, 0, 0, 0, 0, 0))
                }
            }
            Thread(peer).start()
            SshConnect(spec, hooks).use { attempt ->
                val error = assertThrows(SshException.Dial::class.java) { attempt.connect() }
                assertEquals("TARGET_REFUSED", error.code)
            }
            peer.get(5, TimeUnit.SECONDS)
            assertEquals(listOf("before TARGET", "error", "cancel"), hooks.events)
        }
    }

    /** Optional disposable servers shared with the native integration tests. */
    @Test fun eachVerifiedHopReadsOnceRegardlessOfCommandCount() {
        fun endpoint(name: String): SshTarget {
            val addr = checkNotNull(System.getenv(name))
            return SshTarget(addr.substringBeforeLast(':').removeSurrounding("[", "]"),
                addr.substringAfterLast(':').toUShort(), checkNotNull(System.getenv("MOKE_SSH_IT_USER")))
        }
        assumeTrue(System.getenv("MOKE_SSH_IT_BEHIND") != null)
        val viaJump = SshConnectSpec(endpoint("MOKE_SSH_IT_BEHIND"), endpoint("MOKE_SSH_IT_JUMP"), true, false)
        val hooks = Hooks()
        SshConnect(viaJump, hooks).use { attempt ->
            assertTrue(hooks.events.isEmpty())
            attempt.connect().use { connection ->
                repeat(2) {
                    connection.openExec().use { channel ->
                        val result = channel.run("echo ok", 5uL, false)
                        assertFalse(result.stillOpen)
                        assertEquals("ok\n", result.stdout)
                        assertNull(result.stderr)
                    }
                }
                connection.disconnect()
                assertFalse(connection.alive())
            }
        }
        val firstHop = listOf("before JUMP", "dial JUMP", "verify JUMP", "read JUMP")
        assertEquals(firstHop + listOf("before TARGET", "verify TARGET", "read TARGET"), hooks.events)

        val rejected = object : Hooks() {
            override fun verifyHostKey(hop: SshHop, key: SshHostKeyInfo): SshHostKeyVerdict {
                super.verifyHostKey(hop, key)
                return if (hop == SshHop.JUMP) SshHostKeyVerdict.TRUST else SshHostKeyVerdict.CHANGED
            }
        }
        SshConnect(viaJump, rejected).use { attempt ->
            assertThrows(SshException.HostKeyChanged::class.java) { attempt.connect() }
        }
        assertEquals(firstHop + listOf("before TARGET", "verify TARGET"), rejected.events)
    }
}
