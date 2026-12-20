package com.briqt.moke.data.kernel

import androidx.datastore.core.DataStore
import androidx.datastore.core.handlers.ReplaceFileCorruptionHandler
import androidx.datastore.preferences.core.*
import com.briqt.moke.core.uniffi.StoreReply
import com.briqt.moke.core.uniffi.TransferBlock
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.first

private val tasksKey = stringPreferencesKey("tasks_json")
private val resetKey = booleanPreferencesKey("recovered_corruption")

/** Replace the previous backup only after the entire new copy is durable. */
private fun backup(file: File, bytes: ByteArray) {
    val directory = Files.createDirectories(file.toPath().resolveSibling("transfer-recovery"))
    val backup = directory.resolve("moke_transfers.corrupt")
    val temp = Files.createTempFile(directory, "transfers-", ".tmp")
    try {
        temp.toFile().outputStream().use {
            it.write(bytes)
            it.fd.sync()
        }
        Files.move(temp, backup, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
    } finally {
        Files.deleteIfExists(temp)
    }
}

internal fun transferPreferences(
    file: File, scope: CoroutineScope = CoroutineScope(Dispatchers.IO + SupervisorJob()),
) = PreferenceDataStoreFactory.create(
    scope = scope,
    corruptionHandler = ReplaceFileCorruptionHandler {
        backup(file, file.readBytes())
        preferencesOf(resetKey to true)
    },
    produceFile = { file },
)

/** Protected by the transfer block mutex, including reads, backup and durable edits. */
internal class TransferFile(private val file: File?) {
    private var active = 0uL
    private var sealedThrough = 0uL
    private var written = 0uL
    private var expected: ULong? = null

    // Check the run before consulting even a cached physical receipt.
    fun writable(run: ULong) = run == active && run > sealedThrough && expected != null

    private fun version(prefs: Preferences) = physicalVersion(prefs[tasksKey], prefs[resetKey]?.toString())

    suspend fun apply(run: ULong, op: TransferBlock, data: DataStore<Preferences>?): StoreReply {
        if (op == TransferBlock.Seal) {
            sealedThrough = maxOf(sealedThrough, run)
            return StoreReply.Sealed
        }
        if (run <= sealedThrough || run < active) return StoreReply.Refused
        if (op == TransferBlock.Read) {
            // A newer first read fences earlier reads and writes even if the file cannot be read.
            if (run > active) {
                active = run
                written = 0u
                expected = null
            }
            if (written != 0uL) return StoreReply.Refused
            val prefs = checkNotNull(data).data.first()
            val current = version(prefs)
            expected = current
            if (prefs[resetKey] == true) return StoreReply.TransferReset
            val raw = prefs[tasksKey] ?: return StoreReply.Missing(current)
            return StoreReply.Present(current, raw.encodeToByteArray())
        }
        if (run != active) return StoreReply.Refused
        val base = expected ?: return StoreReply.Refused
        if (op is TransferBlock.Backup) {
            if (written != 0uL || op.version != base) return StoreReply.Refused
            expected = null
            val prefs = checkNotNull(data).data.first()
            if (version(prefs) != base) return StoreReply.Conflict
            backup(checkNotNull(file), checkNotNull(prefs[tasksKey]).encodeToByteArray())
            expected = base
            return StoreReply.Durable(base)
        }
        require(op is TransferBlock.Write)
        if (op.seq <= written) return StoreReply.Durable(base)
        var next: ULong? = null
        checkNotNull(data).edit { prefs ->
            if (version(prefs) != base) return@edit
            prefs[tasksKey] = op.bytes.decodeToString(throwOnInvalidSequence = true)
            prefs.remove(resetKey)
            next = version(prefs)
        }
        val durable = next ?: return StoreReply.Conflict
        expected = durable
        written = op.seq
        return StoreReply.Durable(durable)
    }
}
