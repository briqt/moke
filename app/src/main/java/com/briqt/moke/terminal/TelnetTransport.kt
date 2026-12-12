package com.briqt.moke.terminal

import android.content.Context
import com.briqt.moke.MokeApplication
import com.briqt.moke.R
import com.briqt.moke.data.ConnectionAccess
import com.briqt.moke.data.Route
import com.briqt.moke.data.HostSummary
import com.briqt.moke.data.NetworkSummary
import com.briqt.moke.data.TelnetBackspace
import com.briqt.moke.data.TelnetCharset
import com.briqt.moke.localized
import com.briqt.moke.net.NetworkRecovery
import com.briqt.moke.net.NetworkSocket
import com.briqt.moke.net.connectFailureText
import com.briqt.moke.net.networkRecovery
import com.termux.terminal.TerminalScrollToken
import com.termux.terminal.TerminalSession
import com.termux.terminal.TerminalTransport
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.charset.StandardCharsets
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import net.schmizz.sshj.SSHClient

/**
 * Telnet 传输实现（面向交换机 / 路由器维护场景）：
 * - 复用直连、出站代理、内置用户态 Tailscale（[NetworkSocket]）以及 SSH 跳板机（`direct-tcpip`）；
 * - 不存储或自动注入密码，连接建立后由用户在终端内交互输入；
 * - 内置 RFC 854/1073/1091 选项协商、NVT `CR LF` 换行、流式 `UTF-8 / GB18030` 转码与 `DEL / ^H` 退格兼容。
 */
class TelnetTransport internal constructor(
    private val host: HostSummary,
    context: Context,
    private val jumpHost: HostSummary? = null,
    private val network: NetworkSummary? = null,
    private val onRecovery: (NetworkRecovery) -> Unit = {},
    private val suppressLogin: Boolean = false,
    private val access: ConnectionAccess = (context.applicationContext as MokeApplication).connectionAccess,
    expectedEpoch: Long? = null,
) : TerminalTransport {

    private val appContext = context.applicationContext
    private val binding = access.bind(Route.Ok(host, jumpHost, network), expectedEpoch)
    private val resources = TransportResources()
    internal val authenticationOwner = TailscaleSshAuth.Owner()
    private val closed get() = resources.closed
    private val established get() = resources.established
    private val closeRequested = AtomicBoolean()

    @Volatile private var rawSocket: Socket? = null
    @Volatile private var pendingJumpClient: SSHClient? = null
    @Volatile private var jumpTunnel: SshConnector.DirectTunnel? = null
    @Volatile private var out: OutputStream? = null
    @Volatile private var loginThread: Thread? = null

    private val engine = TelnetEngine(
        initialCharset = host.telnetCharset,
        initialBackspace = host.telnetBackspace,
    )

    private val inputQueue = TerminalInputQueue("moke-telnet-input") { if (closed) null else out }
    private val windowSize = TerminalSizeState(inputQueue::execute)

    var onEstablished: (() -> Unit)? = null

    fun setCharset(charset: TelnetCharset) {
        engine.setCharset(charset)
    }

    fun setBackspace(backspace: TelnetBackspace) {
        engine.setBackspace(backspace)
    }

    override fun start(
        session: TerminalSession,
        columns: Int,
        rows: Int,
        cellWidthPixels: Int,
        cellHeightPixels: Int,
    ) {
        if (!resources.start()) {
            if (closed && !resources.started) {
                engine.close()
                resources.finish { session.onTransportFinished(0) }
            }
            return
        }
        windowSize.initialize(TerminalWindowSize(columns, rows, cellWidthPixels, cellHeightPixels))
        engine.updateWindowSize(columns, rows)

        Thread({
            try {
                val commands = access.commands(binding)
                val target = if (host.port != 23) "${host.host}:${host.port}" else host.host
                feed(session, "\r\n" + appContext.localized(R.string.telnet_connecting, target) + "\r\n")
                if (jumpHost != null) {
                    feed(session, appContext.localized(R.string.ssh_via_jump, jumpHost.host) + "\r\n")
                }
                if (network != null) {
                    feed(session, appContext.localized(R.string.net_via, network.name) + "\r\n")
                }

                val input: InputStream
                val output: OutputStream
                if (jumpHost != null) {
                    val connector = SshConnector(appContext, access) { msg ->
                        feed(session, "\r\n" + msg + "\r\n")
                    }
                    val tunnel = resources.own(
                        connector.openDirectTunnel(
                            binding = binding,
                            heartbeat = true,
                            authOwner = authenticationOwner,
                            onJumpCreated = { jc ->
                                pendingJumpClient = jc
                                if (closed) {
                                    runCatching { jc.socket?.close() }
                                    runCatching { jc.disconnect() }
                                }
                            },
                        ).also {
                            jumpTunnel = it
                            pendingJumpClient = null
                        }
                    ) { it.close() }
                    input = tunnel.channel.inputStream
                    output = tunnel.channel.outputStream
                } else {
                    val socket = resources.own(
                        (if (network != null) {
                            NetworkSocket((appContext as MokeApplication).networks, network) { access.check(binding) }
                        } else {
                            Socket()
                        }).also { rawSocket = it }
                    ) { runCatching { it.close() } }
                    val endpoint = if (network != null) {
                        InetSocketAddress.createUnresolved(host.host, host.port)
                    } else {
                        InetSocketAddress(host.host, host.port)
                    }
                    socket.connect(endpoint, SshConnector.CONNECT_TIMEOUT_MS)
                    runCatching {
                        socket.tcpNoDelay = true
                        socket.keepAlive = true
                    }
                    input = socket.getInputStream()
                    output = socket.getOutputStream()
                }

                out = output
                val currentSize = windowSize.current()
                engine.updateWindowSize(currentSize.columns, currentSize.rows)
                val greeting = engine.buildInitialGreeting()
                sendRawWire(greeting)

                windowSize.attach { size ->
                    if (!closed) {
                        val naws = engine.updateWindowSize(size.columns, size.rows)
                        if (naws.isNotEmpty()) {
                            val stream = if (closed) null else out
                            if (stream != null) {
                                stream.write(naws)
                                stream.flush()
                            }
                        }
                    }
                }

                if (!resources.establish { onEstablished?.invoke() }) return@Thread

                val loginCmd = if (suppressLogin) "" else commands.login
                val lastOut = AtomicLong(0L)
                if (loginCmd.isNotBlank()) {
                    loginThread = Thread({
                        while (!closed && lastOut.get() == 0L) {
                            try { Thread.sleep(50) } catch (_: InterruptedException) { return@Thread }
                        }
                        val deadline = System.currentTimeMillis() + 4000
                        while (!closed && System.currentTimeMillis() < deadline &&
                            System.currentTimeMillis() - lastOut.get() < 250
                        ) {
                            try { Thread.sleep(60) } catch (_: InterruptedException) { return@Thread }
                        }
                        if (!closed) runCatching {
                            val payload = loginCmd.replace("\r\n", "\n").replace("\n", "\r")
                                .let { if (it.endsWith("\r")) it else "$it\r" }
                            val bytes = payload.toByteArray(StandardCharsets.UTF_8)
                            write(bytes, 0, bytes.size)
                        }
                    }, "moke-telnet-login-${host.host}").also { it.start() }
                }

                val buf = ByteArray(8192)
                while (!closed) {
                    val n = input.read(buf)
                    if (n == -1) break
                    if (n > 0) {
                        val chunk = engine.processInbound(buf, 0, n, deferNawsToSendQueue = true)
                        if (chunk.wireReply.isNotEmpty() || chunk.nawsRequested) {
                            enqueueInboundReply(chunk.wireReply, chunk.nawsRequested)
                        }
                        if (chunk.terminalUtf8.isNotEmpty()) {
                            session.processToEmulator(chunk.terminalUtf8, chunk.terminalUtf8.size)
                            lastOut.set(System.currentTimeMillis())
                        }
                    }
                }
                resources.finish { session.onTransportFinished(0) }
            } catch (t: Throwable) {
                resources.finish {
                    if (closeRequested.get()) {
                        session.onTransportFinished(0)
                    } else if (!established) {
                        t.networkRecovery()?.let(onRecovery)
                        session.onTransportConnectFailed(t.connectFailureText(appContext))
                    } else {
                        feed(session, "\r\n" + appContext.localized(R.string.telnet_connection_lost, t.message ?: "") + "\r\n")
                        session.onTransportFinished(1)
                    }
                }
            } finally {
                resources.stop().invoke()
                stopAuxiliaryWork()
                engine.close()
                out = null
                rawSocket = null
                pendingJumpClient = null
                jumpTunnel = null
            }
        }, "moke-telnet-${host.host}").start()
    }

    private fun sendRawWire(rawBytes: ByteArray) {
        if (closed || rawBytes.isEmpty()) return
        inputQueue.execute {
            val stream = if (closed) null else out
            if (stream != null && !closed) {
                stream.write(rawBytes)
                stream.flush()
            }
        }
    }

    private fun enqueueInboundReply(wireReply: ByteArray, nawsRequested: Boolean) {
        if (closed) return
        inputQueue.execute {
            val stream = if (closed) null else out
            if (stream != null && !closed) {
                if (wireReply.isNotEmpty()) {
                    stream.write(wireReply)
                }
                if (nawsRequested) {
                    val naws = engine.encodeCurrentNawsIfEnabled()
                    if (naws.isNotEmpty()) {
                        stream.write(naws)
                    }
                }
                stream.flush()
            }
        }
    }

    private fun feed(session: TerminalSession, msg: String) {
        val b = msg.toByteArray(StandardCharsets.UTF_8)
        session.processToEmulator(b, b.size)
    }

    override fun write(data: ByteArray, offset: Int, count: Int) {
        if (closed || count <= 0) return
        val slice = data.copyOfRange(offset, offset + count)
        inputQueue.execute {
            val stream = if (closed) null else out
            if (stream != null && !closed) {
                val wire = engine.encodeOutbound(slice)
                if (wire.isNotEmpty()) {
                    stream.write(wire)
                    stream.flush()
                }
            }
        }
    }

    override fun writeScroll(data: ByteArray, offset: Int, count: Int, token: TerminalScrollToken) {
        if (closed || count <= 0) return
        val wire = TelnetEngine.escapeRawIac(data, offset, count)
        if (wire.isNotEmpty()) {
            inputQueue.writeScroll(wire, 0, wire.size, token)
        }
    }

    override fun updateSize(columns: Int, rows: Int, cellWidthPixels: Int, cellHeightPixels: Int) {
        if (closed) return
        windowSize.update(TerminalWindowSize(columns, rows, cellWidthPixels, cellHeightPixels))
    }

    override fun exec(command: String): String? = null

    private fun stopAuxiliaryWork() {
        authenticationOwner.cancel()
        loginThread?.interrupt()
        inputQueue.shutdownNow()
    }

    override fun close() {
        if (!closeRequested.compareAndSet(false, true)) return
        val cleanup = resources.stop()
        stopAuxiliaryWork()
        if (!resources.started) {
            engine.close()
        }
        val sock = rawSocket
        val pendingJump = pendingJumpClient
        val tunnel = jumpTunnel
        Thread({
            runCatching { sock?.close() }
            runCatching { pendingJump?.socket?.close() }
            runCatching { pendingJump?.disconnect() }
            tunnel?.abortSockets()
            cleanup()
        }, "moke-telnet-close").start()
    }
}
