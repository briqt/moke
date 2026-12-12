package com.briqt.moke.terminal

import android.content.Context
import com.briqt.moke.MokeApplication
import com.briqt.moke.R
import com.briqt.moke.data.AuthenticationMaterial
import com.briqt.moke.data.ConnectionBinding
import com.briqt.moke.data.ConnectionAccess
import com.briqt.moke.data.AuthType
import com.briqt.moke.data.HostSummary
import com.briqt.moke.data.NetworkSummary
import com.briqt.moke.data.NetworkKind
import com.briqt.moke.localized
import com.briqt.moke.net.NetworkSocketFactory
import net.schmizz.keepalive.KeepAliveProvider
import net.schmizz.sshj.DefaultConfig
import net.schmizz.sshj.SSHClient
import net.schmizz.sshj.connection.channel.direct.DirectConnection
import net.schmizz.sshj.userauth.password.PasswordFinder
import net.schmizz.sshj.userauth.password.PasswordUtils
import java.io.IOException
import java.net.InetSocketAddress
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 建连 + 认证 + 跳板 + TOFU 的唯一实现。
 *
 * 终端（SSH）、mosh 引导与控制通道、SFTP 三条路径需要的是同一件事：按 [HostSummary] 连上去并认证，
 * 必要时先连跳板机再经其 `direct-tcpip` 转发。此前这段逻辑在 `SshTransport` 与 `MoshTransport`
 * 里各有一份，加上文件功能就会变成第三份——凭据处理出一点差异就是安全问题。
 *
 * [onNotice] 收 TOFU 告警等人类可读提示：终端把它写进屏幕，没有终端的调用方（文件传输）应把它
 * 接到任务失败原因上——**不能静默吞掉**，主机密钥变更必须让人看见。
 */
class SshConnector internal constructor(
    context: Context,
    private val access: ConnectionAccess,
    private val onNotice: (String) -> Unit = {},
) {
    constructor(context: Context, onNotice: (String) -> Unit = {}) : this(
        context, (context.applicationContext as MokeApplication).connectionAccess, onNotice,
    )

    private val appContext = context.applicationContext
    private val knownHosts = (appContext as? MokeApplication)?.knownHosts ?: KnownHosts(appContext)

    /**
     * 新建一个未连接的客户端（含 TOFU 校验器）。[heartbeat] 供长连接用，短连接不必。
     *
     * [awaitsTrust]=首连要弹指纹确认：主机密钥校验发生在握手中间、会同步等用户点按钮，而 sshj
     * 的握手 promise 默认 30s 就超时——用户认真核对指纹的时间远比这长。这种连接把握手超时放宽到
     * 略大于确认弹窗自身的超时，否则"仔细核对完再点信任"必然连不上。
     */
    private fun newClient(
        binding: ConnectionBinding,
        heartbeat: Boolean = false,
        awaitsTrust: Boolean = false,
        network: NetworkSummary? = null,
        /** 经网络时实际拨的地址（mosh 引导用 tailnet 内已解析的 IP）；主机密钥仍按主机名校验与记录。 */
        dialHost: String? = null,
    ): SSHClient {
        val config = DefaultConfig().apply {
            keyExchangeFactories = listOf(MlKem768X25519Sha256.Factory()) + keyExchangeFactories
            if (heartbeat) keepAliveProvider = KeepAliveProvider.HEARTBEAT
        }
        val client = if (network == null) SSHClient(config) else object : SSHClient(config) {
            // 经网络时目标名保持未解析，交给网络（MagicDNS / 代理）解析，本机不查 DNS。
            override fun makeInetSocketAddress(hostname: String, port: Int): InetSocketAddress =
                InetSocketAddress.createUnresolved(dialHost ?: hostname, port)
        }
        return client.apply {
            connectTimeout = CONNECT_TIMEOUT_MS
            if (awaitsTrust) transport.timeoutMs = TRUST_PROMPT_TIMEOUT_MS
            if (heartbeat) configureClientHeartbeat(this)
            if (network != null) {
                socketFactory = NetworkSocketFactory((appContext as MokeApplication).networks, network) { access.check(binding) }
            }
            addHostKeyVerifier(MokeHostKeyVerifier(knownHosts, appContext, onNotice, network?.id))
        }
    }

    /** 这台主机的密钥还没被信任过，因而这次连接会停下来等用户确认。 */
    private fun awaitsTrust(host: HostSummary, network: NetworkSummary?): Boolean =
        !HostKeyPrompt.autoTrust && knownHosts.stored(KnownHosts.idOf(host.host, host.port, network?.id)) == null

    /**
     * 连上 [host] 并完成认证；[jumpHost] 非空时先连它、再经 direct-tcpip 到目标。
     * [network] 是**第一跳**的网络（见 `resolveRoute`）：有跳板机时只有跳板机那条连接走它，
     * 目标经跳板机的 direct-tcpip 到达。
     *
     * 返回值里的 [Connected.jump] 必须与 [Connected.client] 一起关闭——跳板连接是目标连接的
     * 载体，先关它目标连接立刻断。
     */
    internal fun connect(
        binding: ConnectionBinding,
        heartbeat: Boolean = false,
        /** 见 [newClient]；只用于不经跳板机、直接经网络的连接。 */
        dialHost: String? = null,
        authOwner: TailscaleSshAuth.Owner? = null,
    ): Connected {
        val (host, jumpHost, network) = binding.route
        // Validate before creating either client (including KnownHosts / socket-factory side effects).
        if (!validTailscaleSshRoute(host, jumpHost, network)) {
            throw IOException(appContext.localized(R.string.tailscale_ssh_auth_invalid_route))
        }
        access.check(binding)
        val direct = if (jumpHost == null) network else null
        val client = newClient(binding, heartbeat, awaitsTrust(host, direct), direct, dialHost.takeIf { direct != null })
        val (_, jump) = connectSshOwned(
            target = client,
            createJump = jumpHost?.let { h -> { newClient(binding, heartbeat, awaitsTrust(h, network), network) } },
            connectJump = { it.connect(jumpHost!!.host, jumpHost.port) },
            authenticateJump = { authenticate(it, binding, true, authOwner) },
            connectTarget = { j ->
                if (j == null) client.connect(host.host, host.port)
                else client.connectVia(j.newDirectConnection(host.host, host.port))
            },
            authenticateTarget = { authenticate(it, binding, false, authOwner) },
            disconnect = { it.disconnect() },
        )
        if (heartbeat) {
            configureClientHeartbeat(client)
            jump?.let(::configureClientHeartbeat)
        }
        return Connected(client, jump)
    }

    /** 认证。私钥全程在内存中加载，绝不落临时文件；Tailscale SSH 只发送 none，不尝试任何凭据或回退。 */
    internal fun authenticate(client: SSHClient, binding: ConnectionBinding, viaJump: Boolean, authOwner: TailscaleSshAuth.Owner? = null) {
        val h = if (viaJump) requireNotNull(binding.route.jump) else binding.route.host
        access.authenticate(binding, viaJump) { material ->
            when (material) {
                AuthenticationMaterial.None -> try {
                    TailscaleSshAuth.authenticate(client, h.username, h.displayName, authOwner)
                } catch (failure: TailscaleSshAuthFailure) {
                    val message = when (failure.kind) {
                        TailscaleSshAuthFailureKind.CANCELLED -> appContext.localized(R.string.tailscale_ssh_auth_cancelled)
                        TailscaleSshAuthFailureKind.TIMED_OUT -> appContext.localized(R.string.tailscale_ssh_auth_timed_out)
                        TailscaleSshAuthFailureKind.REJECTED -> if (failure.detail.isBlank()) {
                            appContext.localized(R.string.tailscale_ssh_auth_rejected)
                        } else {
                            appContext.localized(R.string.tailscale_ssh_auth_rejected_detail, failure.detail)
                        }
                    }
                    // Do not attach the raw sshj cause; disconnect errors can contain check URLs.
                    throw TailscaleSshAuthException(failure.kind, message)
                }
                is AuthenticationMaterial.Password -> client.authPassword(h.username, material.value)
                is AuthenticationMaterial.Key -> {
                    val normalizedPem = com.briqt.moke.data.normalizeKeyPem(material.pem)
                    val kp = SshKeys.loadKeyProvider(normalizedPem, material.passphrase)
                        ?: throw IOException("Unsupported private key format")
                    client.authPublickey(h.username, kp)
                }
            }
        }
    }

    /** 一次连接的全部句柄。[close] 幂等，顺序固定为先目标后跳板。 */
    class Connected(val client: SSHClient, val jump: SSHClient?) : AutoCloseable {
        /** Short commands go through this narrow interface rather than the backend client. */
        internal val exec: SshExec get() = client.execChannels()

        private val closed = AtomicBoolean()
        private val socketsClosed = AtomicBoolean()

        /** Unblock a transport write before asking sshj to send CHANNEL_CLOSE / DISCONNECT. */
        @Synchronized
        internal fun abortSockets() {
            if (!socketsClosed.compareAndSet(false, true)) return
            runCatching { client.socket?.close() }
            runCatching { jump?.socket?.close() }
        }

        override fun close() {
            if (!closed.compareAndSet(false, true)) return
            abortSockets()
            runCatching { client.disconnect() }
            runCatching { jump?.disconnect() }
        }
    }

    /** 经 SSH 跳板机发起一条原始 TCP 隧道（`direct-tcpip`），供跳板后的 Telnet 等流式连接复用。 */
    class DirectTunnel(val channel: DirectConnection, val jump: SSHClient) : AutoCloseable {
        private val closed = AtomicBoolean()
        private val socketsClosed = AtomicBoolean()

        @Synchronized
        internal fun abortSockets() {
            if (!socketsClosed.compareAndSet(false, true)) return
            runCatching { jump.socket?.close() }
        }

        override fun close() {
            if (!closed.compareAndSet(false, true)) return
            abortSockets()
            runCatching { channel.close() }
            runCatching { jump.disconnect() }
        }
    }

    internal fun openDirectTunnel(
        binding: ConnectionBinding,
        heartbeat: Boolean = true,
        authOwner: TailscaleSshAuth.Owner? = null,
        onJumpCreated: ((SSHClient) -> Unit)? = null,
    ): DirectTunnel {
        val target = binding.route.host
        val jumpHost = requireNotNull(binding.route.jump)
        val network = binding.route.network
        if (jumpHost.authType == AuthType.TAILSCALE_SSH &&
            !(jumpHost.port == 22 && jumpHost.jumpHostId.isBlank() &&
                network?.kind == NetworkKind.TAILSCALE && jumpHost.networkId.isNotBlank() && network.id == jumpHost.networkId)
        ) {
            throw IOException(appContext.localized(R.string.tailscale_ssh_auth_invalid_route))
        }
        access.check(binding)
        val jump = newClient(binding, heartbeat, awaitsTrust(jumpHost, network), network)
        onJumpCreated?.invoke(jump)
        try {
            jump.connect(jumpHost.host, jumpHost.port)
            authenticate(jump, binding, true, authOwner)
            if (heartbeat) configureClientHeartbeat(jump)
            val channel = jump.newDirectConnection(target.host, target.port)
            return DirectTunnel(channel, jump)
        } catch (t: Throwable) {
            runCatching { jump.socket?.close() }
            runCatching { jump.disconnect() }
            throw t
        }
    }

    companion object {
        const val CONNECT_TIMEOUT_MS = 15000
        const val HEARTBEAT_INTERVAL_SECONDS = 30

        /** 首连等用户确认指纹时的握手超时（略大于 HostKeyPrompt 自己的 120s）。 */
        private const val TRUST_PROMPT_TIMEOUT_MS = 150_000
    }
}

/**
 * Sets the SSH keepalive interval before `connect()` so `SSHClient.onConnect()` starts its
 * keepalive daemon thread on both jump and target connections, and starts it defensively if
 * called on an already-connected client.
 */
internal fun configureClientHeartbeat(client: SSHClient) {
    runCatching {
        val ka = client.connection.keepAlive
        ka.keepAliveInterval = SshConnector.HEARTBEAT_INTERVAL_SECONDS
        if (client.isConnected && !ka.isAlive && ka.state == Thread.State.NEW) {
            ka.start()
        }
    }
}

/** Tailscale SSH must itself be the first hop, through its selected tailnet, on the SSH service port. */
internal fun validTailscaleSshRoute(host: HostSummary, jump: HostSummary?, network: NetworkSummary?): Boolean {
    fun firstHop(h: HostSummary): Boolean = h.port == 22 && h.jumpHostId.isBlank() &&
        network?.kind == NetworkKind.TAILSCALE && h.networkId.isNotBlank() && network.id == h.networkId
    return (host.authType != AuthType.TAILSCALE_SSH || (jump == null && firstHop(host))) &&
        (jump == null || jump.authType != AuthType.TAILSCALE_SSH || firstHop(jump))
}

/** A nonempty key passphrase is opaque, including leading, trailing or exclusively whitespace. */
internal fun keyPasswordFinder(passphrase: String): PasswordFinder? =
    if (passphrase.isEmpty()) null else PasswordUtils.createOneOff(passphrase.toCharArray())
