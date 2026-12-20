package com.briqt.moke.terminal.sftp

import android.content.Context
import android.provider.MediaStore
import androidx.datastore.core.DataStore
import androidx.datastore.core.handlers.ReplaceFileCorruptionHandler
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.preferencesOf
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStoreFile
import com.briqt.moke.core.uniffi.CheckpointState
import com.briqt.moke.core.uniffi.CheckpointTask
import com.briqt.moke.core.uniffi.StoredDownload
import com.briqt.moke.core.uniffi.transferCheckpoints
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.flow.first
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import org.json.JSONTokener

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

internal data class LoadedTransfers(val tasks: List<TransferTask>, val recovery: TransferRecovery? = null)

/** Null means the original document could not be split into rows. */
class TransferRecovery internal constructor(val discarded: Int?) {
    private val shown = AtomicBoolean()
    internal fun claim() = shown.compareAndSet(false, true)
}

/** Owned by the application transfer manager. Only the queue writer publishes cleaned snapshots. */
internal class TransferStore(
    private val dataStore: DataStore<Preferences>,
    private val file: File? = null,
) : TransferBacking {
    constructor(context: Context) : this(context.preferencesDataStoreFile("moke_transfers"))

    private constructor(file: File) : this(
        PreferenceDataStoreFactory.create(
            corruptionHandler = ReplaceFileCorruptionHandler {
                backup(file, file.readBytes())
                preferencesOf(resetKey to true)
            },
            produceFile = { file },
        ),
        file,
    )

    override suspend fun load(): LoadedTransfers {
        val preferences = dataStore.data.first()
        if (preferences[resetKey] == true) return LoadedTransfers(emptyList(), TransferRecovery(null))
        val raw = preferences[tasksKey] ?: return LoadedTransfers(emptyList())
        val rows = try {
            val parser = JSONTokener(raw)
            val value = parser.nextValue()
            if (value !is JSONArray || parser.nextClean() != '\u0000') throw JSONException("Invalid task list")
            value
        } catch (e: JSONException) {
            // A failed backup must leave the original intact and keep the write gate closed.
            backup(file ?: throw e, raw.toByteArray())
            return LoadedTransfers(emptyList(), TransferRecovery(null))
        }
        val ids = hashSetOf<String>()
        val tasks = buildList {
            for (index in 0 until rows.length()) {
                val task = try {
                    decodeRow(rows.getJSONObject(index))
                } catch (_: JSONException) {
                    continue
                } catch (_: IllegalArgumentException) {
                    continue
                }
                if (ids.add(task.id)) add(task)
            }
        }
        val discarded = rows.length() - tasks.size
        return LoadedTransfers(tasks, if (discarded > 0) TransferRecovery(discarded) else null)
    }

    private fun decodeRow(row: JSONObject): TransferTask {
        for (field in listOf("hostId", "remotePath", "name", "id")) {
            require((row.get(field) as? String)?.isNotEmpty() == true)
        }
        TransferDirection.valueOf(row.getString("direction"))
        TransferState.valueOf(row.getString("state"))
        for (field in listOf("done", "total", "remoteSize", "remoteMtime")) {
            if (row.has(field)) {
                val n = row.get(field)
                require(n is Number && n.toString().toLong() >= if (field == "done") 0L else -1L)
            }
        }
        for (field in listOf("localUri", "treeUri", "actualTreeUri", "hostLabel", "error")) {
            if (row.has(field)) require(row.get(field) is String)
        }
        for (field in listOf("appendSupported", "sourceVerified")) {
            if (row.has(field)) require(row.get(field) is Boolean)
        }
        if (row.has("destination")) require(UploadDestination.fromJson(row.getJSONObject("destination")) != null)
        val task = TransferTask.fromJson(row)
        // Older checkpoints only recorded the requested tree and the actual document URI.
        if (task.actualTreeUri == null && task.treeUri.isNotEmpty() && task.localUri.isNotEmpty() &&
            task.localUri.startsWith("${MediaStore.Downloads.EXTERNAL_CONTENT_URI}/")) {
            return task.copy(actualTreeUri = "")
        }
        return task
    }

    override suspend fun save(list: List<TransferTask>) {
        val rows = JSONArray()
        filterPersistableTransfers(list).forEach { rows.put(it.toJson()) }
        dataStore.edit {
            it[tasksKey] = rows.toString()
            it.remove(resetKey)
        }
    }
}

sealed interface TransferStorage {
    data object Loading : TransferStorage
    data class Ready(val savedSeq: Long, val recovery: TransferRecovery? = null) : TransferStorage
    data object ReadFailed : TransferStorage
    data class WritePending(val seq: Long, val ioFailure: Boolean) : TransferStorage
}

private fun checkpoints(tasks: List<TransferTask>): List<StoredDownload> =
    transferCheckpoints(tasks.map {
        CheckpointTask(it.direction == TransferDirection.DOWNLOAD, CheckpointState.valueOf(it.state.name))
    })

internal fun filterPersistableTransfers(list: List<TransferTask>): List<TransferTask> =
    checkpoints(list).map { list[it.index.toInt()] }

internal fun restorePersistedTransfers(
    loaded: List<TransferTask>,
    interruptedMessage: String,
): List<TransferTask> = checkpoints(loaded).map { row ->
    val task = loaded[row.index.toInt()]
    if (row.interrupted) task.copy(state = TransferState.FAILED, error = interruptedMessage) else task
}
