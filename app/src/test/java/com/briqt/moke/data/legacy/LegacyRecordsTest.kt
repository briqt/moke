package com.briqt.moke.data.legacy

import android.app.Application
import androidx.datastore.preferences.core.*
import androidx.test.core.app.ApplicationProvider
import com.briqt.moke.data.*
import com.briqt.moke.sync.*
import com.briqt.moke.terminal.KnownHosts
import java.io.File
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

internal fun fixture(name: String): ByteArray =
    checkNotNull(LegacyRecordsTest::class.java.getResourceAsStream("/storage/$name")).use { it.readBytes() }

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class LegacyRecordsTest {
    private val host = Host(id = "a", privateKeyPem = "inline", passphrase = " p ")
    private val key = KeyEntry(id = deterministicKeyId("inline", " p "), name = "new", privateKeyPem = "replacement",
        passphrase = " p ", createdAt = 42)
    private val network = NetworkEntry(id = "n", name = "墨", password = "sample", controlUrl = "")
    private val seal: (String) -> String = { "sealed:$it" }
    private val open: (String) -> String = { require(it.startsWith("sealed:")); it.removePrefix("sealed:") }

    private fun decode(kind: String, raw: String): String {
        val decoded = decodeHosts(raw, open)
        if (decoded.unreadable) return "unreadable"
        val array = JSONArray(decoded.json)
        val records = when (kind) {
            "hosts" -> (0 until array.length()).map { Host.fromJson(array.getJSONObject(it)).toJson() }
            "networks" -> parseNetworks(decoded.json).map { it.toJson() }
            else -> parseKeys(decoded.json).map { it.toJson() }
        }
        return JSONArray(records).toString()
    }

    // Opt in with a new empty output directory. Normal tests only read packaged files.
    @Test(timeout = 30_000) fun generateSamples(): Unit = runBlocking {
        val path = System.getenv("MOKE_WRITE_SAMPLES") ?: return@runBlocking
        val dir = File(path)
        check(dir.mkdirs())
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        fun prefs(name: String) = PreferenceDataStoreFactory.create(scope = scope) {
            dir.resolve("$name.preferences_pb")
        }
        try {
            withTimeout(15_000) {
                val hosts = prefs("hosts")
                val keys = prefs("keys")
                val networks = prefs("networks")
                val hs = HostStore(hosts, seal, open)
                val ks = KeyStore(keys, seal, open)
                check(hs.save(listOf(host)))
                check(ks.save(listOf(key)))
                check(NetworkStore(networks, seal, open).save(listOf(network)))
                for ((name, store) in listOf("hosts" to hosts, "keys" to keys, "networks" to networks)) {
                    val field = stringPreferencesKey(name + "_json")
                    val raw = open(store.data.first()[field]!!)
                    prefs("$name-plain").edit { it[field] = "  $raw" }
                }
                val sync = SyncConfigStore(prefs("sync"), seal, open)
                val dav = WebDavConfig("sample", "", "value")
                check(sync.save(SyncSettings(dav, "sample")))
                sync.recordBackup(dav, 1234567890123)
                val settings = prefs("layout")
                val layout = SettingsStore(dir, settings)
                settings.edit { p ->
                    for (field in SettingsStore::class.java.declaredFields.filter { it.type == Preferences.Key::class.java }) {
                        field.isAccessible = true
                        val name = (field.get(layout) as Preferences.Key<*>).name
                        when (field.genericType.typeName.substringAfterLast('.').removeSuffix(">")) {
                            "Boolean" -> p[booleanPreferencesKey(name)] = true
                            "Integer" -> p[intPreferencesKey(name)] = 13
                            "Long" -> p[longPreferencesKey(name)] = 123L
                            "Float" -> p[floatPreferencesKey(name)] = 13.5f
                            "String" -> p[stringPreferencesKey(name)] = "value"
                            else -> error(name)
                        }
                    }
                }
                layout.setHostGroupOrder(listOf("group"))
                layout.setHostCollapsedGroups(setOf("group"))
                layout.setDanglingJumpsCleared()
                val app = ApplicationProvider.getApplicationContext<Application>()
                check(KnownHosts(app).replaceAll(mapOf("record" to "sample")))
                File(app.applicationInfo.dataDir, "shared_prefs/moke_known_hosts.xml").copyTo(dir.resolve("trust.xml"))
                val samples = mapOf(
                    "hosts" to listOf("""[{"id":"a","port":"12.5","label":null,"group":true,"password":123,"authType":"?","useMosh":"TRUE","lastConnectedAt":"1234567890123","extra":{"n":7}}]""",
                        """[{"id":"b","hostProtocol":"TELNET","password":"drop","privateKeyPem":"drop","persistence":"TMUX"}]""",
                        "[]", " ", "[1]", "{}", "["),
                    "keys" to listOf("""[{"privateKeyPem":"inline","passphrase":" p "},{"privateKeyPem":"inline","passphrase":" p "},{"id":"empty"}]"""),
                    "networks" to listOf("""[{"id":"n","name":42,"revision":-1,"proxyType":"?","controlUrl":""}]""")
                )
                val cases = JSONArray()
                samples.forEach { (kind, inputs) -> inputs.forEach { raw ->
                    cases.put(JSONObject().put("kind", kind).put("raw", raw).put("expected", decode(kind, raw)))
                } }
                dir.resolve("records.json").writeText(cases.toString(2))
                val bundle = SyncBundle(BundleMeta("1", "android", "", "2000-01-01T00:00:00Z"),
                    listOf(host.copy(privateKeyPem = "", passphrase = "", keyId = key.id, lastConnectedAt = 5)),
                    emptyList(), emptyList(), listOf(network), emptyMap(), emptyMap(), null, listOf(key))
                val body = bundle.toJson()
                dir.resolve("backup.json").writeText(body.toString())
                body.put("keys", JSONArray())
                dir.resolve("empty-keys.json").writeText(body.toString())
                body.remove("keys")
                dir.resolve("no-keys.json").writeText(body.toString())
                dir.resolve("future.json").writeText(body.put("format", 2).toString())
                // The historical migration output is intentionally frozen separately.
            }
        } finally {
            scope.coroutineContext.job.cancelAndJoin()
        }
    }

    @Test(timeout = 20_000) fun readFrozenRecords(): Unit = runBlocking {
        withTimeout(10_000) {
            val dir = java.nio.file.Files.createTempDirectory("saved").toFile()
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            try {
                for ((kind, expected) in listOf("hosts" to host.toJson(), "keys" to key.toJson(), "networks" to network.toJson())) {
                    for (suffix in listOf("", "-plain")) {
                        val name = "$kind$suffix.preferences_pb"
                        val file = dir.resolve(name).apply { writeBytes(fixture(name)) }
                        val store = PreferenceDataStoreFactory.create(scope = scope) { file }
                        val raw = checkNotNull(store.data.first()[stringPreferencesKey(kind + "_json")])
                        assertEquals(JSONArray().put(expected).toString(), decode(kind, raw))
                    }
                }
            } finally {
                scope.coroutineContext.job.cancelAndJoin()
                dir.deleteRecursively()
            }
        }
        val rows = JSONArray(fixture("records.json").decodeToString())
        for (i in 0 until rows.length()) {
            val row = rows.getJSONObject(i)
            assertEquals(row.getString("expected"), decode(row.getString("kind"), row.getString("raw")))
        }
        val old = Host.fromJson(JSONObject(fixture("original-migration.json").decodeToString()))
        assertEquals(host.copy(privateKeyPem = "", passphrase = "", keyId = key.id), old)
        val backup = SyncBundle.decode(fixture("backup.json"))
        assertEquals(key, backup.keys.single())
        assertEquals("", backup.hosts.single().privateKeyPem)
        assertTrue(SyncBundle.decode(fixture("empty-keys.json")).keys.isEmpty())
        assertEquals("replacement", SyncBundle.decode(fixture("no-keys.json")).keys.single().privateKeyPem)
        assertThrows(SyncBundle.NewerFormatException::class.java) { SyncBundle.decode(fixture("future.json")) }
    }
}
