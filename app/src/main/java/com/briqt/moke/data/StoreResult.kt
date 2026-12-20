package com.briqt.moke.data

import androidx.annotation.StringRes
import com.briqt.moke.R

sealed interface StoreResult<out T> {
    data class Saved<T>(val value: T) : StoreResult<T>
    data class Failed(val reason: StoreFailure) : StoreResult<Nothing>
}

enum class StoreFailure { UNREADABLE, ENCRYPTION, IO, MISSING, CONFLICT, DUPLICATE_NAME, TAILNET_LIMIT, INVALID, UNKNOWN, BUSY, CANCELLED }

@StringRes
fun storeFailureMessage(reason: StoreFailure): Int = when (reason) {
    StoreFailure.UNREADABLE -> R.string.store_failure_unreadable
    StoreFailure.ENCRYPTION -> R.string.store_failure_encryption
    StoreFailure.IO, StoreFailure.UNKNOWN, StoreFailure.BUSY, StoreFailure.CANCELLED -> R.string.store_failure_io
    StoreFailure.MISSING -> R.string.store_failure_missing
    StoreFailure.CONFLICT -> R.string.store_failure_conflict
    StoreFailure.DUPLICATE_NAME -> R.string.store_failure_duplicate_name
    StoreFailure.TAILNET_LIMIT -> R.string.store_failure_tailnet_limit
    StoreFailure.INVALID -> R.string.store_failure_invalid
}

const val MAX_TAILNET_ENTRIES = 8

/** Fields captured by a connection that must still match before it may remember a tmux session. */
internal fun sameTmuxTarget(a: HostSummary, b: HostSummary): Boolean =
    a.id == b.id && a.host == b.host && a.port == b.port && a.username == b.username &&
        a.jumpHostId == b.jumpHostId && (a.jumpHostId.isNotBlank() || a.networkId == b.networkId)
