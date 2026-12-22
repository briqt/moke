package com.briqt.moke.data.kernel

import com.briqt.moke.core.uniffi.*
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArraySet
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** An admitted command owns its callbacks until the executor reports its final result. */
internal class NetworkActions {
    private val active = ConcurrentHashMap<ULong, Mutex>()
    private val listeners = CopyOnWriteArraySet<(String) -> Unit>()

    /** [offline] is told of each network logged out without its control server hearing of it. */
    fun register(scope: CoroutineScope, offline: (String) -> Unit) {
        listeners.add(offline)
        scope.coroutineContext[Job]?.invokeOnCompletion { listeners.remove(offline) }
    }

    fun begin(serial: ULong, edit: StoreEdit) {
        if (edit is StoreEdit.NetworkLogout || edit is StoreEdit.NetworkDelete) active[serial] = Mutex()
    }

    // A single restore may retire several networks, one at a time.
    fun beginRestore(serial: ULong) {
        active[serial] = Mutex()
    }

    suspend fun end(serial: ULong, offline: List<String> = emptyList()) {
        val action = active[serial] ?: return
        action.withLock {
            if (active[serial] !== action) return
            offline.forEach { id -> listeners.forEach { it(id) } }
            // A repeated acknowledgement must not overtake the original release.
            active.remove(serial, action)
        }
    }
}
