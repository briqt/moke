package com.briqt.moke.terminal.sftp

import java.util.concurrent.atomic.AtomicBoolean

/** Null means the original document could not be split into rows. */
class TransferRecovery internal constructor(val discarded: Int?) {
    private val shown = AtomicBoolean()
    internal fun claim() = shown.compareAndSet(false, true)
}

sealed interface TransferStorage {
    data object Loading : TransferStorage
    data class Ready(val savedSeq: Long, val recovery: TransferRecovery? = null) : TransferStorage
    data object ReadFailed : TransferStorage
    data class WritePending(val seq: Long, val ioFailure: Boolean) : TransferStorage
}
