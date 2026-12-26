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
import com.briqt.moke.move.Changes
import com.briqt.moke.sync.SyncSettings
import com.briqt.moke.sync.WebDavConfig
import com.briqt.moke.sync.configJson
import com.briqt.moke.terminal.KernelHost
import com.briqt.moke.terminal.KnownHosts
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

/** Captures the binding together with the operation so a late observer cannot cross a rebind. */
internal class KernelStores(
    private val host: KernelHost,
    private val changes: Changes = Changes(),
    private val updateEpoch: (OperationId, String, Long) -> Boolean,
) {
    private fun failed(status: StoreStatus) = StoreResult(null, null, emptyList(), status, null, null)

    suspend fun submit(edit: StoreEdit, expectedRoot: OperationId? = null): StoreResult {
        // These come with a session, or put something in order.
        val follows = edit is StoreEdit.HostTouch || edit is StoreEdit.TmuxRemember || edit is StoreEdit.TrustSet ||
            edit is StoreEdit.Maintain || edit is StoreEdit.KeysMigrate
        return if (follows) changes.follow { send(edit, expectedRoot) }
        else changes.ask(failed(StoreStatus.CANCELLED)) { send(edit, expectedRoot) }
    }

    private suspend fun send(edit: StoreEdit, expectedRoot: OperationId?): StoreResult {
        val flow = (edit is StoreEdit.NetworkPut && edit.editing) ||
            edit is StoreEdit.HostDelete || edit is StoreEdit.KeysMigrate || edit is StoreEdit.Maintain ||
            edit is StoreEdit.SshConfigImport ||
            edit is StoreEdit.NetworkPrepare || edit is StoreEdit.NetworkLogout || edit is StoreEdit.NetworkDelete
        return execute(expectedRoot, flow, edit) { kernel, root, id -> kernel.storeSubmit(root, id, edit) }
    }

    suspend fun backup(
        command: BackupCommand, root: OperationId, admitted: (ULong) -> Unit = {},
    ): StoreResult {
        suspend fun run() = execute(root, true, null) { kernel, binding, id ->
            if (command is BackupCommand.Apply) host.networkActions.beginRestore(id.serial)
            kernel.storeBackup(binding, id, command).also { if (it == Admission.ACCEPTED) admitted(id.serial) }
        }
        // The others change nothing here, and may take as long as the server does.
        val changing = command is BackupCommand.Configure || command is BackupCommand.Apply || command is BackupCommand.Clear
        return if (changing) changes.ask(failed(StoreStatus.CANCELLED), ::run) else run()
    }

    /** Asks a running [backup] to stop. Its own result tells whether it did, or was already past that. */
    suspend fun stopBackup(root: OperationId, id: ULong) =
        host.withStoreRoot(root) { it.storeCancel(root, OperationId(root.instance, id)) }

    private suspend fun execute(
        expectedRoot: OperationId?, flow: Boolean, edit: StoreEdit?,
        send: suspend (Kernel, OperationId, OperationId) -> Admission,
    ): StoreResult {
        currentCoroutineContext().ensureActive()
        val (kernel, root, id) = withContext(NonCancellable) {
            host.storeAdmission(expectedRoot) { kernel, id ->
                val root = host.storeRoot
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
            return if (host.boundTo(kernel, root)) result else failed(StoreStatus.CANCELLED)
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
        val value = kernel.storeView(root, names.toList(), wait) ?: return null
        if (!host.boundTo(kernel, root)) return null
        reflect(root, value)
        return value
    }

    /**
     * Returns after every write that was begun before. False if it is not known of one of them whether it is saved, or if
     * that cannot be told.
     */
    suspend fun settled(): Boolean =
        view(*(Block.entries - Block.TRANSFERS).toTypedArray())?.blocks?.none { it.state == ReadState.PENDING } == true

    suspend fun refresh(name: Block): BlockView? {
        val (kernel, root) = host.storeBinding()
        val value = kernel.storeRefresh(root, name) ?: return null
        if (!host.boundTo(kernel, root)) return null
        reflect(root, value)
        return value.blocks.singleOrNull()
    }

    suspend fun putNetwork(entry: NetworkEntry, editing: Boolean) =
        submit(StoreEdit.NetworkPut(entry.toJson().bytes(), editing)).record(NetworkEntry::fromJson)

    /** Saves a tailnet and logs in to it. Returns with the save; the kernel carries the login on by itself. */
    suspend fun loginNetwork(entry: NetworkEntry, editing: Boolean, authKey: String): EditResult<NetworkEntry> =
        changes.ask(failed(StoreStatus.CANCELLED)) {
            val (kernel, source) = host.networkBinding()
            kernel.networkLogin(source, entry.toJson().bytes(), editing, authKey)
        }.record(NetworkEntry::fromJson)

    suspend fun retireNetwork(
        entry: NetworkSummary, delete: Boolean,
    ): EditResult<Pair<Prepared, Boolean>> {
        val expected = entry.routeSpec()
        val result = submit(if (delete) StoreEdit.NetworkDelete(expected) else StoreEdit.NetworkLogout(expected, null))
        if (!result.status.saved) return result.status.failure()
        val loggedOut = (result.cleanup as? NetworkCleanupResult.Cleared)?.loggedOut ?: true
        return EditResult.Saved(checkNotNull(result.prepared) to loggedOut)
    }

    suspend fun putKey(entry: KeyEntry, editing: Boolean, original: KeyEntry?) =
        submit(StoreEdit.KeyPut(entry.toJson().bytes(), editing, original?.toJson()?.bytes())).record(KeyEntry::fromJson)

    suspend fun removeKey(id: String) = submit(StoreEdit.KeyRemove(id)).done()

    suspend fun putHost(entry: Host, editing: Boolean, original: Host? = null) =
        submit(StoreEdit.HostPut(entry.toJson().bytes(), editing, original?.toJson()?.bytes())).record(Host::fromJson)

    suspend fun duplicateHost(source: String, suffix: String) =
        submit(StoreEdit.HostDuplicate(source, java.util.UUID.randomUUID().toString(), suffix)).record(Host::fromJson)

    suspend fun removeHost(id: String) = submit(StoreEdit.HostDelete(id)).done()

    suspend fun touchHost(id: String, at: Long) = submit(StoreEdit.HostTouch(id, at)).status.saved

    suspend fun reorderHosts(ids: List<String>) = submit(StoreEdit.HostReorder(ids)).status.saved

    /** What importing [files] would do. [username] is for hosts without one, empty until it was asked for. */
    suspend fun previewSshConfig(files: List<SshConfigFile>, username: String): SshConfigReply {
        val (kernel, root) = host.storeBinding()
        return kernel.sshConfigPreview(root, files, username)
    }

    suspend fun importSshConfig(request: SshConfigImport): EditResult<SshConfigImported> {
        val result = submit(StoreEdit.SshConfigImport(request))
        return if (result.status.saved) EditResult.Saved(checkNotNull(result.imported)) else result.status.failure()
    }

    suspend fun useKey(hosts: List<String>, key: String) = submit(StoreEdit.HostKeyUse(hosts, key)).done()

    suspend fun migrateKeys() = submit(StoreEdit.KeysMigrate(System.currentTimeMillis()))

    suspend fun maintain() = submit(StoreEdit.Maintain(System.currentTimeMillis()))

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

    suspend fun setLayout(order: List<String>? = null, collapsed: List<String>? = null) =
        submit(StoreEdit.LayoutSet(order, collapsed)).status.saved

    suspend fun mergeLayout(incoming: List<String>) =
        submit(StoreEdit.LayoutMerge(incoming)).status.saved

    suspend fun boundBlock(root: OperationId, name: Block): BlockView? {
        val kernel = host.boundKernel(root) ?: return null
        val view = kernel.storeView(root, listOf(name), false) ?: return null
        return view.blocks.singleOrNull()?.takeIf { host.boundTo(kernel, root) }
    }

    suspend fun fingerprints(root: OperationId): Map<String, String>? =
        boundBlock(root, Block.TRUST)?.fingerprints()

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

    suspend fun saveSync(settings: SyncSettings) =
        submit(StoreEdit.SyncPut(settings.configJson().encodeToByteArray())).status.saved

    suspend fun recordBackup(destination: WebDavConfig, at: Long) {
        val address = SyncSettings(destination.copy(password = ""), "").configJson()
        submit(StoreEdit.SyncRecord(address.encodeToByteArray(), at))
    }

    suspend fun clearSync() = submit(StoreEdit.SyncClear).status.saved
}

private val StoreStatus.saved get() = this == StoreStatus.SAVED || this == StoreStatus.UNCHANGED

private fun JSONObject.bytes() = toString().encodeToByteArray()

internal fun <T> BlockView.records(decode: (JSONObject) -> T): List<T>? = runCatching {
    val list = JSONArray(checkNotNull(bytes).decodeToString(throwOnInvalidSequence = true))
    List(list.length()) { decode(list.getJSONObject(it)) }
}.getOrNull()

internal fun StoreStatus.failure() = EditResult.Failed(when (this) {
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
