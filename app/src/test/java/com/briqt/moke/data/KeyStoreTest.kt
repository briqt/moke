package com.briqt.moke.data

import kotlinx.coroutines.flow.first
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Test

class KeyStoreTest {
    private val entryA = KeyEntry(
        id = "key-a",
        name = "Work Key",
        privateKeyPem = "-----BEGIN OPENSSH PRIVATE KEY-----\nAAA\n-----END OPENSSH PRIVATE KEY-----",
        passphrase = "secret",
        publicKey = "ssh-ed25519 AAA Work Key",
        fingerprint = "SHA256:abc123",
        algorithmLabel = "Ed25519",
        createdAt = 1_700_000_000_000L,
    )
    @Test
    fun `KeyEntry JSON round trip preserves all fields`() {
        assertEquals(entryA, KeyEntry.fromJson(JSONObject(entryA.toJson().toString())))
    }

    @Test
    fun `KeyEntry fromJson derives deterministic id when id is missing or blank and skips empty entries`() {
        val missingIdJson = JSONObject()
            .put("name", "Recovered Key")
            .put("privateKeyPem", "  ${entryA.privateKeyPem}\r\n")
            .put("passphrase", entryA.passphrase)
        val blankIdJson = JSONObject(missingIdJson.toString()).put("id", "   ")

        val expectedId = deterministicKeyId(entryA.privateKeyPem, entryA.passphrase)
        val first = KeyEntry.fromJson(missingIdJson)
        val second = KeyEntry.fromJson(missingIdJson)
        val fromBlank = KeyEntry.fromJson(blankIdJson)

        assertEquals(expectedId, first.id)
        assertEquals(expectedId, second.id)
        assertEquals(expectedId, fromBlank.id)

        val noPemNoId = KeyEntry.fromJson(JSONObject().put("name", "Broken"))
        assertEquals("", noPemNoId.id)

        val parsed = parseKeys(
            JSONArray()
                .put(missingIdJson)
                .put(blankIdJson)
                .put(JSONObject().put("name", "Broken"))
                .toString(),
        )
        assertEquals(1, parsed.size)
        assertEquals(expectedId, parsed.single().id)
    }
}
