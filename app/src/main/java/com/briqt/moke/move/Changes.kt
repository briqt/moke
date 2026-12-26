package com.briqt.moke.move

import androidx.datastore.core.DataStore
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withTimeoutOrNull

/**
 * The changes to what one app takes over from the other. None may fall between them: from the moment it is decided what
 * goes along, the user makes no new ones, and those that come with sessions wait for the decision.
 */
internal class Changes(private val timeoutMs: Long = 5_000L) {
    private enum class Phase {
        OPEN,
        /** What runs may finish. */
        CLOSING,
        /** Nothing runs, and nothing begins. */
        SEALED,
        /** The other app has everything. What comes with sessions is still saved here. */
        CLOSED,
    }
    private data class Now(val phase: Phase, val running: Int)
    private val now = MutableStateFlow(Now(Phase.OPEN, 0))

    val open: Boolean get() = now.value.phase == Phase.OPEN

    /** Does what the user asked for as a whole, or does nothing and returns [refused]. */
    suspend fun <T> ask(refused: T, change: suspend () -> T): T {
        while (true) {
            val seen = now.value
            if (seen.phase != Phase.OPEN) return refused
            if (now.compareAndSet(seen, seen.copy(running = seen.running + 1))) return running(change)
        }
    }

    /** For a change that nobody has to confirm. */
    suspend fun <T> follow(change: suspend () -> T): T {
        while (true) {
            val seen = now.first { it.phase != Phase.SEALED }
            if (now.compareAndSet(seen, seen.copy(running = seen.running + 1))) return running(change)
        }
    }

    private suspend fun <T> running(change: suspend () -> T): T = try {
        change()
    } finally {
        now.update { it.copy(running = it.running - 1) }
    }

    /**
     * False if something still ran after a while, or if [settled] does not say by then that all which ran before is
     * saved or is not. Either way [reopen] or [close] ends it.
     */
    suspend fun seal(settled: suspend () -> Boolean): Boolean {
        now.update { it.copy(phase = Phase.CLOSING) }
        return withTimeoutOrNull(timeoutMs) {
            while (!now.compareAndSet(now.first { it.running == 0 }, Now(Phase.SEALED, 0))) Unit
            settled()
        } == true
    }

    fun reopen() = now.update { it.copy(phase = Phase.OPEN) }
    fun close() = now.update { it.copy(phase = Phase.CLOSED) }

    /** [store] with writes that [follow]. */
    fun <T> following(store: DataStore<T>): DataStore<T> = object : DataStore<T> by store {
        override suspend fun updateData(transform: suspend (t: T) -> T): T = follow { store.updateData(transform) }
    }
}
