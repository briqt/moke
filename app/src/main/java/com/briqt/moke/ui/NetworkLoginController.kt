package com.briqt.moke.ui

import com.briqt.moke.data.NetworkEntry
import com.briqt.moke.data.NetworkSummary
import com.briqt.moke.data.summary
import com.briqt.moke.data.StoreFailure
import com.briqt.moke.data.StoreResult
import com.briqt.moke.core.uniffi.NetworkCompletion
import com.briqt.moke.core.uniffi.NetworkPrepared
import com.briqt.moke.core.uniffi.Prepared
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal class NetworkLoginPreparationException(val reason: StoreFailure) : Exception("Network login preparation failed: $reason")

internal interface NetworkLoginBackend {
    suspend fun prepare(entry: NetworkSummary): StoreResult<Prepared>
    fun hold(entry: NetworkSummary, attempt: Long) {}
    suspend fun begin(entry: NetworkSummary, prepared: NetworkPrepared, authKey: String, attempt: Long): String
    fun end(entry: NetworkSummary, attempt: Long)
}

/** A request owns both its result and its hold; a cancelled request can own neither again. */
internal class NetworkLoginController(
    private val scope: CoroutineScope,
    private val save: suspend (NetworkEntry, Boolean) -> StoreResult<NetworkEntry>,
    private val backend: NetworkLoginBackend,
    private val describe: (Throwable) -> String,
) {
    private companion object {
        // The runtime outlives individual activity/view-model instances.
        val sequence = AtomicLong()
    }
    private val lock = Any()
    private val attempts = HashMap<String, Long>()
    private val entries = HashMap<String, NetworkSummary>()
    private val preparations = HashMap<String, NetworkPrepared>()
    private val jobs = HashMap<String, Job>()
    private val _flows = MutableStateFlow<Map<String, MokeViewModel.LoginFlow>>(emptyMap())
    val flows: StateFlow<Map<String, MokeViewModel.LoginFlow>> = _flows.asStateFlow()
    private val _url = MutableStateFlow<MokeViewModel.LoginUrlRequest?>(null)
    val url: StateFlow<MokeViewModel.LoginUrlRequest?> = _url.asStateFlow()

    init {
        scope.coroutineContext[Job]?.invokeOnCompletion {
            val owned = synchronized(lock) { entries.values.toList() }
            owned.forEach(::cancel)
        }
    }

    private fun current(id: String, attempt: Long): Boolean = synchronized(lock) { attempts[id] == attempt }

    suspend fun login(entry: NetworkEntry, authKey: String, editing: Boolean): StoreResult<NetworkEntry> {
        cancel(entry.summary())
        val attempt = synchronized(lock) { sequence.incrementAndGet().also { attempts[entry.id] = it } }
        var heldEntry: NetworkSummary? = null
        var published = false
        try {
            val result = save(entry, editing)
            if (result !is StoreResult.Saved) return result
            val saved = result.value.summary()
            val job = synchronized(lock) {
                if (!scope.isActive || attempts[entry.id] != attempt) throw CancellationException("login superseded")
                backend.hold(saved, attempt)
                heldEntry = saved
                entries[saved.id] = saved
                _flows.update { it + (saved.id to MokeViewModel.LoginFlow(attempt = attempt)) }
                scope.launch(start = CoroutineStart.LAZY) { runAttempt(saved, authKey, attempt) }.also {
                    jobs[saved.id] = it
                    published = true
                }
            }
            job.invokeOnCompletion { if (it is CancellationException) complete(saved, attempt) }
            job.start()
            // Background preparation / registration failures belong to the login flow, not the successful save.
            return result
        } finally {
            if (!published) {
                synchronized(lock) {
                    if (attempts[entry.id] == attempt) {
                        attempts.remove(entry.id)
                        entries.remove(entry.id)
                        _flows.update { if (it[entry.id]?.attempt == attempt) it - entry.id else it }
                    }
                }
                heldEntry?.let { backend.end(it, attempt) }
            }
        }
    }

    private suspend fun runAttempt(saved: NetworkSummary, authKey: String, attempt: Long) {
        var owner = saved
        try {
            val target = withContext(Dispatchers.IO) {
                currentCoroutineContext().ensureActive()
                if (!current(saved.id, attempt)) throw CancellationException("login superseded")
                val prepared = when (val result = backend.prepare(saved)) {
                    is StoreResult.Saved -> result.value
                    is StoreResult.Failed -> throw NetworkLoginPreparationException(result.reason)
                }
                currentCoroutineContext().ensureActive()
                if (prepared.id != saved.id || !prepared.tailnet || prepared.invalidControl || prepared.controlUrl != saved.controlUrl) {
                    throw NetworkLoginPreparationException(StoreFailure.CONFLICT)
                }
                val proof = prepared.networkPrepared()
                synchronized(lock) {
                    if (!scope.isActive || attempts[saved.id] != attempt) throw CancellationException("login superseded")
                    owner = saved.copy(revision = prepared.revision)
                    entries[saved.id] = owner
                    preparations[saved.id] = proof
                }
                currentCoroutineContext().ensureActive()
                if (!current(saved.id, attempt)) throw CancellationException("login superseded")
                backend.begin(owner, proof, authKey.trim(), attempt)
            }
            synchronized(lock) {
                if (attempts[saved.id] == attempt) {
                    _flows.update { it + (saved.id to MokeViewModel.LoginFlow(url = target, busy = target.isEmpty(), attempt = attempt)) }
                    if (target.isNotEmpty()) _url.value = MokeViewModel.LoginUrlRequest(saved.id, attempt, target)
                }
            }
        } catch (e: CancellationException) {
            complete(owner, attempt)
            throw e
        } catch (t: Exception) {
            val text = describe(t)
            synchronized(lock) {
                if (attempts[saved.id] == attempt) {
                    preparations.remove(saved.id)
                    _flows.update { it + (saved.id to MokeViewModel.LoginFlow(error = text, busy = false, attempt = attempt)) }
                }
            }
            backend.end(owner, attempt)
        } finally {
            if (!current(saved.id, attempt)) backend.end(owner, attempt)
        }
    }

    fun cancel(entry: NetworkSummary) = cancel(entry.id, entry)

    fun cancel(id: String, fallback: NetworkSummary? = null) {
        val (attempt, job, owner) = synchronized(lock) {
            preparations.remove(id)
            val owned = Triple(attempts.remove(id), jobs.remove(id), entries.remove(id) ?: fallback)
            _flows.update { it - id }
            _url.update { if (it?.networkId == id) null else it }
            owned
        }
        job?.cancel()
        if (attempt != null && owner != null) backend.end(owner, attempt)
    }

    fun complete(event: NetworkCompletion) {
        val prepared = event.prepared
        val entry = synchronized(lock) {
            if (preparations[prepared.network] != prepared) return
            entries[prepared.network] ?: return
        }
        complete(entry, event.attempt.toLong())
    }

    private fun complete(entry: NetworkSummary, attempt: Long) {
        val (job, owner) = synchronized(lock) {
            if (attempts[entry.id] != attempt) return
            attempts.remove(entry.id)
            preparations.remove(entry.id)
            val owned = entries.remove(entry.id) ?: entry
            _flows.update { if (it[entry.id]?.attempt == attempt) it - entry.id else it }
            _url.update { if (it?.networkId == entry.id && it.attempt == attempt) null else it }
            jobs.remove(entry.id) to owned
        }
        backend.end(owner, attempt)
        job?.cancel()
    }

    fun reopen(id: String) = synchronized(lock) {
        val flow = _flows.value[id]
        if (flow != null && flow.url.isNotEmpty() && attempts[id] == flow.attempt) {
            _url.value = MokeViewModel.LoginUrlRequest(id, flow.attempt, flow.url)
        }
    }

    fun consume(request: MokeViewModel.LoginUrlRequest): String? = synchronized(lock) {
        if (!_url.compareAndSet(request, null)) null else request.url.takeIf { attempts[request.networkId] == request.attempt }
    }
}

internal fun Prepared.networkPrepared() = NetworkPrepared(id, revision, epoch, tailnet, controlUrl, invalidControl)
