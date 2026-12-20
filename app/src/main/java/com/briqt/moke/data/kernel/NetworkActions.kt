package com.briqt.moke.data.kernel

import com.briqt.moke.MokeApplication
import com.briqt.moke.core.uniffi.*
import com.briqt.moke.data.NetworkEntry
import com.briqt.moke.data.NetworkKind
import com.briqt.moke.data.summary
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArraySet
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** An admitted command owns its callbacks until the executor reports its final result. */
internal class NetworkActions(private val app: MokeApplication) {
    private class Action(val id: String?) {
        var pending: String? = null
        val lock = Mutex()
        val paused = linkedSetOf<String>()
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

    suspend fun end(serial: ULong) {
        val action = active[serial] ?: return
        action.lock.withLock {
            if (active[serial] !== action) return
            action.paused.forEach { app.networks.resumeAfterRemoval(it, serial) }
            // A repeated acknowledgement must not overtake the original release.
            active.remove(serial, action)
        }
    }

    suspend fun cancel(request: HostRequest.NetworkCancelLogin): HostAnswer {
        val action = active[request.operation] ?: return HostAnswer.Failed
        return action.lock.withLock {
            if (active[request.operation] !== action || (action.id != null && request.id != action.id)) return@withLock HostAnswer.Failed
            action.pending = request.id
            listeners.forEach { it(request.id) }
            HostAnswer.Done
        }
    }

    suspend fun cleanup(request: HostRequest.NetworkCleanup): HostAnswer {
        val serial = request.operation
        val action = active[serial] ?: return HostAnswer.Failed
        val prepared = request.prepared
        return action.lock.withLock {
            if (active[serial] !== action || prepared.id != action.pending) return@withLock HostAnswer.Failed
            action.pending = null
            val entry = NetworkEntry(id = prepared.id, revision = prepared.revision,
                kind = if (prepared.tailnet) NetworkKind.TAILSCALE else NetworkKind.PROXY,
                controlUrl = prepared.controlUrl, deviceName = request.deviceName)
                .summary().copy(invalidControl = prepared.invalidControl)
            val result = try {
                val manager = app.networks
                if (request.deleting) {
                    manager.pauseForRemoval(entry.id, serial)
                    action.paused.add(entry.id)
                }
                withContext(Dispatchers.Main.immediate) {
                    app.sessions.sessions.value.filter { it.network?.id == entry.id }.forEach { app.sessions.close(it.id) }
                }
                withContext(Dispatchers.IO) {
                    val absent = manager.absent(entry)
                    val loggedOut = manager.forget(entry)
                    when {
                        manager.retirementPending(entry.id) -> NetworkCleanupResult.Unfinished
                        absent && loggedOut -> NetworkCleanupResult.Absent
                        else -> NetworkCleanupResult.Cleared(loggedOut)
                    }
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (_: Exception) {
                NetworkCleanupResult.Failed
            }
            if (action.id == null && result is NetworkCleanupResult.Cleared && !result.loggedOut &&
                active[serial] === action) offlineListeners.forEach { it(entry.id) }
            HostAnswer.NetworkCleaned(result)
        }
    }
}
