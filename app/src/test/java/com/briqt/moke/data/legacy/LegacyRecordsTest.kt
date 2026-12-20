package com.briqt.moke.data.legacy

import android.app.Application
import androidx.datastore.preferences.core.*
import com.briqt.moke.data.*
import com.briqt.moke.sync.*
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
