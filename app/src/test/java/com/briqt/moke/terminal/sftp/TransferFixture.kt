package com.briqt.moke.terminal.sftp

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import com.briqt.moke.MokeApplication
import com.briqt.moke.core.uniffi.Block
import com.briqt.moke.core.uniffi.EffectiveTarget
import com.briqt.moke.core.uniffi.HostKeys
import com.briqt.moke.core.uniffi.StoreCall
import com.briqt.moke.core.uniffi.StoreReply
import com.briqt.moke.data.Host
import com.briqt.moke.data.NetworkEntry
import com.briqt.moke.data.kernel.LegacyBlobs
import com.briqt.moke.data.routeSpec
import com.briqt.moke.data.summary
import com.briqt.moke.terminal.KernelHost
import java.io.File
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.concurrent.thread
import org.json.JSONObject

internal val anyServer = HostKeys("SHA256:any", null)

/** The file at [path] as a listing of [host] shows it, whose server is [anyServer]. */
/** Deletes what is listed at [path] now. */
internal suspend fun KernelFiles.deleteListed(path: String) {
    val entry = list(RemotePath.parent(path)).entries.first { it.path == path }
    deleteEntry(entry.also { checkNotNull(it.mode) })
}

internal fun listed(host: Host, path: String, network: NetworkEntry? = null) = RemoteEntry(
    path.substringAfterLast('/'), path, false, false, 1, 1, "",
    FileOrigin(EffectiveTarget(host.summary().routeSpec(), null, network?.summary()?.routeSpec()), anyServer),
)

/** Install an isolated checkpoint file without changing the application's other stores. */
internal fun MokeApplication.transferFixture(data: DataStore<Preferences>, file: File? = null): KernelHost.StoreRequests {
    val original = kernelHost.storeRequests ?: legacyBlobs
    val adapter = LegacyBlobs(mapOf(Block.TRANSFERS to data), knownHosts, { it }, { it }, file)
    return object : KernelHost.StoreRequests {
        override suspend fun answer(request: StoreCall, authorize: () -> Boolean): StoreReply =
            if (request is StoreCall.Transfers || request is StoreCall.Resolve && request.name == Block.TRANSFERS)
                adapter.answer(request) else original.answer(request, authorize)
    }
}

/** Seed pre-existing documents for the real queue to recover. */
internal fun TransferTask.legacyDownload(): JSONObject = JSONObject()
    .put("id", id).put("hostId", hostId).put("hostLabel", hostLabel)
    .put("remotePath", remotePath).put("name", name).put("state", state.name).put("direction", "DOWNLOAD")
    .put("done", done).put("total", total).put("localUri", localUri).put("treeUri", treeUri)
    .put("sourceVerified", sourceVerified).put("remoteSize", remoteSize).put("remoteMtime", remoteMtime)
    .put("remoteUid", remoteUid?.toLong()).put("remoteGid", remoteGid?.toLong())
    .put("appendSupported", appendSupported).put("actualTreeUri", actualTreeUri)
    .put("destination", destination?.legacyDestination())

internal fun UploadDestination.legacyDestination(): JSONObject = with(checkNotNull(toCore())) {
    JSONObject().put("host", endpoint.address).put("port", endpoint.port).put("username", endpoint.username)
        .put("jumpHost", jump?.address).put("jumpPort", jump?.port).put("jumpUsername", jump?.username)
        .put("networkId", networkId).put("networkKind", networkKind).put("networkRevision", networkRevision)
        .put("proxyHost", proxyHost).put("proxyPort", proxyPort).put("proxyType", proxyType).put("controlUrl", controlUrl)
}

/** An address where one server or another answers. */
internal class Relay : AutoCloseable {
    private val local = ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))
    private val sockets = CopyOnWriteArrayList<Socket>()
    @Volatile private var server = ""
    val port get() = local.localPort

    /** Another machine takes the address over. Without [cut], what is connected stays with the earlier one. */
    fun lead(to: String, cut: Boolean = true) {
        server = to
        if (cut) sockets.forEach { it.close() }
    }

    init {
        thread(isDaemon = true) {
            while (true) {
                val peer = try { local.accept() } catch (_: IOException) { return@thread }
                val there = try { socket(server) } catch (_: IOException) { peer.close(); continue }
                sockets += listOf(peer, there)
                for ((from, to) in listOf(peer to there, there to peer)) thread(isDaemon = true) {
                    try { from.getInputStream().copyTo(to.getOutputStream()) } catch (_: IOException) { /* Closed. */ }
                    from.close()
                    to.close()
                }
            }
        }
    }
    private fun socket(at: String) = Socket(at.substringBeforeLast(':'), at.substringAfterLast(':').toInt())
    override fun close() {
        local.close()
        sockets.forEach { it.close() }
    }
}
