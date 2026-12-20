package com.briqt.moke.data.kernel

import com.briqt.moke.core.uniffi.*
import com.briqt.moke.data.Host
import com.briqt.moke.data.HostSummary
import com.briqt.moke.data.KeyEntry
import com.briqt.moke.data.NetworkEntry
import com.briqt.moke.data.NetworkSummary
import com.briqt.moke.data.SessionPersistence
import com.briqt.moke.data.StoreFailure
import com.briqt.moke.data.StoreResult as EditResult
import com.briqt.moke.data.routeSpec
import com.briqt.moke.sync.SyncSettings
import com.briqt.moke.sync.WebDavConfig
import com.briqt.moke.sync.configJson
import com.briqt.moke.terminal.KernelHost
import com.briqt.moke.terminal.KnownHosts
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

/** Captures the binding together with the operation so a late observer cannot cross a rebind. */
internal class KernelStores(
    private val host: KernelHost,
    private val updateEpoch: (OperationId, String, Long) -> Boolean,
) : RecordUpdates {
    private fun failed(status: StoreStatus) = StoreResult(null, null, emptyList(), status, null, null)

    suspend fun submit(edit: StoreEdit, expectedRoot: OperationId? = null): StoreResult {
        val flow = edit is StoreEdit.HostDelete || edit is StoreEdit.KeysMigrate || edit is StoreEdit.Maintain ||
            edit is StoreEdit.NetworkPrepare || edit is StoreEdit.NetworkLogout || edit is StoreEdit.NetworkDelete
        return execute(expectedRoot, flow, edit) { kernel, root, id -> kernel.storeSubmit(root, id, edit) }
    }

    suspend fun backup(
        command: BackupCommand, root: OperationId, admitted: (ULong) -> Unit = {},
    ): StoreResult = execute(root, true, null) { kernel, binding, id ->
        if (command is BackupCommand.Apply) host.networkActions.beginRestore(id.serial)
        kernel.storeBackup(binding, id, command).also { if (it == Admission.ACCEPTED) admitted(id.serial) }
    }

    private suspend fun execute(
        expectedRoot: OperationId?, flow: Boolean, edit: StoreEdit?,
        send: suspend (Kernel, OperationId, OperationId) -> Admission,
    ): StoreResult {
        currentCoroutineContext().ensureActive()
        val (kernel, root, id) = withContext(NonCancellable) {
            host.admission { kernel, id ->
                val root = host.storeRoot
                if (expectedRoot != null && root != expectedRoot) return@admission null
                if (edit != null) host.networkActions.begin(id.serial, edit)
                var accepted = false
                try {
                    accepted = send(kernel, root, id) == Admission.ACCEPTED
                    if (accepted) Triple(kernel, root, id) else null
                } finally {
                    if (!accepted) host.networkActions.end(id.serial)
                }
            }
        } ?: return failed(StoreStatus.BUSY)
        val result = try {
            if (!flow) kernel.storeResult(root, id) else {
                // The observer may leave while a physical write still owns its result.
                val task = host.scope.async(start = CoroutineStart.UNDISPATCHED) { kernel.storeResult(root, id) }
                try {
                    task.await()
                } catch (failure: Throwable) {
                    withContext(NonCancellable) {
                        host.withStoreRoot(root) { it.storeCancel(root, id) }
                        task.join()
                    }
                    throw failure
                }
            }
        } catch (failure: Throwable) {
            withContext(NonCancellable) {
                host.withStoreRoot(root) { it.storeRetire(root, id) }
            }
            throw failure
        } finally {
            if (flow) withContext(NonCancellable) { host.networkActions.end(id.serial) }
        } ?: return failed(StoreStatus.UNKNOWN)
        if (edit == null) {
            var current = false
            host.withStoreRoot(root) { current = it === kernel }
            return if (current) result else failed(StoreStatus.CANCELLED)
        }
        val network = (edit as? StoreEdit.EpochAdvance)?.network ?: result.prepared?.id
        val epoch = result.epoch
        return if (network != null && epoch != null && !updateEpoch(root, network, epoch.toLong())) {
            failed(StoreStatus.CANCELLED)
        } else result
    }

    private fun reflect(root: OperationId, view: StoreView) {
        for ((id, value) in view.epochs) updateEpoch(root, id, value.toLong())
    }

    suspend fun view(vararg names: Block, wait: Boolean = false): StoreView? {
        val (kernel, root) = host.storeBinding()
        return kernel.storeView(root, names.toList(), wait)?.also { reflect(root, it) }
    }

    suspend fun refresh(name: Block): BlockView? {
        val (kernel, root) = host.storeBinding()
        return kernel.storeRefresh(root, name)?.also { reflect(root, it) }?.blocks?.singleOrNull()
    }

    suspend fun putNetwork(entry: NetworkEntry, editing: Boolean) =
        submit(StoreEdit.NetworkPut(entry.toJson().bytes(), editing)).record(NetworkEntry::fromJson)

    suspend fun prepareNetwork(entry: NetworkSummary): EditResult<Prepared> {
        val result = submit(StoreEdit.NetworkPrepare(entry.routeSpec()))
        return if (result.status.saved) EditResult.Saved(checkNotNull(result.prepared)) else result.status.failure()
    }

    suspend fun retireNetwork(
        entry: NetworkSummary, delete: Boolean, preview: NetworkEntry? = null,
    ): EditResult<Pair<Prepared, Boolean>> {
        val expected = entry.routeSpec()
        val result = submit(if (delete) StoreEdit.NetworkDelete(expected) else StoreEdit.NetworkLogout(expected, preview?.toJson()?.bytes()))
        if (!result.status.saved) return result.status.failure()
        val loggedOut = (result.cleanup as? NetworkCleanupResult.Cleared)?.loggedOut ?: true
        return EditResult.Saved(checkNotNull(result.prepared) to loggedOut)
    }

    override suspend fun updateNetworks(cleaned: List<Prepared>, transform: (List<NetworkEntry>) -> List<NetworkEntry>?) =
        replace(Block.NETWORKS, NetworkEntry::fromJson, NetworkEntry::toJson, dependencies = false, proofs = { rows ->
            // A concurrent removal needs no proof. Recompute against the revision used by this attempt.
            cleaned.filter { proof -> rows.any { it.id == proof.id } }
        }) { rows, _, _ -> transform(rows) }

    override suspend fun restoreHosts(transform: HostRestore) =
        replace(Block.HOSTS, Host::fromJson, Host::toJson, dependencies = true, transform = transform)

    private suspend fun <T> replace(
        name: Block, decode: (JSONObject) -> T, encode: (T) -> JSONObject,
        transform: (List<T>) -> List<T>?,
    ) = replace(name, decode, encode, dependencies = false) { current, _, _ -> transform(current) }

    /** Recompute only after a definite conflict. A revision is local to its binding. */
    private suspend fun <T> replace(
        name: Block, decode: (JSONObject) -> T, encode: (T) -> JSONObject,
        dependencies: Boolean, proofs: (List<T>) -> List<Prepared> = { emptyList() },
        transform: (List<T>, List<NetworkEntry>, List<KeyEntry>) -> List<T>?,
    ): Boolean = withContext(Dispatchers.Default) {
        val (kernel, root) = host.storeBinding()
        val names = if (dependencies) listOf(name, Block.NETWORKS, Block.KEYS) else listOf(name)
        repeat(3) {
            val view = kernel.storeView(root, names, false) ?: return@withContext false
            reflect(root, view)
            val current = view.blocks.first()
            val records = current.readable(decode) ?: return@withContext false
            val networks = if (dependencies) view.blocks[1].readable(NetworkEntry::fromJson)
                ?: return@withContext false else emptyList()
            val keys = if (dependencies) view.blocks[2].readable(KeyEntry::fromJson)
                ?: return@withContext false else emptyList()
            val next = transform(records, networks, keys) ?: return@withContext true
            val doc = JSONArray(next.map(encode)).toString().encodeToByteArray()
            val status = submit(StoreEdit.Replace(null, proofs(records), name, current.revision, doc), root).status
            if (status != StoreStatus.CONFLICT) return@withContext status.saved
        }
        false
    }

    suspend fun putKey(entry: KeyEntry, editing: Boolean, original: KeyEntry?) =
        submit(StoreEdit.KeyPut(entry.toJson().bytes(), editing, original?.toJson()?.bytes())).record(KeyEntry::fromJson)

    suspend fun removeKey(id: String) = submit(StoreEdit.KeyRemove(id)).done()

    override suspend fun updateKeys(transform: (List<KeyEntry>) -> List<KeyEntry>?) =
        replace(Block.KEYS, KeyEntry::fromJson, KeyEntry::toJson, transform)

    suspend fun putHost(entry: Host, editing: Boolean, original: Host? = null) =
        submit(StoreEdit.HostPut(entry.toJson().bytes(), editing, original?.toJson()?.bytes())).record(Host::fromJson)

    suspend fun removeHost(id: String) = submit(StoreEdit.HostDelete(id)).done()

    suspend fun touchHost(id: String, at: Long) = submit(StoreEdit.HostTouch(id, at)).status.saved

    suspend fun reorderHosts(ids: List<String>) = submit(StoreEdit.HostReorder(ids)).status.saved

    suspend fun migrateKeys() = submit(StoreEdit.KeysMigrate(System.currentTimeMillis()))

    suspend fun maintain() = submit(StoreEdit.Maintain(System.currentTimeMillis()))

    override suspend fun updateHosts(transform: (List<Host>) -> List<Host>?) =
        replace(Block.HOSTS, Host::fromJson, Host::toJson, transform)

    suspend fun remember(evidence: TmuxRemember, captured: HostSummary): TmuxRememberFailure? {
        if (captured.id != evidence.hostId) return null
        val edit = StoreEdit.TmuxRemember(evidence.step, captured.routeSpec(),
            captured.persistence == SessionPersistence.TMUX, evidence.target.name)
        return when (submit(edit).status) {
            StoreStatus.SAVED, StoreStatus.UNCHANGED, StoreStatus.CONFLICT, StoreStatus.MISSING -> null
            StoreStatus.UNREADABLE -> TmuxRememberFailure.UNREADABLE
            StoreStatus.ENCRYPTION -> TmuxRememberFailure.ENCRYPTION
            StoreStatus.INVALID -> TmuxRememberFailure.INVALID
            else -> TmuxRememberFailure.IO
        }
    }

    suspend fun refreshRoutes() {
        for (name in listOf(Block.HOSTS, Block.NETWORKS, Block.KEYS)) refresh(name)
    }

    override suspend fun setLayout(order: List<String>?, collapsed: List<String>?, cleared: Boolean) =
        submit(StoreEdit.LayoutSet(order, collapsed, cleared)).status.saved

    override suspend fun mergeLayout(incoming: List<String>) =
        submit(StoreEdit.LayoutMerge(incoming)).status.saved

    suspend fun fingerprints(root: OperationId): Map<String, String>? {
        val (kernel, current) = host.storeBinding()
        if (current != root) return null
        val view = kernel.storeView(root, listOf(Block.TRUST), false) ?: return null
        return view.blocks.single().fingerprints()
    }

    suspend fun fingerprint(
        key: String, expected: String?, waiter: ULong? = null, root: OperationId? = null,
    ): KnownHosts.Commit {
        val result = submit(StoreEdit.TrustSet(key, expected, waiter), root)
        return when (result.status) {
            StoreStatus.SAVED -> KnownHosts.Commit.Written
            StoreStatus.ALREADY_DONE -> KnownHosts.Commit.AlreadyDone
            StoreStatus.CONFLICT -> KnownHosts.Commit.Conflict(result.value?.decodeToString(throwOnInvalidSequence = true))
            StoreStatus.CANCELLED -> KnownHosts.Commit.Cancelled
            StoreStatus.NOT_SAVED -> KnownHosts.Commit.NotSaved
            else -> KnownHosts.Commit.Unavailable
        }
    }

    suspend fun restoreFingerprints(
        transform: (Map<String, String>, List<NetworkEntry>) -> Map<String, String>,
    ): Boolean {
        val (kernel, root) = host.storeBinding()
        repeat(3) {
            val view = kernel.storeView(root, listOf(Block.NETWORKS, Block.TRUST), false) ?: return false
            val (networkBlock, block) = view.blocks
            val networks = networkBlock.readable(NetworkEntry::fromJson) ?: return false
            val before = block.fingerprints() ?: return false
            val next = transform(before, networks)
            if (next == before) return true
            val edit = StoreEdit.Replace(networkBlock.revision, emptyList(), Block.TRUST, block.revision, JSONObject(next).bytes())
            val status = submit(edit, root).status
            if (status != StoreStatus.CONFLICT) return status.saved
        }
        return false
    }

    suspend fun saveSync(settings: SyncSettings) =
        submit(StoreEdit.SyncPut(settings.configJson().encodeToByteArray())).status.saved

    suspend fun recordBackup(destination: WebDavConfig, at: Long) {
        val address = SyncSettings(destination.copy(password = ""), "").configJson()
        submit(StoreEdit.SyncRecord(address.encodeToByteArray(), at))
    }

    suspend fun clearSync() = submit(StoreEdit.SyncClear).status.saved
}

private val StoreStatus.saved get() = this == StoreStatus.SAVED || this == StoreStatus.UNCHANGED

internal typealias HostRestore = (List<Host>, List<NetworkEntry>, List<KeyEntry>) -> List<Host>?

internal interface RecordUpdates {
    suspend fun setLayout(order: List<String>? = null, collapsed: List<String>? = null, cleared: Boolean = false): Boolean
    suspend fun mergeLayout(incoming: List<String>): Boolean
    suspend fun restoreHosts(transform: HostRestore): Boolean
    suspend fun updateHosts(transform: (List<Host>) -> List<Host>?): Boolean
    suspend fun updateKeys(transform: (List<KeyEntry>) -> List<KeyEntry>?): Boolean
    suspend fun updateNetworks(cleaned: List<Prepared> = emptyList(), transform: (List<NetworkEntry>) -> List<NetworkEntry>?): Boolean
}

private fun JSONObject.bytes() = toString().encodeToByteArray()

private fun <T> BlockView.readable(decode: (JSONObject) -> T): List<T>? = when (state) {
    ReadState.MISSING -> emptyList()
    ReadState.VALUES -> records(decode)
    else -> null
}

internal fun <T> BlockView.records(decode: (JSONObject) -> T): List<T>? = runCatching {
    val list = JSONArray(checkNotNull(bytes).decodeToString(throwOnInvalidSequence = true))
    List(list.length()) { decode(list.getJSONObject(it)) }
}.getOrNull()

private fun StoreStatus.failure() = EditResult.Failed(when (this) {
    StoreStatus.UNREADABLE -> StoreFailure.UNREADABLE
    StoreStatus.ENCRYPTION -> StoreFailure.ENCRYPTION
    StoreStatus.MISSING -> StoreFailure.MISSING
    StoreStatus.CONFLICT -> StoreFailure.CONFLICT
    StoreStatus.DUPLICATE_NAME -> StoreFailure.DUPLICATE_NAME
    StoreStatus.TAILNET_LIMIT -> StoreFailure.TAILNET_LIMIT
    StoreStatus.INVALID -> StoreFailure.INVALID
    StoreStatus.UNKNOWN -> StoreFailure.UNKNOWN
    StoreStatus.BUSY -> StoreFailure.BUSY
    StoreStatus.CANCELLED -> StoreFailure.CANCELLED
    else -> StoreFailure.IO
})

private fun StoreResult.done(): EditResult<Unit> = if (status.saved) EditResult.Saved(Unit) else status.failure()

private fun <T> StoreResult.record(decode: (JSONObject) -> T): EditResult<T> {
    if (!status.saved) return status.failure()
    val bytes = value ?: return EditResult.Failed(StoreFailure.IO)
    return EditResult.Saved(decode(JSONObject(bytes.decodeToString(throwOnInvalidSequence = true))))
}

internal fun BlockView.fingerprints(): Map<String, String>? = when (state) {
    ReadState.MISSING -> emptyMap()
    ReadState.VALUES -> runCatching {
        val obj = JSONObject(requireNotNull(bytes).decodeToString(throwOnInvalidSequence = true))
        obj.keys().asSequence().associateWith { obj.getString(it) }
    }.getOrNull()
    else -> null
}
