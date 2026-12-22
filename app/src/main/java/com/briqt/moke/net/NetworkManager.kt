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
        fun from(failure: NetworkFailure.Failed, network: NetworkSummary) = NetworkException(failure.code, network, "")
    }
}

/** Network commands and presentation for the current application binding. */
class NetworkManager(private val app: MokeApplication) {
    suspend fun devices(entry: NetworkSummary): List<TailnetDevice> = try {
        val (kernel, root) = app.kernelHost.networkBinding()
        val peers = kernel.networkDevices(root, entry.id)
        if (app.kernelHost.networkSource != root) throw kotlinx.coroutines.CancellationException("Network binding changed")
        peers.map { TailnetDevice(it.id, it.hostname, it.dnsName, it.ips, it.os, it.online, it.tailscaleSsh) }
    } catch (e: NetworkFailure.Failed) {
        throw NetworkException.from(e, entry)
    }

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
