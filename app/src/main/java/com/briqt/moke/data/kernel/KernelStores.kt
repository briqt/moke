package com.briqt.moke.data.kernel

import com.briqt.moke.core.uniffi.*
import com.briqt.moke.terminal.KernelHost
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext

/** Captures the binding together with the operation so a late observer cannot cross a rebind. */
internal class KernelStores(
    private val host: KernelHost,
    private val updateEpoch: (String, Long) -> Unit,
) {
    suspend fun submit(edit: StoreEdit): StoreResult {
        val (kernel, root, id) = withContext(NonCancellable) {
            host.admission { kernel, id ->
                val root = host.storeRoot
                val admission = kernel.storeSubmit(root, id, edit)
                if (admission == Admission.ACCEPTED) Triple(kernel, root, id) else null
            }
        } ?: return StoreResult(StoreStatus.BUSY, null, null)
        return try {
            kernel.storeResult(root, id) ?: StoreResult(StoreStatus.UNKNOWN, null, null)
        } finally {
            withContext(NonCancellable) { kernel.storeRetire(root, id) }
        }
    }

    private fun reflect(view: StoreView) {
        for ((id, value) in view.epochs) updateEpoch(id, value.toLong())
    }

    suspend fun view(vararg names: Block, wait: Boolean = false): StoreView? =
        host.start().storeView(host.storeRoot, names.toList(), wait)?.also(::reflect)

    suspend fun refresh(name: Block): BlockView? =
        host.start().storeRefresh(host.storeRoot, name)?.also(::reflect)?.blocks?.singleOrNull()
}
