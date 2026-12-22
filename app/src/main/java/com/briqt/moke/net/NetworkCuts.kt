package com.briqt.moke.net

import com.briqt.moke.core.uniffi.OperationId

/**
 * The epoch below which connections through each network were revoked. Epochs count within one storage
 * binding, so a new binding starts over. Keeping the latest epoch instead of an event lets an owner that
 * appears later, or misses updates, still end exactly what it has left from before.
 */
internal data class NetworkCuts(val binding: OperationId, val below: Map<String, ULong> = emptyMap()) {
    fun with(network: String, epoch: ULong) =
        copy(below = below + (network to maxOf(below[network] ?: 0uL, epoch)))

    /** [root] is null for an owner that was created before any storage was bound. */
    fun cover(root: OperationId?, network: String?, epoch: Long): Boolean =
        (root == null || root == binding) && below[network]?.let { epoch.toULong() < it } == true
}
