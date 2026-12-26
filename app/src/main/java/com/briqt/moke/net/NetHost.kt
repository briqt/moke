package com.briqt.moke.net

import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import com.briqt.moke.BuildConfig
import com.briqt.moke.core.uniffi.NetCall
import com.briqt.moke.core.uniffi.NetReply
import com.briqt.moke.go.netbridge.Netbridge
import com.briqt.moke.go.netbridge.StateStore
import com.briqt.moke.move.Identities
import java.io.File
import java.io.IOException
import java.nio.file.FileAlreadyExistsException
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.BasicFileAttributes
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantReadWriteLock
import kotlin.concurrent.read
import kotlin.concurrent.write
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject

/** Keep the generated request's string representation free of authentication bytes. */
class LocalRelayMaterial internal constructor(internal val bytes: ByteArray) {
    override fun toString() = "LocalRelayMaterial(..)"
    internal fun clear() = bytes.fill(0)
}

/** Includes connections that already consumed their ticket. */
internal fun fileDialsDrained(root: String): Boolean = Netbridge.fileDialsDrained(root)

/** Blocking bridge operations. Configuration and result decoding stay on the host. */
internal interface NetworkBridge {
    fun initialize(snapshot: String)
    fun replaceInterfaces(snapshot: String)
    fun startNode(config: String)
    fun startProxy(config: String)
    fun stop(instance: String)
    fun logout(instance: String)
    fun loginUrl(instance: String): String
    fun status(instance: String): String
    fun peers(instance: String): String
    fun resolve(instance: String, target: String): String
    fun leases(instance: String): Long
    fun sweepTickets()
    fun dialError(username: String): String
    fun openDial(instance: String, fileRoot: String?): String
    fun cancelDial(username: String)
    fun openRelay(config: String): String
    fun startLocalRelay(relay: String, port: Long, auth: ByteArray)
    fun refreshLocalRelay(relay: String, backend: Long, request: Long, needed: Boolean): Long
    fun closeRelay(relay: String)
}

private class GoBridge(private val app: Context) : NetworkBridge {
    override fun initialize(snapshot: String) {
        Netbridge.setDebugLogging(BuildConfig.DEBUG)
        Netbridge.setStateStore(object : StateStore {
            private val stores = ConcurrentHashMap<String, TailnetStateStore>()
            private fun store(id: String) = stores.getOrPut(id) { TailnetStateStore(app) }
            override fun read(networkID: String, key: String) = store(networkID).read(networkID, key)
            override fun write(networkID: String, key: String, value: ByteArray?) =
                store(networkID).write(networkID, key, value)
        })
        Netbridge.setLogsDir(File(app.noBackupFilesDir, "ts-logs").absolutePath)
        Netbridge.setTrustAnchors(NetworkManager.systemTrustAnchors())
        Netbridge.initialize(snapshot)
    }

    override fun replaceInterfaces(snapshot: String) = Netbridge.replaceInterfaces(snapshot)
    override fun startNode(config: String) = Netbridge.startNode(config)
    override fun startProxy(config: String) = Netbridge.startProxy(config)
    override fun stop(instance: String) = Netbridge.stop(instance)
    override fun logout(instance: String) = Netbridge.logout(instance)
    override fun loginUrl(instance: String): String = Netbridge.loginURL(instance)
    override fun status(instance: String): String = Netbridge.nodeStatus(instance)
    override fun peers(instance: String): String = Netbridge.nodePeers(instance)
    override fun resolve(instance: String, target: String): String = Netbridge.resolveTarget(instance, target)
    override fun leases(instance: String) = Netbridge.leases(instance)
    override fun sweepTickets() = Netbridge.sweepTickets()
    override fun dialError(username: String): String = Netbridge.dialError(username)
    override fun openDial(instance: String, fileRoot: String?): String =
        if (fileRoot == null) Netbridge.openDial(instance) else Netbridge.openFileDial(instance, fileRoot)
    override fun cancelDial(username: String) = Netbridge.cancelDial(username)
    override fun openRelay(config: String): String = Netbridge.openUDPRelay(config)
    override fun startLocalRelay(relay: String, port: Long, auth: ByteArray) =
        Netbridge.startLocalRelay(relay, port, auth)
    override fun refreshLocalRelay(relay: String, backend: Long, request: Long, needed: Boolean) =
        Netbridge.refreshLocalRelay(relay, backend, request, needed)
    override fun closeRelay(relay: String) = Netbridge.closeUDPRelay(relay)
}

/**
 * Separate workers keep releases available when all ordinary calls are blocked, and the ordinary calls of every
 * network when refreshes wait for a proxy that does not answer.
 */
private object NetworkLanes {
    private fun lane(name: String, count: Int) = ThreadPoolExecutor(
        count, count, 60, TimeUnit.SECONDS, LinkedBlockingQueue(),
    ) { task -> Thread(task, "moke-net-$name").apply { isDaemon = true } }
        .apply { allowCoreThreadTimeOut(true) }.asCoroutineDispatcher()

    private val normal = lane("call", 4)
    private val release = lane("release", 2)
    private val files = lane("files", 1)
    /** As many as the kernel has out at a time, so that no refresh waits for another. */
    private val refreshes = Dispatchers.IO.limitedParallelism(64)

    fun forCall(call: NetCall) = when (call) {
        is NetCall.RefreshLocalRelay -> refreshes
        is NetCall.CancelDial, is NetCall.CloseRelay -> release
        is NetCall.MarkerRead, is NetCall.MarkerWrite, is NetCall.MarkerClear,
        is NetCall.StateExists, is NetCall.StateDelete, NetCall.RetireList, NetCall.IdentityList,
        is NetCall.RetireWrite, is NetCall.RetireClear -> files
        else -> normal
    }
}

/** Performs one operation per request. The kernel owns all leases and retries. */
internal class NetHost(
    app: Context,
    private val scope: CoroutineScope,
    private val pathChanged: suspend () -> Unit,
    private val bridge: NetworkBridge = GoBridge(app),
    private val home: () -> File = { app.noBackupFilesDir },
    private val snapshot: () -> String = { InterfaceSnapshot.collect(app) },
    private val observe: ((() -> Unit) -> Unit) = { report ->
        app.getSystemService(ConnectivityManager::class.java)?.let { watchDefaultNetwork(it, report = report) }
    },
    private val evicted: suspend (String, ULong) -> Boolean = { _, _ -> false },
    /** Whether the identities belonged to the app with the other package name already when this process began. */
    givenAway: Boolean = false,
) : Identities {
    private val files by lazy { IdentityFiles(home().toPath()) }
    private val paths = Dispatchers.IO.limitedParallelism(1)
    private class SnapshotUnavailable(cause: Throwable) : IOException("Interface snapshot unavailable", cause)

    /** Guards the bridge's start against a change that arrives meanwhile. */
    private val starting = Any()
    private var loaded = false

    /** One watch for the application. A failed registration leaves it for the next request. */
    private val watch by lazy {
        observe {
            scope.launch(paths) {
                // A bridge that is starting may have read its interfaces before this change. One that never started needs none.
                synchronized(starting) {
                    if (loaded) runCatching { bridge.replaceInterfaces(snapshot()) }
                }
                pathChanged()
            }
        }
    }

    private val initialized by lazy(starting) {
        // Watching starts before the snapshot, so no change falls between them.
        watch
        // Throwing leaves the lazy value unset for the next request.
        val initial = try {
            snapshot()
        } catch (failure: Throwable) {
            throw SnapshotUnavailable(failure)
        }
        bridge.initialize(initial)
        loaded = true
        bridge
    }

    /** Reports path changes from now on, without loading the bridge. Safe to call repeatedly. */
    suspend fun watchPaths() = withContext(Dispatchers.IO) { watch }

    /**
     * The app with the other package name has the identities, and uses the same keys: two nodes with one key keep each
     * other from working, and a logout would end both. A network that is on its way out was not handed over.
     */
    @Volatile private var given = givenAway
    /** The nodes there are, each with what starts it again. */
    private val nodes = ConcurrentHashMap<String, String>()
    /** Those that stopped without the kernel, which still counts on them. */
    private val stopped = ConcurrentHashMap<String, String>()
    /** Shared by the calls that use an identity, and held alone while that changes hands. */
    internal val identities = ReentrantReadWriteLock()

    /**
     * Leaves the identities to the app with the other package name. False if a tailnet still carries connections or is
     * just being started, and then they stay ours. A network that is on its way out was not handed over and still logs out.
     */
    override suspend fun giveAway(): Boolean = withContext(Dispatchers.IO) {
        if (!identities.writeLock().tryLock(GIVE_AWAY_MS, TimeUnit.MILLISECONDS)) return@withContext false
        try {
            check(!given)
            val leaving = files.retiring().toSet()
            for ((node, config) in nodes - leaving) {
                // This checks for connections and stops the node in one step.
                try {
                    bridge.stop(node)
                } catch (failure: Exception) {
                    if (codeOf(failure) == BUSY) return@withContext false
                    throw failure
                }
                stopped[node] = config
                nodes -= node
            }
            given = true
            true
        } finally {
            identities.writeLock().unlock()
        }
    }

    /** The identities stay ours, as in the end nothing was handed over. */
    override fun keep() = identities.write { given = false }

    /** Starts a node again that the kernel still counts on. If that fails, so does the call, and the next one tries again. */
    private fun running(instance: String): NetworkBridge = initialized.also { ready ->
        if (stopped.isNotEmpty()) identities.read {
            synchronized(stopped) {
                if (!given) stopped[instance]?.let { config ->
                    ready.startNode(config)
                    nodes[instance] = config
                    stopped -= instance
                }
            }
        }
    }

    private fun withIdentity(network: String, otherwise: NetReply, use: () -> Unit): NetReply = identities.read {
        if (given && !files.isRetiring(network)) return otherwise
        use()
        NetReply.Done
    }

    /** Of a structured failure of the bridge. */
    private fun codeOf(failure: Throwable): String? =
        runCatching { JSONObject(failure.message.orEmpty()).optString("code") }.getOrNull()?.takeIf { it.isNotBlank() }

    suspend fun answer(instance: ULong, call: NetCall, deadline: ULong = ULong.MAX_VALUE): NetReply = withContext(NetworkLanes.forCall(call)) {
        try {
            execute(instance, call, deadline)
        } catch (_: SnapshotUnavailable) {
            NetReply.NotExecuted
        } catch (_: InvalidIdentity) {
            NetReply.Error("""{"code":"INVALID_ARGUMENT","detail":"invalid network id"}""")
        } catch (failure: Throwable) {
            // Only the bridge's structured failure is suitable for the kernel.
            NetReply.Error(failure.message.takeIf { codeOf(failure) != null } ?: INTERNAL)
        }
    }

    private suspend fun execute(instance: ULong, call: NetCall, deadline: ULong): NetReply {
        when (call) {
            is NetCall.StartNode -> {
                val dir = files.path("tailnet", call.network)
                // The state callback uses the bridge instance as its directory name.
                files.path("tailnet-state", call.instance, requireDirectory = true)
                // Without a bridge no node was started, and a later request may start it.
                val ready = try { initialized } catch (_: Throwable) { return NetReply.NotExecuted }
                return withIdentity(call.network, NetReply.NotExecuted) {
                    val config = JSONObject()
                        .put("id", call.instance).put("dir", dir.toString())
                        .put("controlURL", call.control).put("hostname", call.hostname)
                    // Also if this fails: the bridge may have come as far as a node. A key is good for the first login only.
                    nodes[call.instance] = config.put("authKey", "").toString()
                    stopped -= call.instance
                    ready.startNode(config.put("authKey", call.authKey).toString())
                }
            }
            is NetCall.StartProxy -> initialized.startProxy(JSONObject()
                .put("id", call.instance).put("type", call.kind)
                .put("host", call.host).put("port", call.port.toInt())
                .put("username", call.username).put("password", call.password)
                .apply { if (call.ca.isNotEmpty()) put("tlsRootsPEM", call.ca) }.toString())
            is NetCall.Stop -> initialized.let { ready ->
                identities.read {
                    ready.stop(call.instance)
                    nodes -= call.instance
                    stopped -= call.instance
                }
            }
            // The instance of a tailnet bears the name of its network. A failed logout still ends with the identity gone here.
            is NetCall.Logout -> return withIdentity(call.instance, NetReply.Error(INTERNAL)) { running(call.instance).logout(call.instance) }
            is NetCall.LoginUrl -> return NetReply.Text(running(call.instance).loginUrl(call.instance))
            is NetCall.Status -> return NetReply.Json(running(call.instance).status(call.instance))
            is NetCall.Peers -> return NetReply.Json(running(call.instance).peers(call.instance))
            is NetCall.Resolve -> return NetReply.Text(running(call.instance).resolve(call.instance, call.target))
            is NetCall.Leases -> {
                val count = initialized.leases(call.instance)
                check(count in 0L..UInt.MAX_VALUE.toLong())
                return NetReply.Count(count.toUInt())
            }
            NetCall.SweepTickets -> initialized.sweepTickets()
            is NetCall.DialError -> return NetReply.Text(initialized.dialError(call.username))
            is NetCall.OpenDial -> {
                val root = call.fileRoot?.let { "$instance:$it" }
                val ticket = JSONObject(running(call.instance).openDial(call.instance, root))
                val address = ticket.getString("addr")
                val host = address.substringBeforeLast(':', "").removeSurrounding("[", "]")
                val port = address.substringAfterLast(':').toUShort()
                check(host.isNotEmpty() && port != 0.toUShort())
                return NetReply.Dial(host, port, ticket.getString("username"), ticket.getString("password"))
            }
            is NetCall.CancelDial -> initialized.cancelDial(call.username)
            is NetCall.OpenRelay -> {
                val config = JSONObject().put("id", call.relay).put("networkID", call.instance)
                    .put("targetHost", call.target)
                val port = JSONObject(running(call.instance).openRelay(config.toString())).getInt("localPort")
                check(port in 1..65535)
                return NetReply.Port(port.toUShort())
            }
            is NetCall.StartLocalRelay -> {
                val local = initialized
                if (android.os.SystemClock.elapsedRealtime().toULong() >= deadline) return NetReply.NotExecuted
                local.startLocalRelay(call.relay, call.port.toLong(), call.auth.bytes)
            }
            is NetCall.RefreshLocalRelay -> {
                val local = initialized
                if (android.os.SystemClock.elapsedRealtime().toULong() >= deadline) return NetReply.NotExecuted
                val backend = local.refreshLocalRelay(call.relay, call.backend.toLong(), call.request.toLong(), call.needed)
                if (backend < 0) return NetReply.Error(INTERNAL)
                return NetReply.Backend(backend.toULong())
            }
            is NetCall.CloseRelay -> initialized.closeRelay(call.relay)
            is NetCall.MarkerRead -> return NetReply.Exists(files.markerExists(call.network))
            is NetCall.MarkerWrite -> return withIdentity(call.network, NetReply.NotExecuted) { files.writeMarker("tailnet-login", call.network) }
            is NetCall.MarkerClear -> return withIdentity(call.network, NetReply.NotExecuted) { files.clearMarker("tailnet-login", call.network) }
            is NetCall.StateExists -> return NetReply.Exists(files.hasState(call.network))
            is NetCall.StateDelete -> return withIdentity(call.network, NetReply.NotExecuted) { files.deleteState(call.network) }
            NetCall.RetireList -> return NetReply.Ids(files.retiring())
            NetCall.IdentityList -> return NetReply.Ids(files.identities())
            is NetCall.RetireWrite -> return withIdentity(call.network, NetReply.NotExecuted) { files.writeMarker("tailnet-retire", call.network) }
            is NetCall.RetireClear -> return withIdentity(call.network, NetReply.NotExecuted) { files.clearMarker("tailnet-retire", call.network) }
            is NetCall.Evicted -> if (!evicted(call.network, call.epoch)) return NetReply.NotExecuted
        }
        return NetReply.Done
    }

    companion object {
        private const val GIVE_AWAY_MS = 5_000L
        private const val BUSY = "BUSY"
        const val INTERNAL = """{"code":"INTERNAL","detail":"network operation failed"}"""
    }
}

/** Reports each change of the default network after this call, but not the state the system repeats on registration. */
internal fun watchDefaultNetwork(
    manager: ConnectivityManager,
    current: () -> Network? = { manager.activeNetwork },
    report: () -> Unit,
) {
    // Looked up first: a change before the registration then differs from it.
    var network = current()
    var links = network?.let(manager::getLinkProperties)
    fun moved(to: Network?, over: LinkProperties?) {
        if (to == network && over == links) return
        network = to
        links = over
        report()
    }
    // The system delivers these one at a time, and the links of a new network always follow its arrival.
    manager.registerDefaultNetworkCallback(object : ConnectivityManager.NetworkCallback() {
        override fun onLost(lost: Network) = moved(null, null)
        override fun onLinkPropertiesChanged(changed: Network, linkProperties: LinkProperties) = moved(changed, linkProperties)
    })
}

private class InvalidIdentity : IllegalArgumentException()

private fun validId(id: String): Boolean =
    id.length in 1..64 && id.any { it != '.' } &&
        id.all { it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' || it in "-_." }

private fun checkId(id: String) {
    if (!validId(id)) throw InvalidIdentity()
}

private class IdentityFiles(private val home: Path) {
    // Only absence means empty. In particular an unreadable directory must
    // keep startup blocked until the kernel can list it successfully.
    private fun attributes(path: Path): BasicFileAttributes? = try {
        Files.readAttributes(path, BasicFileAttributes::class.java, NOFOLLOW_LINKS)
    } catch (_: NoSuchFileException) {
        null
    }

    private fun directory(name: String): Path {
        val dir = home.resolve(name)
        attributes(dir)?.let { check(it.isDirectory) }
        return dir
    }

    fun path(name: String, id: String, requireDirectory: Boolean = false): Path {
        checkId(id)
        val path = directory(name).resolve(id)
        attributes(path)?.let { check(!it.isSymbolicLink && (!requireDirectory || it.isDirectory)) }
        return path
    }

    fun markerExists(id: String): Boolean {
        val marker = attributes(path("tailnet-login", id)) ?: return false
        check(marker.isRegularFile)
        return true
    }

    fun writeMarker(name: String, id: String) {
        val file = path(name, id)
        Files.createDirectories(file.parent)
        try {
            Files.write(file, "1".toByteArray(), StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE,
                StandardOpenOption.SYNC)
        } catch (_: FileAlreadyExistsException) {
            check(attributes(file)?.isRegularFile == true)
        }
    }

    fun clearMarker(name: String, id: String) {
        val file = path(name, id)
        attributes(file)?.let { check(it.isRegularFile) }
        Files.deleteIfExists(file)
    }

    fun isRetiring(id: String): Boolean = attributes(path("tailnet-retire", id)) != null

    fun retiring(): List<String> {
        val dir = directory("tailnet-retire")
        if (attributes(dir) == null) return emptyList()
        return Files.newDirectoryStream(dir).use { entries ->
            entries.map { file ->
                val id = file.fileName.toString()
                checkId(id)
                check(attributes(file)?.isRegularFile == true)
                id
            }.sorted()
        }
    }

    /** Return names only. Legacy entries outside the accepted alphabet stay untouched. */
    fun identities(): List<String> {
        val ids = sortedSetOf<String>()
        for (name in listOf("tailnet-login", "tailnet-state", "tailnet")) {
            val dir = directory(name)
            if (attributes(dir) == null) continue
            Files.newDirectoryStream(dir).use { entries ->
                for (entry in entries) {
                    val id = entry.fileName.toString()
                    if (!validId(id)) continue
                    check(attributes(entry)?.isSymbolicLink == false)
                    ids.add(id)
                }
            }
        }
        return ids.toList()
    }

    fun hasState(id: String): Boolean {
        val state = path("tailnet-state", id)
        if (attributes(state) != null && Files.newDirectoryStream(state).use { entries ->
                entries.any { !it.fileName.toString().endsWith(".tmp") }
            }) return true
        return attributes(path("tailnet", id)) != null
    }

    fun deleteState(id: String) {
        for (name in listOf("tailnet-state", "tailnet")) {
            val root = path(name, id)
            if (attributes(root) == null) continue
            Files.walkFileTree(root, object : SimpleFileVisitor<Path>() {
                override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                    Files.delete(file)
                    return FileVisitResult.CONTINUE
                }
                override fun postVisitDirectory(dir: Path, exc: IOException?): FileVisitResult {
                    if (exc != null) throw exc
                    Files.delete(dir)
                    return FileVisitResult.CONTINUE
                }
            })
        }
    }
}
