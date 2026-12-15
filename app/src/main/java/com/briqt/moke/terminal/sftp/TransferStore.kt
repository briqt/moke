package com.briqt.moke.terminal.sftp

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.briqt.moke.core.uniffi.CheckpointState
import com.briqt.moke.core.uniffi.CheckpointTask
import com.briqt.moke.core.uniffi.StoredDownload
import com.briqt.moke.core.uniffi.transferCheckpoints
import kotlinx.coroutines.flow.first
import org.json.JSONArray
import org.json.JSONTokener

private val Context.transferDataStore: DataStore<Preferences> by preferencesDataStore(
    name = "moke_transfers",
)

/**
 * 传输任务表持久化。
 *
 * 单独一个 DataStore 文件：任务表写得比设置频繁得多（每完成/失败一次就写），
 * 与设置混在一起会让设置文件反复重写，也让"清设置"这种调试动作误伤传输记录。
 * 只存元数据（路径、URI、断点），**不存任何凭据**——凭据仍只在 HostStore 里。
 */
class TransferStore internal constructor(private val dataStore: DataStore<Preferences>) {
    constructor(context: Context) : this(context.transferDataStore)

    private val key = stringPreferencesKey("tasks_json")

    suspend fun load(): List<TransferTask> {
        val raw = dataStore.data.first()[key] ?: return emptyList()
        val parser = JSONTokener(raw)
        val rows = parser.nextValue() as JSONArray
        require(parser.nextClean() == '\u0000')
        val ids = hashSetOf<String>()
        return (0 until rows.length()).map { index ->
            val row = rows.getJSONObject(index)
            for (field in listOf("hostId", "remotePath", "name", "id")) {
                require((row.get(field) as String).isNotEmpty())
            }
            TransferDirection.valueOf(row.getString("direction"))
            TransferState.valueOf(row.getString("state"))
            for (field in listOf("done", "total", "remoteSize", "remoteMtime")) {
                if (row.has(field)) {
                    val n = row.get(field)
                    require(n is Number && n.toString().toLong() >= if (field == "done") 0L else -1L)
                }
            }
            for (field in listOf("localUri", "treeUri", "hostLabel", "error")) {
                if (row.has(field)) require(row.get(field) is String)
            }
            for (field in listOf("appendSupported", "sourceVerified")) {
                if (row.has(field)) require(row.get(field) is Boolean)
            }
            if (row.has("destination")) require(UploadDestination.fromJson(row.getJSONObject("destination")) != null)
            TransferTask.fromJson(row).also { require(ids.add(it.id)) }
        }
    }

    suspend fun save(list: List<TransferTask>) {
        val rows = JSONArray()
        filterPersistableTransfers(list).forEach { rows.put(it.toJson()) }
        dataStore.edit { it[key] = rows.toString() }
    }
}

sealed interface TransferStorage {
    data object Loading : TransferStorage
    data class Ready(val savedSeq: Long) : TransferStorage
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
