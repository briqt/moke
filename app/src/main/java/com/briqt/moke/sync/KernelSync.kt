package com.briqt.moke.sync

import com.briqt.moke.MokeApplication
import com.briqt.moke.core.uniffi.*
import com.briqt.moke.data.NetworkEntry
import com.briqt.moke.data.NetworkKind
import com.briqt.moke.data.NetworkSummary
import java.util.concurrent.ConcurrentHashMap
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
    val ended = obj.strings("ended")
    val isEmpty get() = added.isEmpty() && updated == 0 && removed.isEmpty()
}

class FingerprintCounts internal constructor(obj: JSONObject) {
    val added = obj.getInt("added")
    val updated = obj.getInt("updated")
    val removed = obj.getInt("removed")
    val skipped = obj.optInt("skipped")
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
    /** Some of what is skipped would be restored if networks and keys were selected too. */
    val selectable = obj.optBoolean("selectable")
    val removedNames = listOfNotNull(hosts, keys, networks).flatMap { it.removed }
    val hasRemovals = removedNames.isNotEmpty() || (fingerprints?.removed ?: 0) > 0
    /** The networks on this device that the restore removes or whose identity it resets, by ID. */
    val endedNetworks = networks?.ended.orEmpty()
    val hasChanges = settings || listOfNotNull(hosts, keys, networks).any { !it.isEmpty || it.layoutChanged } ||
        fingerprints?.let { it.added > 0 || it.updated > 0 || it.removed > 0 } == true
}

private fun JSONObject.strings(field: String): List<String> {
    val array = optJSONArray(field) ?: return emptyList()
    return List(array.length()) { array.getString(it) }
}

private fun JSONObject.backup(): RemoteBackup {
    val file = RemoteFile(getString("name"), getLong("size"),
        if (isNull("modifiedMillis")) null else getLong("modifiedMillis"), if (isNull("etag")) null else getString("etag"))
    // One in the earlier directory is named with it.
    return RemoteBackup(file, BackupName.parse(file.name.substringAfterLast('/')))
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

/** What a backup holds. The tag of [file] is that of [bytes]. */
class Downloaded(val file: RemoteFile, val bytes: ByteArray)

class KernelSync internal constructor(
    private val app: MokeApplication,
    private val configs: SyncConfigStore = app.syncConfigStore,
    private val retryRelease: suspend () -> Unit = { delay(100) },
) {
    private val stores get() = app.kernelStores
    private val host get() = app.kernelHost
    val config get() = configs.config

    fun retryConfig() = configs.refresh()

    private suspend fun <T> request(
        command: BackupCommand, root: OperationId? = null,
        /** For a command on one version of a file, when the name may belong to another now. */
        replaced: ((ByteArray?) -> T)? = null,
        read: (ByteArray?) -> T,
    ): SyncOutcome<T> = try {
        withContext(Dispatchers.Default) {
            val result = stores.backup(command, root ?: host.storeBinding().second)
            when (result.status) {
                StoreStatus.SAVED, StoreStatus.UNCHANGED -> SyncOutcome.Ok(read(result.value))
                StoreStatus.CONFLICT if replaced != null -> SyncOutcome.Ok(replaced(result.value))
                else -> SyncOutcome.Failed(result.error())
            }
        }
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        SyncOutcome.Failed(SyncError.Storage)
    }

    /**
     * Checks the server, which completing [stop] ends at once, and then stores the settings in one write. That takes no
     * stop any more, so the outcome tells what became of it: any failure but [SyncError.Unconfirmed] stored nothing.
     */
    suspend fun testAndSave(config: WebDavConfig, password: String?, stop: Job = Job()): SyncOutcome<Unit> {
        val entry = SyncSettings(config, password.orEmpty()).configJson().encodeToByteArray()
        val admitted = CompletableDeferred<ULong>()
        return try {
            withContext(Dispatchers.Default) {
                val root = host.storeBinding().second
                val stopping = launch {
                    stop.join()
                    stores.stopBackup(root, admitted.await())
                }
                val result = try {
                    stores.backup(BackupCommand.Configure(entry, password == null), root) { admitted.complete(it) }
                } finally {
                    stopping.cancel()
                }
                val lost = admitted.isCompleted && host.boundKernel(root) == null
                when {
                    result.status == StoreStatus.SAVED || result.status == StoreStatus.UNCHANGED -> SyncOutcome.Ok(Unit)
                    result.status == StoreStatus.UNKNOWN || lost -> SyncOutcome.Failed(SyncError.Unconfirmed)
                    else -> SyncOutcome.Failed(result.error())
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            SyncOutcome.Failed(if (admitted.isCompleted) SyncError.Unconfirmed else SyncError.Storage)
        } finally {
            // Reading ends when it fails, and would not notice what is stored now, whether or not that was confirmed.
            retryConfig()
        }
    }

    suspend fun clearSettings() = request(BackupCommand.Clear) {} is SyncOutcome.Ok

    suspend fun list(): SyncOutcome<List<RemoteBackup>> = request(BackupCommand.List) { bytes ->
        val files = JSONArray(checkNotNull(bytes).decodeToString())
        List(files.length()) { files.getJSONObject(it).backup() }.sortedWith(compareByDescending<RemoteBackup> { it.sortKey }.thenByDescending { it.name })
    }

    suspend fun upload(): SyncOutcome<String> = request(BackupCommand.Upload) { checkNotNull(it).json().getString("name") }

    /** Reads what [file] holds now. Without proof that it is the version that was listed, the tag is dropped, and a deletion goes by name. */
    suspend fun download(file: RemoteFile): SyncOutcome<Downloaded> =
        request(BackupCommand.Download(file.name, file.etag),
            replaced = { Downloaded(file.copy(etag = null), checkNotNull(it)) }) { Downloaded(file, checkNotNull(it)) }

    /**
     * Null once [file] is gone. Otherwise nothing was deleted, and the result is what has its name now: another version,
     * or the same one without its tag if the server would not go by that.
     */
    suspend fun delete(file: RemoteFile): SyncOutcome<RemoteBackup?> =
        request(BackupCommand.Delete(file.name, file.etag), replaced = { checkNotNull(it).json().getJSONObject("current").backup() }) { null }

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

    // Only the idempotent release can be resubmitted. It outlives its page and
    // never crosses a binding, including when delivery of Open was cancelled.
    private val releasing = ConcurrentHashMap<Pair<OperationId, ULong>, Job>()

    private fun release(root: OperationId, id: ULong): Job {
        val key = root to id
        val task = releasing.computeIfAbsent(key) {
            host.scope.launch(Dispatchers.Default, start = CoroutineStart.LAZY) {
                while (host.boundKernel(root) != null) {
                    if (request(BackupCommand.Close(id), root) {} is SyncOutcome.Ok) break
                    retryRelease()
                }
            }
        }
        task.invokeOnCompletion { releasing.remove(key, task) }
        task.start()
        return task
    }

    fun close(file: BackupFile) {
        release(file.root, file.id)
    }

    internal suspend fun awaitRelease(file: BackupFile) {
        releasing[file.root to file.id]?.join()
    }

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
        val outcomes = restoreOutcomes(plan.categories, result.status, data)
        val ids = data?.strings("needsLogin").orEmpty()
        val networks = loginHints(plan.file.root, ids)
        val network = data?.optJSONObject("steps")?.optJSONObject("networks")
        ApplyResult(outcomes, networks, data?.optBoolean("languageChanged") == true,
            abortedAt = data?.optString("abortedAt")?.takeIf { it.isNotEmpty() },
            clearedNames = network?.strings("clearedNames").orEmpty(),
            clearedIdentities = network?.strings("clearedIdentities").orEmpty(),
            networkListCommitConfirmed = network?.opt("listCommitConfirmed") as? Boolean)
    }

    internal suspend fun loginHints(root: OperationId, ids: List<String>): List<NetworkSummary> =
        if (ids.isEmpty()) emptyList() else {
            try {
                val hints = stores.boundBlock(root, Block.NETWORKS)
                    ?.records(NetworkEntry::fromJson).orEmpty()
                    .filter { it.id in ids && it.kind == NetworkKind.TAILSCALE }.map(NetworkEntry::summary)
                if (app.sessions.fileBinding() == root) hints else emptyList()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // An unavailable sign-in hint cannot undo a completed step.
                emptyList()
            }
        }
}

internal fun restoreOutcomes(
    categories: Set<RestoreCategory>, status: StoreStatus, data: JSONObject?,
): Map<RestoreCategory, StepOutcome> {
    val steps = data?.optJSONObject("steps")
    val outcomes = linkedMapOf<RestoreCategory, StepOutcome>()
    for (key in listOf("networks", "keys", "hosts", "fingerprints", "settings")) {
        val category = RestoreCategory.valueOf(key.uppercase())
        if (category !in categories) continue
        val row = steps?.optJSONObject(key)
        fun reason() = StepReason.valueOf(checkNotNull(row).getString("reason").uppercase())
        outcomes[category] = when (row?.optString("step")) {
            "Committed" -> StepOutcome.Committed
            "Unchanged" -> StepOutcome.Unchanged
            "Partial" -> StepOutcome.Partial(reason())
            "Skipped" -> StepOutcome.Skipped(reason())
            "Failed" -> StepOutcome.Failed
            else -> when (status) {
                StoreStatus.CONFLICT -> StepOutcome.Skipped(StepReason.STALE)
                StoreStatus.BUSY -> StepOutcome.NotStarted
                else -> StepOutcome.Failed
            }
        }
    }
    return outcomes
}
