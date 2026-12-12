package com.briqt.moke.terminal

import android.content.Context
import com.briqt.moke.MokeApplication
import com.briqt.moke.R
import com.briqt.moke.core.uniffi.SshApprovalKind
import com.briqt.moke.core.uniffi.SshConnect
import com.briqt.moke.core.uniffi.SshConnectSpec
import com.briqt.moke.core.uniffi.SshCredential
import com.briqt.moke.core.uniffi.SshDialTicket
import com.briqt.moke.core.uniffi.SshException
import com.briqt.moke.core.uniffi.SshHooks
import com.briqt.moke.core.uniffi.SshHop
import com.briqt.moke.core.uniffi.SshHostKeyInfo
import com.briqt.moke.core.uniffi.SshHostKeyVerdict
import com.briqt.moke.core.uniffi.SshIoKind
import com.briqt.moke.core.uniffi.SshTarget
import com.briqt.moke.data.AuthenticationMaterial
import com.briqt.moke.data.ConnectionAccess
import com.briqt.moke.data.ConnectionBinding
import com.briqt.moke.data.HostSummary
import com.briqt.moke.data.normalizeKeyPem
import com.briqt.moke.localized
import com.briqt.moke.net.DialTicket
import com.briqt.moke.net.NetworkException
import com.briqt.moke.terminal.sftp.SftpStatus
import com.briqt.moke.terminal.sftp.SftpStatusException
import java.io.IOException
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.Base64
import java.util.concurrent.CancellationException
import java.util.concurrent.atomic.AtomicReference

/** One connection attempt. Only the credential callback reads key material or a password. */
internal class RustSshHooks(
    private val context: Context,
    private val access: ConnectionAccess,
    private val binding: ConnectionBinding,
    private val knownHosts: KnownHosts,
    private val onNotice: (String) -> Unit,
) : SshHooks {
    private val route = binding.route
    private val networks get() = (context as MokeApplication).networks
    private val promptOwner = TailscaleSshAuth.Owner()
    private val callbackFailure = AtomicReference<Throwable?>()
    private val dialFailure = AtomicReference<NetworkException?>()
    @Volatile private var hostKeyNotice: String? = null

    // Never hold this lock over a blocking foreign call or store access.
    private val lock = Any()
    private var connecting: SshConnect? = null
    @Volatile private var approval: TailscaleSshAuth.Approval? = null

    fun connect(
        dialHost: String?,
        trustWait: Boolean,
        owner: TailscaleSshAuth.Owner?,
        heartbeat: Boolean = false,
    ): RustExecConnection {
        fun HostSummary.target(address: String = host): SshTarget {
            require(port in 1..65535)
            return SshTarget(address, port.toUShort(), username)
        }
        val spec = SshConnectSpec(
            route.host.target(dialHost ?: route.host.host), route.jump?.target(),
            keepalive = heartbeat, trustWait = trustWait,
        )
        return SshConnect(spec, this).use { attempt ->
            synchronized(lock) { connecting = attempt }
            // Remove this listener on handoff. A submitted command can outlive its data session.
            val release = owner?.onCancel { synchronized(lock) { connecting?.cancel() } }
            try {
                RustExecConnection(call { attempt.connect() }, this)
            } finally {
                release?.invoke()
                synchronized(lock) {
                    connecting = null
                    finishApproval()
                }
                promptOwner.cancel()
            }
        }
    }

    private fun finishApproval() {
        approval?.close()
        approval = null
    }

    private fun SshHop.host() = if (this == SshHop.JUMP) requireNotNull(route.jump) else route.host
    private fun SshHop.network() = route.network.takeIf { this == SshHop.JUMP || route.jump == null }

    override fun beforeDial(hop: SshHop) = callback {
        // When the first hop needed approval, retire its prompt before dialing the target.
        synchronized(lock) { finishApproval() }
        access.check(binding)
    }

    override fun openDial(hop: SshHop): SshDialTicket? = callback {
        val network = hop.network() ?: return@callback null
        access.check(binding)
        val ticket = networks.openDial(network)
        SshDialTicket(ticket.host, ticket.port.toUShort(), ticket.username, ticket.password)
    }

    private fun SshDialTicket.local() = DialTicket(host, port.toInt(), username, password)

    override fun dialError(ticket: SshDialTicket): String? = callback {
        recordDialError(networks.dialError(ticket.local(), requireNotNull(route.network)))
    }

    /** Only the stable code crosses the bridge. Keep the original diagnostic with this attempt. */
    internal fun recordDialError(error: NetworkException?): String? {
        dialFailure.set(error)
        return error?.code
    }

    override fun cancelDial(ticket: SshDialTicket) = callback {
        networks.cancelDial(ticket.local()).getOrThrow()
    }

    override fun verifyHostKey(hop: SshHop, key: SshHostKeyInfo): SshHostKeyVerdict = callback {
        // The logical name and port are independent of the relay address used for the socket.
        val host = hop.host()
        val verifier = MokeHostKeyVerifier(knownHosts, context, { notice ->
            hostKeyNotice = notice
            onNotice(notice)
        }, hop.network()?.id)
        verifier.verifyFingerprint(
            host.host, host.port, key.sha256, key.keyType, legacy = { key.legacySpkiSha256 }, owner = promptOwner,
        )
    }

    override fun credentials(hop: SshHop): SshCredential = callback {
        access.authenticate(binding, hop == SshHop.JUMP) { material ->
            when (material) {
                AuthenticationMaterial.None -> {
                    synchronized(lock) {
                        val attempt = connecting ?: throw CancellationException()
                        approval = TailscaleSshAuth.approval(hop.host().displayName) {
                            synchronized(lock) { if (connecting === attempt && approval != null) attempt.cancel() }
                        }
                    }
                    SshCredential.None
                }
                is AuthenticationMaterial.Password -> SshCredential.Password(material.value)
                is AuthenticationMaterial.Key -> try {
                    sshKeyCredential(material.pem, material.passphrase)
                } catch (_: Exception) {
                    throw IOException(context.localized(R.string.ssh_auth_failed))
                }
            }
        }
    }

    override fun authBanner(hop: SshHop, text: String): Unit = callback {
        if (hop == SshHop.JUMP || route.jump == null) approval?.banner(text)
    }

    /** Only a declared error crosses the callback boundary. Preserve the original exception here. */
    private inline fun <T> callback(block: () -> T): T = try {
        block()
    } catch (failure: Throwable) {
        callbackFailure.compareAndSet(null, failure)
        throw SshException.Callback()
    }

    internal inline fun <T> call(block: () -> T): T = try {
        block()
    } catch (failure: SshException) {
        throw translate(failure)
    }

    internal fun translate(error: SshException): Throwable {
        fun failed() = IOException(context.localized(R.string.session_connect_failed))
        return when (error) {
            is SshException.Callback -> callbackFailure.getAndSet(null) ?: failed()
            is SshException.Dial -> dialFailure.getAndSet(null)?.takeIf { it.code == error.code }
                ?: route.network?.let { NetworkException(error.code, it, "") } ?: failed()
            is SshException.Io -> when (error.kind) {
                SshIoKind.TIMEOUT -> SocketTimeoutException(context.localized(R.string.net_err_timeout))
                SshIoKind.REFUSED -> ConnectException(context.localized(R.string.net_err_target_refused))
                SshIoKind.UNREACHABLE -> NoRouteToHostException(context.localized(R.string.net_err_target_unreachable))
                SshIoKind.UNKNOWN_HOST -> UnknownHostException(context.localized(R.string.ssh_unknown_host))
                SshIoKind.RESET -> SocketException(context.localized(R.string.ssh_connection_reset))
                SshIoKind.OTHER -> failed()
            }
            is SshException.HostKeyRejected, is SshException.HostKeyChanged ->
                IOException(hostKeyNotice ?: context.localized(R.string.hostkey_changed_rejected))
            is SshException.AuthFailed -> IOException(context.localized(R.string.ssh_auth_failed))
            is SshException.TailscaleAuth -> {
                val kind = when (error.kind) {
                    SshApprovalKind.CANCELLED -> TailscaleSshAuthFailureKind.CANCELLED
                    SshApprovalKind.TIMED_OUT -> TailscaleSshAuthFailureKind.TIMED_OUT
                    SshApprovalKind.REJECTED -> TailscaleSshAuthFailureKind.REJECTED
                }
                context.approvalFailure(kind, approval?.detail ?: TailscaleSshAuthText.banner(error.detail).message)
            }
            is SshException.Sftp -> {
                val message = when (error.status) {
                    SftpStatus.NO_SUCH_FILE -> R.string.transfer_remote_missing
                    SftpStatus.PERMISSION_DENIED -> R.string.sftp_permission_denied
                    SftpStatus.NO_CONNECTION, SftpStatus.CONNECTION_LOST -> R.string.ssh_connection_reset
                    SftpStatus.FILE_ALREADY_EXISTS -> R.string.files_create_exists
                    SftpStatus.OP_UNSUPPORTED -> R.string.sftp_unsupported
                    else -> R.string.sftp_operation_failed
                }
                SftpStatusException(error.status, context.localized(message))
            }
            is SshException.Cancelled -> if (approval != null) {
                context.approvalFailure(TailscaleSshAuthFailureKind.CANCELLED)
            } else CancellationException()
            is SshException.Protocol -> IOException(context.localized(R.string.ssh_protocol_error))
        }
    }
}

/**
 * Convert the bounded loader's key to in-memory PKCS#8. Only temporary byte arrays are
 * cleared here. The PEM String and copies made by UniFFI are not explicitly erased.
 */
internal fun sshKeyCredential(pem: String, passphrase: String): SshCredential.Key {
    val der = SshKeys.loadKeyProvider(normalizeKeyPem(pem), passphrase)?.private?.encoded
        ?: throw IOException("Unsupported private key format")
    try {
        val body = Base64.getMimeEncoder(64, byteArrayOf(10)).encode(der)
        try {
            val header = "-----BEGIN PRIVATE KEY-----\n".toByteArray()
            val footer = "\n-----END PRIVATE KEY-----\n".toByteArray()
            val bytes = ByteArray(header.size + body.size + footer.size)
            try {
                header.copyInto(bytes)
                body.copyInto(bytes, header.size)
                footer.copyInto(bytes, header.size + body.size)
                return SshCredential.Key(bytes.decodeToString(), null)
            } finally {
                bytes.fill(0)
            }
        } finally {
            body.fill(0)
        }
    } finally {
        der.fill(0)
    }
}
