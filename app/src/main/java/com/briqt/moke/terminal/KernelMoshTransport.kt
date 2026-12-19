package com.briqt.moke.terminal

import android.content.Context
import com.briqt.moke.LocaleManager
import com.briqt.moke.MokeApplication
import com.briqt.moke.R
import com.briqt.moke.core.uniffi.*
import com.briqt.moke.data.ConnectionAccess
import com.briqt.moke.data.HostSummary
import com.briqt.moke.data.NetworkSummary
import com.briqt.moke.localized
import com.briqt.moke.net.NetworkRecovery
import com.briqt.moke.net.RecoveryKind
import com.termux.terminal.TerminalSession
import java.io.File
import java.io.FileOutputStream
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** A mosh terminal served by the kernel. Its resources have a guard that outlives the session. */
internal class KernelMoshTransport(
    host: HostSummary,
    context: Context,
    jumpHost: HostSummary? = null,
    network: NetworkSummary? = null,
    onRecovery: (NetworkRecovery) -> Unit = {},
    private val startupCommand: String? = null,
    private val observerNonce: String? = null,
    private val suppressLogin: Boolean = false,
    access: ConnectionAccess = (context.applicationContext as MokeApplication).connectionAccess,
    expectedEpoch: Long? = null,
    /** Validated remote ports the kernel forwards once the terminal is ready. */
    private val autoForward: List<Int> = emptyList(),
) : KernelTransport(host, context, jumpHost, network, onRecovery, access, expectedEpoch), ForwardCapable, TmuxConnection, KernelForwardSource {
    @Volatile override var tmuxNonce: String? = null
        private set
    @Volatile override var tmuxObserverCapability: TmuxObserverCapability? = null
        private set
    override val tmuxOwnerRequired = true
    override val reportsTmux = true

    /** The guard authenticates its own cleanup after the session is gone. */
    private val guardAttempt = HostAttempt(app, access, binding) {}
    @Volatile private var guardRoot: OperationId? = null

    override suspend fun <T> admit(attempt: HostAttempt, block: suspend (Kernel, OperationId) -> T): T =
        bridge.submitGuarded(attempt, guardAttempt) { kernel, op, guard ->
            guardRoot = guard
            block(kernel, op)
        }

    override suspend fun open(kernel: Kernel, op: OperationId, seed: KernelSeed): Admission {
        val guard = checkNotNull(guardRoot)
        val client = withContext(Dispatchers.IO) { program() }
        return kernel.openMosh(op, guard, MoshOpen(seed.id, target, epoch, startupCommand, observerNonce,
            suppressLogin, client, moshText(), seed.text, seed.size, seed.cursor, seed.colors,
            autoForward.map { it.toUShort() }))
    }

    private fun template(id: Int, placeholder: String): String =
        LocaleManager.localizedContext(app).getString(id).replace("%1\$d", placeholder).replace("%1\$s", placeholder)

    private fun moshText(): MoshText {
        val status = TerminalSession.statusText
        return MoshText(
            failed = status.connectFailed("{reason}"),
            unavailable = app.localized(R.string.mosh_unavailable),
            serverMissing = app.localized(R.string.mosh_server_missing),
            bootstrapTimeout = app.localized(R.string.mosh_bootstrap_timeout, BOOTSTRAP_TIMEOUT_SECONDS),
            unparsed = app.localized(R.string.mosh_bootstrap_unparsed),
            serverExitStatus = template(R.string.mosh_server_exit_status, "{code}"),
            connectFailed = template(R.string.mosh_connect_failed, "{reason}"),
            viaNetwork = network?.takeIf { jumpHost == null }?.let { app.localized(R.string.net_via, it.name) }.orEmpty(),
            bootstrapping = app.localized(R.string.mosh_bootstrapping),
            clientStarting = template(R.string.mosh_client_starting, "{port}"),
        )
    }

    override fun text(): TerminalText {
        val status = TerminalSession.statusText
        val errors = mapOf(
            "Auth" to R.string.ssh_auth_failed, "Protocol" to R.string.ssh_protocol_error,
            "Timeout" to R.string.net_err_timeout, "Refused" to R.string.net_err_target_refused,
            "Unreachable" to R.string.net_err_target_unreachable, "Reset" to R.string.ssh_connection_reset,
            "UnknownHost" to R.string.ssh_unknown_host,
            "Cancelled" to R.string.tailscale_ssh_auth_cancelled,
            "TimedOut" to R.string.tailscale_ssh_auth_timed_out,
            "Rejected" to R.string.tailscale_ssh_auth_rejected,
        ).mapValues { status.connectFailed(app.localized(it.value)) }
        return TerminalText("", status.connectFailed(app.localized(R.string.session_connect_failed)), errors,
            app.sshDisconnectText(null), status.sessionEnded(0), status.sessionEnded(1), "",
            template(R.string.term_session_ended_code, "{code}"), template(R.string.term_session_ended_signal, "{signal}"))
    }

    override fun onReady(snapshot: TerminalProjection) {
        tmuxNonce = snapshot.nonce
        tmuxObserverCapability = when (snapshot.capability) {
            TmuxCapability.SUPPORTED -> TmuxObserverCapability.Supported
            TmuxCapability.UNSUPPORTED -> TmuxObserverCapability.Unsupported
            TmuxCapability.FAILURE -> TmuxObserverCapability.Failure
            null -> null
        }
    }

    override fun recovery(snapshot: TerminalProjection, failure: Throwable?): NetworkRecovery? =
        if (snapshot.failureKey == SERVER_MISSING) NetworkRecovery(RecoveryKind.USE_SSH) else super.recovery(snapshot, failure)

    override suspend fun forwardSession(): TerminalHandle? = awaitForwardSession()
    override val forwardScope: CoroutineScope get() = bridge.scope
    override fun overflowed(port: Int) = forwardOverflowed(port)

    override fun acquireForwardClient(): ForwardClient? =
        usableHandle()?.let { KernelForward(it, bridge.scope) { usable } }
    override fun releaseForwardClient(client: ForwardClient) { (client as KernelForward).release() }

    /** The packaged client, or `null` when this install has none. */
    private fun program(): MoshProgram? {
        val home = app.filesDir.absolutePath
        val locale = listOf("TERM=xterm-256color", "LANG=en_US.UTF-8", "LC_ALL=en_US.UTF-8", "LC_CTYPE=en_US.UTF-8", "HOME=$home")
        // An installed client uses its own system's terminal database.
        clientOverride?.let { return MoshProgram(it, home, locale + "PATH=/usr/bin:/bin") }
        val path = File(app.applicationInfo.nativeLibraryDir, "libmosh-client.so")
            .takeIf { it.exists() }?.absolutePath ?: return null
        val terminfo = ensureTerminfo()
        return MoshProgram(path, home, locale + listOf("TERMINFO=${terminfo.absolutePath}", "PATH=/system/bin"))
    }

    /** The client finds no system terminal database; release the packaged one once. */
    private fun ensureTerminfo(): File {
        val dir = File(app.filesDir, "terminfo")
        val marker = File(dir, ".ok")
        if (!marker.exists()) {
            copyAsset("terminfo", app.filesDir)
            marker.writeText("1")
        }
        return dir
    }

    private fun copyAsset(path: String, destParent: File) {
        val children = runCatching { app.assets.list(path) }.getOrNull() ?: emptyArray()
        if (children.isEmpty()) {
            val outFile = File(destParent, path)
            outFile.parentFile?.mkdirs()
            app.assets.open(path).use { input -> FileOutputStream(outFile).use { input.copyTo(it) } }
        } else {
            File(destParent, path).mkdirs()
            for (c in children) copyAsset("$path/$c", destParent)
        }
    }

    internal companion object {
        private const val BOOTSTRAP_TIMEOUT_SECONDS = 10L
        private const val SERVER_MISSING = "MoshServerMissing"
        /** A test may point the transport at a client installed on its machine. */
        @Volatile var clientOverride: String? = null
    }
}
