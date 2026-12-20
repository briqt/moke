package com.briqt.moke.data.kernel

import com.briqt.moke.sync.SyncSettings
import com.briqt.moke.sync.WebDavConfig
import com.briqt.moke.sync.configJson
import com.briqt.moke.core.uniffi.*
import com.briqt.moke.terminal.KernelHost
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext

/** Captures the binding together with the operation so a late observer cannot cross a rebind. */
internal class KernelStores(
    private val host: KernelHost,
    private val updateEpoch: (OperationId, String, Long) -> Boolean,
) {
    suspend fun submit(edit: StoreEdit): StoreResult {
        val (kernel, root, id) = withContext(NonCancellable) {
            host.admission { kernel, id ->
                val root = host.storeRoot
                val admission = kernel.storeSubmit(root, id, edit)
                if (admission == Admission.ACCEPTED) Triple(kernel, root, id) else null
            }
        } ?: return StoreResult(StoreStatus.BUSY, null, null)
        // Receiving a result retires its slot. Only an abandoned wait needs explicit cleanup.
        val result = try {
            kernel.storeResult(root, id)
        } catch (failure: Throwable) {
            withContext(NonCancellable) {
                host.withStoreRoot(root) { it.storeRetire(root, id) }
            }
            throw failure
        } ?: return StoreResult(StoreStatus.UNKNOWN, null, null)
        val epoch = result.epoch
        return if (edit is StoreEdit.EpochAdvance && epoch != null && !updateEpoch(root, edit.network, epoch.toLong())) {
            StoreResult(StoreStatus.CANCELLED, null, null)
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

    suspend fun saveSync(settings: SyncSettings) =
        submit(StoreEdit.SyncPut(settings.configJson().encodeToByteArray())).status.saved

    suspend fun recordBackup(destination: WebDavConfig, at: Long) {
        val address = SyncSettings(destination.copy(password = ""), "").configJson()
        submit(StoreEdit.SyncRecord(address.encodeToByteArray(), at))
    }

    suspend fun clearSync() = submit(StoreEdit.SyncClear).status.saved
}

private val StoreStatus.saved get() = this == StoreStatus.SAVED || this == StoreStatus.UNCHANGED
