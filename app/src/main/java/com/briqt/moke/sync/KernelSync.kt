package com.briqt.moke.sync

import com.briqt.moke.MokeApplication
import com.briqt.moke.core.uniffi.*
import com.briqt.moke.data.NetworkEntry
import com.briqt.moke.data.NetworkKind
import com.briqt.moke.data.summary
import com.briqt.moke.data.kernel.records
import com.briqt.moke.net.NetworkManager
import kotlinx.coroutines.*
import org.json.JSONArray
import org.json.JSONObject

/** Only display data and binding-scoped references leave the backup session. */
class BackupFile internal constructor(
    internal val root: OperationId, internal val id: ULong,
    val hosts: Int, val keys: Int, val networks: Int, val fingerprints: Int, val settings: Int,
)

sealed interface OpenOutcome {
    class Ready(val file: BackupFile) : OpenOutcome
    class Failed(val error: SyncError) : OpenOutcome
    data object WrongPassword : OpenOutcome
    data object NewerFormat : OpenOutcome
    data object Corrupt : OpenOutcome
}

class BackupDiff internal constructor(obj: JSONObject) {
    val added = obj.strings("added")
    val updated = obj.getInt("updated")
    val removed = obj.strings("removed")
    val layoutChanged = obj.optBoolean("layoutChanged")
    val identityReset = obj.strings("reset")
    val skipped = obj.strings("skipped")
    val isEmpty get() = added.isEmpty() && updated == 0 && removed.isEmpty()
}

class FingerprintCounts internal constructor(obj: JSONObject) {
    val added = obj.getInt("added")
    val updated = obj.getInt("updated")
    val removed = obj.getInt("removed")
}

class BackupPreview internal constructor(
    internal val file: BackupFile, val categories: Set<RestoreCategory>, obj: JSONObject,
) {
    internal val id = obj.getLong("preview").toULong()
    val hosts = obj.optJSONObject("hosts")?.let(::BackupDiff)
    val keys = obj.optJSONObject("keys")?.let(::BackupDiff)
    val networks = obj.optJSONObject("networks")?.let(::BackupDiff)
    val fingerprints = obj.optJSONObject("fingerprints")?.let(::FingerprintCounts)
    val settings = obj.getBoolean("settings")
    val keysRequired = obj.getBoolean("keysRequired")
    val networksRequired = obj.getBoolean("networksRequired")
    val danglingKeyRefs = obj.getInt("danglingKeys")
    val danglingNetworkRefs = obj.getInt("danglingNetworks")
    val removedNames = listOfNotNull(hosts, keys, networks).flatMap { it.removed }
    val hasRemovals = removedNames.isNotEmpty() || (fingerprints?.removed ?: 0) > 0
    val hasChanges = settings || listOfNotNull(hosts, keys, networks).any { !it.isEmpty || it.layoutChanged } ||
        fingerprints?.let { it.added > 0 || it.updated > 0 || it.removed > 0 } == true
}

private fun JSONObject.strings(field: String): List<String> {
    val array = optJSONArray(field) ?: return emptyList()
    return List(array.length()) { array.getString(it) }
}

private fun ByteArray.json() = JSONObject(decodeToString(throwOnInvalidSequence = true))
private fun StoreResult.error(): SyncError {
    if (status == StoreStatus.BUSY || status == StoreStatus.UNKNOWN) return SyncError.Unavailable
    if (status == StoreStatus.MISSING) return SyncError.NotConfigured
    if (status == StoreStatus.UNREADABLE) return SyncError.LocalUnreadable
    val info = value?.json()
    val failure = WebDavFailure.entries.firstOrNull { it.name == info?.optString("error") }
    return if (failure == null) SyncError.Storage else SyncError.WebDav(failure, info?.optInt("status") ?: 0)
}

class KernelSync internal constructor(private val app: MokeApplication) {
    private val stores get() = app.kernelStores
    private val host get() = app.kernelHost
    val settings get() = app.syncConfigStore.settings

    private suspend fun <T> request(
        command: BackupCommand, root: OperationId? = null, read: (ByteArray?) -> T,
    ): SyncOutcome<T> = try {
        withContext(Dispatchers.Default) {
            val result = stores.backup(command, root ?: host.storeBinding().second)
            when (result.status) {
                StoreStatus.SAVED, StoreStatus.UNCHANGED -> SyncOutcome.Ok(read(result.value))
                else -> SyncOutcome.Failed(result.error())
            }
        }
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        SyncOutcome.Failed(SyncError.Storage)
    }

    suspend fun testAndSave(config: WebDavConfig, password: String?): SyncOutcome<Unit> {
        val entry = SyncSettings(config, password.orEmpty()).configJson().encodeToByteArray()
        return request(BackupCommand.Configure(entry, password == null)) {}
    }

    suspend fun clearSettings() = request(BackupCommand.Clear) {} is SyncOutcome.Ok

    suspend fun list(): SyncOutcome<List<RemoteBackup>> = request(BackupCommand.List) { bytes ->
        val files = JSONArray(checkNotNull(bytes).decodeToString())
        List(files.length()) { index ->
            val row = files.getJSONObject(index)
            val file = RemoteFile(row.getString("name"), row.getLong("size"),
                if (row.isNull("modifiedMillis")) null else row.getLong("modifiedMillis"))
            RemoteBackup(file, BackupName.parse(file.name))
        }.sortedWith(compareByDescending<RemoteBackup> { it.sortKey }.thenByDescending { it.name })
    }

    suspend fun upload(): SyncOutcome<String> = request(BackupCommand.Upload) { checkNotNull(it).json().getString("name") }
    suspend fun download(name: String): SyncOutcome<ByteArray> = request(BackupCommand.Download(name)) { checkNotNull(it) }
    suspend fun delete(name: String): SyncOutcome<Unit> = request(BackupCommand.Delete(name)) {}

    suspend fun open(blob: ByteArray, password: String?): OpenOutcome {
        val root = try {
            host.storeBinding().second
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            return OpenOutcome.Failed(SyncError.Unavailable)
        }
        var admitted: ULong? = null
        try {
            return withContext(Dispatchers.Default) {
                val result = stores.backup(BackupCommand.Open(blob, password?.encodeToByteArray()), root) { admitted = it }
                val data = result.value?.json()
                if (result.status != StoreStatus.SAVED || data == null) {
                    return@withContext when (data?.optString("error")) {
                        "WRONG_PASSWORD" -> OpenOutcome.WrongPassword
                        "NEWER_FORMAT" -> OpenOutcome.NewerFormat
                        "CORRUPT" -> OpenOutcome.Corrupt
                        else -> OpenOutcome.Failed(result.error())
                    }
                }
                val id = data.getLong("file").toULong()
                check(id == admitted)
                OpenOutcome.Ready(BackupFile(root, id, data.getInt("hosts"), data.getInt("keys"),
                    data.getInt("networks"), data.getInt("fingerprints"), data.getInt("settings")))
            }
        } catch (e: Exception) {
            // Cancellation may win delivery after the kernel has installed the file.
            admitted?.let { release(root, it) }
            if (e is CancellationException) throw e
            return OpenOutcome.Failed(SyncError.Storage)
        }
    }

    private fun release(root: OperationId, id: ULong) {
        host.scope.launch {
            if (app.sessions.fileBinding() == root) request(BackupCommand.Close(id), root) {}
        }
    }

    fun close(file: BackupFile) = release(file.root, file.id)

    suspend fun plan(file: BackupFile, categories: Set<RestoreCategory>, mode: RestoreMode): SyncOutcome<BackupPreview> {
        val options = RestoreOptions(mode == RestoreMode.REPLACE, RestoreCategory.HOSTS in categories,
            RestoreCategory.NETWORKS in categories, RestoreCategory.KEYS in categories,
            RestoreCategory.FINGERPRINTS in categories, NetworkManager.defaultDeviceName())
        val cmd = BackupCommand.Preview(file.id, options, RestoreCategory.SETTINGS in categories)
        return request(cmd, file.root) { BackupPreview(file, categories, checkNotNull(it).json()) }
    }

    suspend fun apply(plan: BackupPreview): ApplyResult = withContext(Dispatchers.Default) {
        val result = stores.backup(BackupCommand.Apply(plan.id), plan.file.root)
        val data = result.value?.json()
        val steps = data?.optJSONObject("steps")
        val outcomes = linkedMapOf<RestoreCategory, StepOutcome>()
        for (key in listOf("networks", "keys", "hosts", "fingerprints", "settings")) {
            val category = RestoreCategory.valueOf(key.uppercase())
            if (category !in plan.categories) continue
            val row = steps?.optJSONObject(key)
            fun reason() = StepReason.valueOf(checkNotNull(row).getString("reason").uppercase())
            outcomes[category] = when (row?.optString("step")) {
                "Committed" -> StepOutcome.Committed
                "Unchanged" -> StepOutcome.Unchanged
                "Partial" -> StepOutcome.Partial(reason())
                "Skipped" -> StepOutcome.Skipped(reason())
                else -> if (result.status == StoreStatus.CONFLICT) StepOutcome.Skipped(StepReason.STALE) else StepOutcome.Failed
            }
        }
        val ids = data?.strings("needsLogin").orEmpty()
        val networks = if (ids.isEmpty() || app.sessions.fileBinding() != plan.file.root) emptyList() else {
            try {
                val view = stores.view(Block.NETWORKS)
                if (app.sessions.fileBinding() != plan.file.root) emptyList() else view?.blocks?.singleOrNull()
                    ?.records(NetworkEntry::fromJson).orEmpty()
                    .filter { it.id in ids && it.kind == NetworkKind.TAILSCALE }.map(NetworkEntry::summary)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // An unavailable sign-in hint cannot undo a completed step.
                emptyList()
            }
        }
        val network = steps?.optJSONObject("networks")
        ApplyResult(outcomes, networks, data?.optBoolean("languageChanged") == true,
            abortedAt = data?.optString("abortedAt")?.takeIf { it.isNotEmpty() },
            clearedIdentities = network?.strings("clearedIdentities").orEmpty(),
            networkListCommitConfirmed = network?.opt("listCommitConfirmed") as? Boolean)
    }
}
