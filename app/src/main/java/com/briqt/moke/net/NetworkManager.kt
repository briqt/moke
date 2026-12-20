package com.briqt.moke.net

import android.content.Context
import android.net.ConnectivityManager
import android.util.Base64
import com.briqt.moke.MokeApplication
import com.briqt.moke.core.uniffi.*
import com.briqt.moke.data.NetworkKind
import com.briqt.moke.data.NetworkSummary
import java.io.IOException
import java.net.NetworkInterface
import java.security.KeyStore
import java.security.cert.X509Certificate
import java.util.Collections
import org.json.JSONArray
import org.json.JSONObject

/** 经网络建连失败的稳定错误码；[detail] 只供诊断，已去掉密钥。 */
class NetworkException(val code: String, val network: NetworkSummary, detail: String) : IOException("$code: $detail") {
    companion object {
        /** netbridge 的错误一律是 JSON `{code, detail}`；解析不了的归为 INTERNAL。 */
        fun from(t: Throwable, network: NetworkSummary): NetworkException {
            if (t is NetworkException) return t
            if (t is NetworkFailure.Failed) return NetworkException(t.code, network, "")
            val o = runCatching { JSONObject(t.message.orEmpty()) }.getOrNull()
            return NetworkException(o?.optString("code")?.ifBlank { null } ?: "INTERNAL", network, o?.optString("detail") ?: t.message.orEmpty())
        }
    }
}

/** Network commands and presentation for the current application binding. */
class NetworkManager(private val app: MokeApplication) {
    internal data class Live(
        val running: Boolean,
        val loggedIn: Boolean?,
        val expired: Boolean,
        val leases: Int,
        val status: NodeStatus?,
        val completed: NetworkCompletion?,
    )

    internal suspend fun live(entry: NetworkSummary, refresh: Boolean = false): Live {
        val (kernel, root) = app.kernelHost.storeBinding()
        val snap = kernel.networkLive(listOf(entry.id), refresh).single()
        if (!app.kernelHost.boundTo(kernel, root)) throw kotlinx.coroutines.CancellationException("Network binding changed")
        val tailnet = entry.kind == NetworkKind.TAILSCALE
        val matches = !tailnet || snap.control == null || snap.control == entry.controlUrl
        val proxyLeases = snap.proxies[entry.revision]
        val running = matches && !snap.retiring && if (tailnet) snap.running else proxyLeases != null
        val leases = if (tailnet) snap.leases.toInt() else proxyLeases?.toInt() ?: 0
        val marker = when {
            !tailnet || !matches || snap.retiring -> false
            snap.marker == LoginMarker.UNREAD -> null
            else -> snap.marker == LoginMarker.PRESENT
        }
        val state = when (snap.state) {
            NodeStateKind.NO_STATE -> "NoState"
            NodeStateKind.STARTING -> "Starting"
            NodeStateKind.NEEDS_LOGIN -> "NeedsLogin"
            NodeStateKind.NEEDS_MACHINE_AUTH -> "NeedsMachineAuth"
            NodeStateKind.RUNNING -> "Running"
            NodeStateKind.OTHER -> "Other"
            null -> null
        }
        val status = if (tailnet && running && state != null && !(state == "Running" && marker == false)) {
            NodeStatus(state, snap.ips, snap.tailnet, snap.loginName, snap.expired, snap.everLoggedIn, snap.leases.toInt())
        } else null
        return Live(running, marker, matches && snap.expired, leases, status,
            snap.completed?.takeIf { matches && !snap.retiring })
    }

    suspend fun devices(entry: NetworkSummary): List<TailnetDevice> = try {
        val (kernel, root) = app.kernelHost.networkBinding()
        val peers = kernel.networkDevices(root, entry.id)
        if (app.kernelHost.networkSource != root) throw kotlinx.coroutines.CancellationException("Network binding changed")
        peers.map { TailnetDevice(it.id, it.hostname, it.dnsName, it.ips, it.os, it.online, it.tailscaleSsh) }
    } catch (e: NetworkFailure.Failed) {
        throw NetworkException.from(e, entry)
    }

    internal suspend fun beginLogin(entry: NetworkSummary, prepared: NetworkPrepared, authKey: String, attempt: Long): String = try {
        val (kernel, root) = app.kernelHost.networkBinding()
        val url = kernel.networkLoginBegin(entry.id, attempt.toULong(), prepared, authKey)
        if (app.kernelHost.networkSource != root) throw kotlinx.coroutines.CancellationException("Network binding changed")
        url
    } catch (e: NetworkFailure.Failed) {
        throw NetworkException.from(e, entry)
    }

    internal fun endLogin(id: String, attempt: Long) = app.kernelHost.endLogin(id, attempt)

    data class NodeStatus(
        val state: String,
        val ips: List<String>,
        val tailnet: String,
        val loginName: String,
        val expired: Boolean,
        val everLoggedIn: Boolean,
        val leases: Int,
    )

    companion object {
        /** 默认本设备名：`moke-<机型>`，只留控制面接受的字符。 */
        fun defaultDeviceName(): String = generatedDeviceName(android.os.Build.MODEL)

        /** Android 的系统 + 用户信任锚（AndroidCAStore），PEM。 */
        fun systemTrustAnchors(): String {
            val ks = KeyStore.getInstance("AndroidCAStore").apply { load(null) }
            return Collections.list(ks.aliases()).mapNotNull { ks.getCertificate(it) as? X509Certificate }.joinToString("") { c ->
                "-----BEGIN CERTIFICATE-----\n" + Base64.encodeToString(c.encoded, Base64.DEFAULT) + "-----END CERTIFICATE-----\n"
            }
        }
    }
}

/** 网卡快照（netbridge 的 JSON 格式），附带当前默认路由所在网卡名（同官方 Android 客户端）。 */
object InterfaceSnapshot {
    fun collect(context: Context): String {
        val cm = context.getSystemService(ConnectivityManager::class.java)
        val list = NetworkInterface.getNetworkInterfaces()?.let { Collections.list(it) }.orEmpty().sortedBy { it.index }
        val def = runCatching { cm?.getLinkProperties(cm.activeNetwork)?.interfaceName }.getOrNull()
            ?.takeIf { n -> list.any { it.name == n } }
        val root = JSONObject()
        if (def != null) root.put("defaultInterface", def)
        return root.put("interfaces", JSONArray(list.map { i ->
            JSONObject().put("index", i.index).put("name", i.name).put("mtu", runCatching { i.mtu }.getOrDefault(0))
                .put("up", runCatching { i.isUp }.getOrDefault(false))
                .put("loopback", runCatching { i.isLoopback }.getOrDefault(false))
                .put("pointToPoint", runCatching { i.isPointToPoint }.getOrDefault(false))
                .put("multicast", runCatching { i.supportsMulticast() }.getOrDefault(false))
                .put("addresses", JSONArray(i.interfaceAddresses.mapNotNull { a ->
                    a.address?.hostAddress?.substringBefore('%')?.let { ip ->
                        JSONObject().put("ip", ip).put("prefix", a.networkPrefixLength.toInt())
                    }
                }))
        })).toString()
    }
}
