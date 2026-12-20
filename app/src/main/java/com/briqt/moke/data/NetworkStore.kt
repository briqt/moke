package com.briqt.moke.data

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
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

internal val Context.networkDataStore: DataStore<Preferences> by preferencesDataStore(name = "moke_networks")

/** Encrypted network settings. Failed reads and failed encryption never replace the stored data. */
@OptIn(ExperimentalCoroutinesApi::class)
class NetworkStore internal constructor(
    private val dataStore: DataStore<Preferences>,
    private val decrypt: (String) -> String,
) {
    constructor(context: Context) : this(context.networkDataStore, CredentialCrypto::decrypt)

    private val key = stringPreferencesKey("networks_json")
    private val reads = MutableStateFlow(0)
    private val decoded: Flow<DecodedHosts> = reads.flatMapLatest {
        dataStore.data.map { decode(it[key]) }
            .catch { emit(DecodedHosts("[]", true)) }
    }.flowOn(Dispatchers.IO)

    val state: Flow<ListState<NetworkEntry>> = decoded.map { d ->
        if (d.unreadable) ListState.Unreadable else ListState.Ready(parseNetworks(d.json))
    }

    fun refresh() { reads.update { it + 1 } }
    private fun decode(raw: String?): DecodedHosts = decodeHosts(raw, decrypt)
}

internal fun parseNetworks(json: String): List<NetworkEntry> = runCatching {
    val arr = JSONArray(json)
    (0 until arr.length()).map { NetworkEntry.fromJson(arr.getJSONObject(it)) }
}.getOrDefault(emptyList())
