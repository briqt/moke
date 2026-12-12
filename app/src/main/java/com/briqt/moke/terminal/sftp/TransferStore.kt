package com.briqt.moke.terminal.sftp

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.core.handlers.ReplaceFileCorruptionHandler
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.briqt.moke.core.uniffi.CheckpointState
import com.briqt.moke.core.uniffi.CheckpointTask
import com.briqt.moke.core.uniffi.StoredDownload
import com.briqt.moke.core.uniffi.transferCheckpoints
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first
import org.json.JSONArray
import java.io.IOException

private val Context.transferDataStore: DataStore<Preferences> by preferencesDataStore(
    name = "moke_transfers",
    corruptionHandler = ReplaceFileCorruptionHandler { emptyPreferences() },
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

    suspend fun load(): List<TransferTask> = try {
        val raw = dataStore.data.first()[key] ?: return emptyList()
        val arr = JSONArray(raw)
        (0 until arr.length()).map { TransferTask.fromJson(arr.getJSONObject(it)) }
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        emptyList()
    }

    suspend fun save(list: List<TransferTask>) {
        // 仅持久化未完成（含中断/失败可断点续传）的下载任务；已完结记录与重启后失去 SAF 授权的上传不落盘。
        val trimmed = filterPersistableTransfers(list)
        val arr = JSONArray()
        trimmed.forEach { arr.put(it.toJson()) }
        try {
            dataStore.edit { it[key] = arr.toString() }
        } catch (e: CancellationException) {
            throw e
        } catch (_: IOException) {
        }
    }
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
