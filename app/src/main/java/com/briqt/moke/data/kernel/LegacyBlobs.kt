package com.briqt.moke.data.kernel

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.*
import androidx.datastore.preferences.preferencesDataStoreFile
import com.briqt.moke.core.uniffi.Block
import com.briqt.moke.core.uniffi.StoreCall
import com.briqt.moke.core.uniffi.StoreReply
import com.briqt.moke.core.uniffi.TransferBlock
import com.briqt.moke.data.*
import com.briqt.moke.sync.discardDamagedSync
import com.briqt.moke.sync.syncDataStore
import com.briqt.moke.terminal.KernelHost
import com.briqt.moke.terminal.KnownHosts
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.security.MessageDigest
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

/** The one key of each store that holds a sealed document. */
internal val documentKeys = mapOf(Block.HOSTS to "hosts_json", Block.NETWORKS to "networks_json",
    Block.KEYS to "keys_json", Block.SYNC to "config").mapValues { stringPreferencesKey(it.value) }

/** Physical file mapping. Only the caller decides which records to change. */
internal class LegacyBlobs(
    internal val stores: Map<Block, DataStore<Preferences>>,
    private val known: KnownHosts,
    private val encrypt: (String) -> String,
    private val decrypt: (String) -> String,
    private val transferFile: File? = null,
    /** Removes the copies kept of a damaged sync file. */
    private val discardSyncCopies: () -> Unit = {},
) : KernelHost.StoreRequests {
    constructor(context: Context, known: KnownHosts) : this(
        mapOf(Block.HOSTS to context.dataStore, Block.NETWORKS to context.networkDataStore,
            Block.KEYS to context.keyDataStore, Block.LAYOUT to context.settingsDataStore,
            Block.SYNC to context.syncDataStore,
            Block.TRANSFERS to transferPreferences(context.preferencesDataStoreFile("moke_transfers"))),
        known, CredentialCrypto::encrypt, CredentialCrypto::decrypt, context.preferencesDataStoreFile("moke_transfers"),
        context::discardDamagedSync,
    )

    private var transfers = TransferFile(transferFile)
    private class Slot {
        val mutex = Mutex()
        var last = 0uL
        var fence = 0uL
        var outcome: StoreReply = StoreReply.NotApplied
    }
    private val slots = Block.entries.associateWith { Slot() }
    private val rounds = Any()
    private val sealing = Mutex()
    private var active = 0uL
    private var sealedThrough = 0uL

    private fun enter(round: ULong) = synchronized(rounds) {
        if (round <= sealedThrough || active != 0uL && active != round) false
        else { active = round; true }
    }

    private suspend fun seal(round: ULong): StoreReply = sealing.withLock {
        synchronized(rounds) {
            if (round <= sealedThrough) return StoreReply.Sealed
            if (active != 0uL && active != round) return StoreReply.Refused
            active = round
            sealedThrough = round
        }
        // A write may have outlived the coroutine waiting for its receipt.
        for (slot in slots.values) slot.mutex.withLock {
            slot.last = 0uL
            slot.fence = 0uL
            slot.outcome = StoreReply.NotApplied
        }
        transfers = TransferFile(transferFile)
        synchronized(rounds) { active = 0uL }
        StoreReply.Sealed
    }

    override suspend fun answer(request: StoreCall, authorize: () -> Boolean): StoreReply = withContext(NonCancellable) {
        val (name, round) = when (request) {
            is StoreCall.Transfers -> Block.TRANSFERS to request.round
            is StoreCall.Read -> request.name to request.round
            is StoreCall.Resolve -> request.name to request.round
            is StoreCall.Write -> request.name to request.round
            is StoreCall.Seal -> return@withContext seal(request.round)
        }
        val slot = slots.getValue(name)
        slot.mutex.withLock {
            if (!enter(round)) return@withLock StoreReply.Refused
            if (name == Block.TRANSFERS && request !is StoreCall.Transfers && request !is StoreCall.Resolve) {
                return@withLock StoreReply.Refused
            }
            when (request) {
                is StoreCall.Transfers -> {
                    suspend fun apply() = transfers.apply(request.run, request.op, stores[name])
                    if (request.op is TransferBlock.Write) {
                        if (!transfers.writable(request.run)) return@withLock StoreReply.Refused
                        slot.commit(request.commit) {
                            try {
                                apply()
                            } catch (e: Exception) {
                                if (e is IOException) StoreReply.Io else StoreReply.Refused
                            }
                        }
                    } else try { apply() } catch (_: Exception) { StoreReply.Io }
                }
                is StoreCall.Read -> try {
                    if (name == Block.TRUST) trust(null, authorize)
                    else read(name, stores.getValue(name).data.first())
                } catch (_: Exception) { StoreReply.Io }
                is StoreCall.Resolve -> {
                    if (slot.last == request.commit) slot.outcome
                    else {
                        slot.fence = maxOf(slot.fence, request.commit)
                        StoreReply.NotApplied
                    }
                }
                is StoreCall.Write -> slot.commit(request.commit) {
                    if (name == Block.TRUST) trust(request, authorize) else write(request)
                }
                is StoreCall.Seal -> error("Unexpected seal")
            }
        }
    }

    private val order = stringPreferencesKey("host_group_order")
    private val collapsed = stringPreferencesKey("host_collapsed_groups")

    private suspend fun Slot.commit(id: ULong, write: suspend () -> StoreReply): StoreReply {
        if (id <= fence || id < last) return StoreReply.Refused
        if (id == last) return outcome
        val result = try { write() } catch (_: Exception) { StoreReply.Io }
        last = id
        outcome = result
        return result
    }

    private fun physical(name: Block, prefs: Preferences): ULong =
        if (name == Block.LAYOUT) physicalVersion(prefs[order], prefs[collapsed])
        else physicalVersion(prefs[documentKeys.getValue(name)])

    internal fun read(name: Block, prefs: Preferences): StoreReply {
        val v = physical(name, prefs)
        if (name == Block.LAYOUT) {
            if (prefs[order] == null && prefs[collapsed] == null) return StoreReply.Missing(v)
            fun list(s: String?) = runCatching { JSONArray(s ?: "[]") }.getOrElse { JSONArray() }
            val doc = JSONObject().put("groupOrder", list(prefs[order])).put("collapsedGroups", list(prefs[collapsed]))
            return StoreReply.Present(v, doc.toString().encodeToByteArray())
        }
        val raw = prefs[documentKeys.getValue(name)] ?: return StoreReply.Missing(v)
        val plain = if (name == Block.SYNC) {
            // Present without content: the kernel reads it again, or replaces this version.
            try { decrypt(raw) } catch (_: Exception) { return StoreReply.Present(v, ByteArray(0)) }
        } else {
            val decoded = decodeHosts(raw, decrypt)
            if (decoded.unreadable) return StoreReply.Unreadable
            decoded.json
        }
        return StoreReply.Present(v, plain.encodeToByteArray())
    }

    private suspend fun write(call: StoreCall.Write): StoreReply {
        val name = call.name
        var result: StoreReply = StoreReply.Conflict
        stores.getValue(name).edit { prefs ->
            if (physical(name, prefs) != call.expected) return@edit
            val doc = call.bytes?.decodeToString(throwOnInvalidSequence = true)
            if (name == Block.LAYOUT) {
                val layout = JSONObject(requireNotNull(doc))
                prefs[order] = (layout.optJSONArray("groupOrder") ?: JSONArray()).toString()
                prefs[collapsed] = (layout.optJSONArray("collapsedGroups") ?: JSONArray()).toString()
            } else {
                val key = documentKeys.getValue(name)
                if (name != Block.SYNC && decodeHosts(prefs[key], decrypt).unreadable) {
                    result = StoreReply.Unreadable
                    return@edit
                }
                if (doc == null) {
                    require(name == Block.SYNC)
                    // First, and as part of this write: with the setup gone, nothing would ask for it again.
                    discardSyncCopies()
                    prefs.remove(key)
                } else {
                    prefs[key] = try { encrypt(doc) } catch (_: Exception) {
                        result = StoreReply.SealFailed
                        return@edit
                    }
                }
                if (name == Block.SYNC) prefs.clearStartedOver()
            }
            result = StoreReply.Durable(physical(name, prefs))
        }
        return result
    }

    private fun trust(call: StoreCall.Write?, authorize: () -> Boolean): StoreReply = known.withRecords { current, save ->
        fun encode(values: Map<String, String>) = JSONObject(values.toSortedMap()).toString()
        val old = encode(current)
        val v = physicalVersion(old)
        when {
            call == null -> StoreReply.Present(v, old.encodeToByteArray())
            call.expected != v -> StoreReply.Conflict
            else -> {
                val obj = JSONObject(requireNotNull(call.bytes).decodeToString(throwOnInvalidSequence = true))
                val next = obj.keys().asSequence().associateWith { obj.getString(it) }
                val nextVersion = physicalVersion(encode(next))
                if (call.waiter != null && !authorize()) return@withRecords StoreReply.Refused
                when (save(next)) {
                    KnownHosts.SaveResult.DURABLE -> StoreReply.Durable(nextVersion)
                    KnownHosts.SaveResult.RESTORED ->
                        if (call.waiter != null) StoreReply.TrustRolledBack else StoreReply.Io
                    KnownHosts.SaveResult.UNCONFIRMED -> StoreReply.TrustUnconfirmed
                }
            }
        }
    }
}

internal fun physicalVersion(vararg fields: String?): ULong {
    val digest = MessageDigest.getInstance("SHA-256")
    for (field in fields) {
        val bytes = field?.encodeToByteArray()
        digest.update(ByteBuffer.allocate(4).putInt(bytes?.size ?: -1).array())
        if (bytes != null) digest.update(bytes)
    }
    return ByteBuffer.wrap(digest.digest()).long.toULong()
}
