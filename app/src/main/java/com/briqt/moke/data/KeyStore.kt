package com.briqt.moke.data

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import org.json.JSONArray
import org.json.JSONObject

data class KeyEntry(
    val id: String = UUID.randomUUID().toString(),
    val name: String = "",
    val privateKeyPem: String = "",
    val passphrase: String = "",
    val publicKey: String = "",
    val fingerprint: String = "",
    val algorithmLabel: String = "",
    val createdAt: Long = System.currentTimeMillis(),
) {
    override fun toString(): String = "KeyEntry(id=$id)"

    fun toJson(): JSONObject = JSONObject().apply {
        put("id", id)
        put("name", name)
        put("privateKeyPem", privateKeyPem)
        put("passphrase", passphrase)
        put("publicKey", publicKey)
        put("fingerprint", fingerprint)
        put("algorithmLabel", algorithmLabel)
        put("createdAt", createdAt)
    }

    companion object {
        fun fromJson(o: JSONObject): KeyEntry {
            val privateKeyPem = o.optString("privateKeyPem", "")
            val passphrase = o.optString("passphrase", "")
            val rawId = o.optString("id", "").trim()
            val normalizedPem = normalizeKeyPem(privateKeyPem)
            val id = when {
                rawId.isNotEmpty() -> rawId
                normalizedPem.isNotEmpty() -> deterministicKeyId(normalizedPem, passphrase)
                else -> ""
            }
            return KeyEntry(
                id = id,
                name = o.optString("name", ""),
                privateKeyPem = privateKeyPem,
                passphrase = passphrase,
                publicKey = o.optString("publicKey", ""),
                fingerprint = o.optString("fingerprint", ""),
                algorithmLabel = o.optString("algorithmLabel", ""),
                createdAt = o.optLong("createdAt", 0L),
            )
        }
    }
}

internal val Context.keyDataStore: DataStore<Preferences> by preferencesDataStore(name = "moke_keys")

/** Encrypted SSH key store. Unreadable storage and encryption failures never overwrite stored data. */
@OptIn(ExperimentalCoroutinesApi::class)
class KeyStore internal constructor(
    private val dataStore: DataStore<Preferences>,
    private val decrypt: (String) -> String,
) {
    constructor(context: Context) : this(context.keyDataStore, CredentialCrypto::decrypt)

    private val key = stringPreferencesKey("keys_json")
    private val reads = MutableStateFlow(0)
    private val decoded: Flow<DecodedHosts> = reads.flatMapLatest {
        dataStore.data.map { decode(it[key]) }
            .catch { emit(DecodedHosts("[]", true)) }
    }.flowOn(Dispatchers.IO)

    val state: Flow<ListState<KeyEntry>> = decoded.map { d ->
        if (d.unreadable) ListState.Unreadable else ListState.Ready(parseKeys(d.json))
    }

    fun refresh() { reads.update { it + 1 } }
    private fun decode(raw: String?): DecodedHosts = decodeHosts(raw, decrypt)
}

internal fun parseKeys(json: String): List<KeyEntry> = runCatching {
    val arr = JSONArray(json)
    (0 until arr.length())
        .mapNotNull { i ->
            arr.optJSONObject(i)?.let(KeyEntry::fromJson)?.takeIf {
                it.id.isNotBlank() && normalizeKeyPem(it.privateKeyPem).isNotEmpty()
            }
        }
        .distinctBy { it.id }
}.getOrDefault(emptyList())

fun normalizeKeyPem(pem: String): String =
    pem.removePrefix("\uFEFF").replace("\r\n", "\n").replace('\r', '\n').trim()
