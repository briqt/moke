package com.briqt.moke.net

import com.briqt.moke.core.uniffi.RouteAuth
import com.briqt.moke.core.uniffi.RouteEndpoint
import com.briqt.moke.core.uniffi.RouteHost
import com.briqt.moke.core.uniffi.RouteNetwork
import com.briqt.moke.core.uniffi.RouteNetworkConfig
import com.briqt.moke.core.uniffi.RouteUriParts
import com.briqt.moke.core.uniffi.controlUrlHasPrivateParts
import com.briqt.moke.core.uniffi.generatedDeviceName
import com.briqt.moke.core.uniffi.tmuxTargetStamp
import com.briqt.moke.data.NetworkEntry
import com.briqt.moke.data.NetworkKind
import com.briqt.moke.data.routeSpec
import com.briqt.moke.data.summary
import com.briqt.moke.ui.FormValidation
import com.briqt.moke.ui.MokeViewModel
import com.briqt.moke.ui.tailnetPhase
import java.net.URI
import java.net.URISyntaxException
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Test

/** The network rules as they stand, checked against the frozen samples the shared core is held to. */
class NetworkSamplesTest {
    private fun lines(name: String): List<String> =
        checkNotNull(javaClass.getResource("/network/$name")).readText().lines().filter { it.isNotEmpty() && !it.startsWith("#") }

    @Test fun controlUrls() {
        val host = RouteHost("h", RouteEndpoint("server", 22, "user"), false, false, RouteAuth.Password, "", "n")
        fun stamp(url: String, parts: RouteUriParts?) =
            tmuxTargetStamp(host, null, RouteNetwork("n", 1, RouteNetworkConfig.Tailscale(url, parts)))
        for (line in lines("control-urls.jsonl")) {
            val row = JSONObject(line)
            val raw = row.getString("raw")
            val uri = try { URI(raw.trim()) } catch (_: URISyntaxException) { null }
            val expected = row.optJSONObject("uri")
            if (expected == null) {
                assertEquals(raw, null, uri)
            } else {
                checkNotNull(uri) { raw }
                val actual = mapOf(
                    "scheme" to uri.scheme, "userInfo" to uri.rawUserInfo, "host" to uri.host, "port" to uri.port,
                    "authority" to uri.rawAuthority, "path" to uri.rawPath, "query" to uri.rawQuery, "fragment" to uri.rawFragment,
                )
                assertEquals(raw, expected.keys().asSequence().toSet(), actual.keys)
                actual.forEach { (key, value) -> assertEquals("$raw $key", expected.opt(key).takeUnless { it == JSONObject.NULL }, value) }
            }
            val private = row.getBoolean("private")
            assertEquals(raw, private, controlUrlHasPrivateParts(raw))
            assertEquals(raw, row.getBoolean("form"), FormValidation.controlUrl(raw))
            val parts = uri?.let { u -> u.scheme?.let { s -> u.host?.let { RouteUriParts(s, it, u.port, u.rawPath.orEmpty(), u.rawQuery) } } }
            val route = NetworkEntry(id = "n", kind = NetworkKind.TAILSCALE, controlUrl = raw).summary().routeSpec().config
            assertEquals(raw, if (private) RouteNetworkConfig.InvalidControl else RouteNetworkConfig.Tailscale(raw, null), route)
            // Without parts the address is compared trimmed and verbatim, so equal stamps mean equal normalized forms.
            assertEquals(raw, stamp(row.getString("normalized"), null), stamp(raw, parts))
        }
    }

    @Test fun errorCodes() {
        val network = NetworkEntry(id = "n").summary()
        for (line in lines("codes.tsv")) {
            val (code, recovery) = line.split('\t')
            assertEquals(code, recovery, NetworkException(code, network, "detail").recovery?.kind?.name ?: "-")
        }
        for (line in lines("errors.jsonl")) {
            val row = JSONObject(line)
            val error = NetworkException.from(Exception(row.getString("message")), network)
            assertEquals(line, row.getString("code"), error.code)
            assertEquals(line, "${error.code}: ${row.getString("detail")}", error.message)
        }
    }

    @Test fun deviceListings() {
        for (line in lines("devices.jsonl")) {
            val row = JSONObject(line)
            val devices = runCatching { parseTailnetDevices(row.getString("input")) }.getOrNull()
            val expected = row.optJSONArray("devices")
            if (expected == null) {
                assertEquals(line, null, devices)
                continue
            }
            checkNotNull(devices) { line }
            assertEquals(line, (0 until expected.length()).map { expected.getJSONObject(it).let { d ->
                TailnetDevice(d.getString("id"), d.getString("hostname"), d.getString("dnsName"), d.getJSONArray("ips").strings(),
                    d.getString("os"), d.getBoolean("online"), d.getBoolean("tailscaleSsh")) to (d.getString("address") to d.getString("name"))
            } }, devices.map { it to (it.address to it.name) })
            val filters = row.getJSONObject("filters")
            for (query in filters.keys()) {
                assertEquals("$line / $query", filters.getJSONArray(query).strings(), filterTailnetDevices(devices, query).map { it.id })
            }
        }
    }

    @Test fun defaultDeviceNames() {
        for (line in lines("device-names.jsonl")) {
            val row = JSONObject(line)
            assertEquals(line, row.getString("name"), defaultDeviceNameForModel(row.getString("model")))
        }
    }

    @Test fun generatedDeviceNames() {
        for (line in lines("device-names.jsonl")) {
            val row = JSONObject(line)
            assertEquals(line, row.getString("name"), generatedDeviceName(row.getString("model")))
        }
    }

    @Test fun tailnetPhases() {
        val network = NetworkEntry(id = "t", kind = NetworkKind.TAILSCALE).summary()
        for (line in lines("phases.tsv")) {
            val (status, flow, remembered, loggedIn, persisted, phase) = line.split('\t')
            val node = if (status == "-") null else NetworkManager.NodeStatus(
                status.substringBefore('+'), emptyList(), "", "", status.endsWith("+expired"), status.endsWith("+ever"), 0,
            )
            val login = when (flow) {
                "busy" -> MokeViewModel.LoginFlow()
                "url" -> MokeViewModel.LoginFlow(url = "https://login.example/a")
                "idle" -> MokeViewModel.LoginFlow(busy = false, error = "failed")
                else -> null
            }
            val live = MokeViewModel.NetworkLive(
                loggedIn = if (loggedIn == "-") emptyMap() else mapOf("t" to (loggedIn == "1")),
                status = node?.let { mapOf("t" to it) }.orEmpty(),
                expired = if (remembered == "1") setOf("t") else emptySet(),
            )
            assertEquals(line, phase, tailnetPhase(network, live, login, persisted == "1").name)
        }
    }

    private fun JSONArray.strings() = (0 until length()).map { getString(it) }

    private operator fun <T> List<T>.component6(): T = this[5]
}
