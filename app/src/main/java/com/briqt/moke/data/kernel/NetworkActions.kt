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
    private class Action(val id: String?) {
        val lock = Mutex()
    }
    private val active = ConcurrentHashMap<ULong, Action>()
    private val listeners = CopyOnWriteArraySet<(String) -> Unit>()

    private val offlineListeners = CopyOnWriteArraySet<(String) -> Unit>()

    fun register(scope: CoroutineScope, offline: (String) -> Unit = {}, cancel: (String) -> Unit) {
        listeners.add(cancel)
        offlineListeners.add(offline)
        scope.coroutineContext[Job]?.invokeOnCompletion {
            listeners.remove(cancel)
            offlineListeners.remove(offline)
        }
    }

    fun begin(serial: ULong, edit: StoreEdit) {
        val id = when (edit) {
            is StoreEdit.NetworkLogout -> edit.expected.id
            is StoreEdit.NetworkDelete -> edit.expected.id
            else -> return
        }
        active[serial] = Action(id)
    }

    // A single restore may retire several networks, one at a time.
    fun beginRestore(serial: ULong) {
        active[serial] = Action(null)
    }

    suspend fun end(serial: ULong, offline: List<String> = emptyList()) {
        val action = active[serial] ?: return
        action.lock.withLock {
            if (active[serial] !== action) return
            offline.forEach { id -> offlineListeners.forEach { it(id) } }
            // A repeated acknowledgement must not overtake the original release.
            active.remove(serial, action)
        }
    }

    suspend fun cancel(request: HostRequest.NetworkCancelLogin): HostAnswer {
        val action = active[request.operation] ?: return HostAnswer.Failed
        return action.lock.withLock {
            if (active[request.operation] !== action || (action.id != null && request.id != action.id)) return@withLock HostAnswer.Failed
            listeners.forEach { it(request.id) }
            HostAnswer.Done
        }
    }
}
