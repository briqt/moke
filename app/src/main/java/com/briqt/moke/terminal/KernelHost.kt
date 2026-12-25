package com.briqt.moke.terminal

import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import com.briqt.moke.MokeApplication
import com.briqt.moke.core.uniffi.*
import com.briqt.moke.data.*
import com.briqt.moke.net.NetworkCuts
import com.briqt.moke.net.NetworkException
import com.briqt.moke.net.NetHost
import com.briqt.moke.net.connectFailureText
import com.briqt.moke.net.networkException
import com.briqt.moke.net.routeUnavailable
import com.briqt.moke.terminal.attach.AttachmentBarrier
import com.briqt.moke.terminal.sftp.TransferFiles
import com.briqt.moke.terminal.sftp.TransferHost
import com.briqt.moke.terminal.sftp.TransferOwner
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit

/** Maximum time a recovery waits for a retiring page. */
internal const val FILE_RETIREMENT_MILLIS = 30_000L

/** One application reader. Views may disappear while a prompt or ticket is outstanding. */
internal class KernelHost(
    private val app: MokeApplication,
    val scope: CoroutineScope,
    private val acquire: suspend () -> Kernel = ::applicationKernel,
) {
    internal interface TmuxDeliveries {
        val busy: Boolean
        suspend fun deliver(kernel: Kernel, packet: TmuxDelivery)
    }
    @Volatile var multiplexer: TmuxDeliveries? = null
    // The single reader owns at most one batch, through acknowledgement.
    @Volatile var deliveringTmux = false
        private set
    internal interface StoreRequests {
        suspend fun answer(request: StoreCall, authorize: () -> Boolean = { false }): StoreReply
    }
    @Volatile var storeRequests: StoreRequests? = null
    @Volatile var syncRequests: com.briqt.moke.sync.SyncRequests? = null
    private val syncPermits = kotlinx.coroutines.sync.Semaphore(2)
    internal val networkActions = com.briqt.moke.data.kernel.NetworkActions()
    private val permits = kotlinx.coroutines.sync.Semaphore(2)
    private val records = Dispatchers.IO.limitedParallelism(2)
    private val resolution = Dispatchers.IO.limitedParallelism(1)
    internal lateinit var storeRoot: OperationId
        private set
    private enum class Shutdown { OPEN, DRAINING, NETWORK, UNBOUND, DELIVERED }
    @Volatile private var shutdown = Shutdown.OPEN
    private val startup = Mutex()
    private val producer = Mutex()
    private var serial = System.nanoTime().toULong() and Long.MAX_VALUE.toULong()
    private var reader: Job? = null
    @Volatile private var running: Kernel? = null
    private val owners = ConcurrentHashMap<ULong, KernelOwner>()
    internal val storage = Dispatchers.IO.limitedParallelism(4)
    // A provider may hold the removal of a file for long, which must not take the threads that drain an attempt.
    private val removals = Dispatchers.IO.limitedParallelism(4)
    private val cleanup = Dispatchers.IO.limitedParallelism(2)
    private val local = Dispatchers.IO.limitedParallelism(4)
    /** Answers the file requests of file owners; without it they fail. */
    @Volatile var fileRequests: FileRequests? = null
    @Volatile var netRequests: NetHost? = null
    @Volatile var networkSource: OperationId? = null

    internal data class NetworkBinding(val kernel: Kernel, val source: OperationId)
    /** The network runtime while it takes work from outside: from its opening until the application closes it. */
    internal val networkBindings = MutableStateFlow<NetworkBinding?>(null)

    internal suspend fun networkPathChanged() {
        running?.networkPathChanged()
    }

    internal fun boundTo(kernel: Kernel, root: OperationId): Boolean =
        shutdown == Shutdown.OPEN && running === kernel && storeRoot == root

    internal suspend fun boundKernel(root: OperationId): Kernel? = startup.withLock {
        running?.takeIf { boundTo(it, root) }
    }

    suspend fun start(): Kernel = storeBinding().first

    internal suspend fun storeBinding(): Pair<Kernel, OperationId> {
        check(shutdown == Shutdown.OPEN)
        return startup.withLock {
            check(shutdown == Shutdown.OPEN)
            val kernel = running ?: open()
            kernel to storeRoot
        }
    }

    /** Run a short follow-up on the original binding, serialized with unbind and close. */
    internal suspend fun withStoreRoot(root: OperationId, action: suspend (Kernel) -> Unit) {
        startup.withLock {
            val kernel = running ?: return
            if (shutdown == Shutdown.OPEN && storeRoot == root) action(kernel)
        }
    }

    private suspend fun open(): Kernel = withContext(NonCancellable) {
        val kernel = acquire()
        storeRoot = OperationId(kernel.instance(), ++serial)
        check(kernel.storeOpen(storeRoot, NetworkEntry.OFFICIAL_CONTROL_URL) == Admission.ACCEPTED)
        app.sessions.bindEpochs(storeRoot)
        running = kernel
        reader = scope.launch {
            try {
                consume(kernel)
            } catch (failure: Throwable) {
                ensureActive()
                // The application scope logs uncaught errors. Losing the
                // only control reader must instead terminate the process.
                val fatal = AssertionError("Terminal coordination failed", failure)
                Handler(Looper.getMainLooper()).post { throw fatal }
            }
        }
        // Publish the source before the runtime can send its first directory read.
        val source = OperationId(kernel.instance(), ++serial)
        networkSource = source
        if (kernel.networkOpen(source, NetworkFacts(android.os.Build.MODEL.orEmpty())) != Admission.ACCEPTED) {
            networkSource = null
        } else {
            networkBindings.value = NetworkBinding(kernel, source)
        }
        kernel
    }

    internal suspend fun networkBinding(): Pair<Kernel, OperationId> {
        val (kernel, root) = storeBinding()
        val source = networkSource
        check(source != null && boundTo(kernel, root))
        return kernel to source
    }

    private val cuts = MutableStateFlow<NetworkCuts?>(null)
    /** For file pages, which belong to an activity. The kernel has already ended their work. */
    internal val networkCuts: StateFlow<NetworkCuts?> = cuts.asStateFlow()

    internal suspend fun evicted(id: String, epoch: ULong): Boolean = withContext(Dispatchers.Main.immediate) {
        cuts.update { last -> (last?.takeIf { it.binding == storeRoot } ?: NetworkCuts(storeRoot)).with(id, epoch) }
        app.sessions.sessions.value.filter {
            it.network?.id == id && it.scopeKey.networkEpoch.toULong() < epoch
        }.forEach { app.sessions.close(it.id) }
        true
    }

    /** A failed drain keeps its reader and completed phases for the next attempt. */
    @Volatile internal var stopTransfers: (suspend () -> Unit)? = null

    internal suspend fun finishApplication() {
        stopTransfers?.invoke()
        finishAfterTransfers()
    }

    private suspend fun finishAfterTransfers() = producer.withLock {
        startup.withLock close@{
            val kernel = running ?: return@close
            networkBindings.value = null
            if (shutdown == Shutdown.OPEN) shutdown = Shutdown.DRAINING
            if (shutdown == Shutdown.DRAINING) {
                networkSource?.let { check(kernel.networkSeal(it)) }
                check(withTimeout(65_000) { kernel.storeFinish(storeRoot) })
                shutdown = Shutdown.NETWORK
            }
            if (shutdown == Shutdown.NETWORK) {
                networkSource?.let { check(withTimeout(10_000) { kernel.networkFinish(it) }) }
                app.sessions.bindEpochs(null)
                shutdown = Shutdown.UNBOUND
            }
            if (shutdown == Shutdown.UNBOUND) {
                withTimeout(5_000) { while (!work.isEmpty() || !reclaims.idle) yield() }
                check(owners.isEmpty() && work.isEmpty())
                if (multiplexer != null) withTimeout(5_000) { check(kernel.tmuxFinish()) }
                shutdown = Shutdown.DELIVERED
            }
            reader?.cancelAndJoin()
            reader = null
            networkSource = null
            multiplexer = null
            delivered = 0uL
            deliveringTmux = false
            kernel.close()
            running = null
            shutdown = Shutdown.OPEN
        }
    }

    internal val idle get() = owners.values.all { it is TransferOwner } && work.isEmpty() && reclaims.idle && multiplexer?.busy != true

    suspend fun <T> admission(block: suspend (Kernel, OperationId) -> T): T {
        val kernel = start()
        return producer.withLock {
            check(shutdown == Shutdown.OPEN && running === kernel)
            block(kernel, OperationId(kernel.instance(), ++serial))
        }
    }

    /** A delayed follow-up must not start a new storage binding. */
    internal suspend fun <T> storeAdmission(
        expected: OperationId?, block: suspend (Kernel, OperationId) -> T,
    ): T? {
        if (expected == null) return admission(block)
        return producer.withLock {
            val kernel = running ?: return@withLock null
            if (!boundTo(kernel, expected)) return@withLock null
            block(kernel, OperationId(expected.instance, ++serial))
        }
    }

    private val resumes = java.util.concurrent.atomic.AtomicLong()
    private var resumeJob: Job? = null

    @Synchronized fun resume() {
        if (shutdown != Shutdown.OPEN) return
        val kernel = running ?: return
        val source = networkSource
        val root = storeRoot
        val epoch = resumes.incrementAndGet().toULong()
        resumeJob?.cancel()
        resumeJob = scope.launch {
            kernel.reportResume()
            val active = owners.entries.mapNotNull { (serial, owner) ->
                (owner as? HostAttempt)?.let { serial to it }
            }
            val ids = active.mapNotNull { it.second.binding.route.network?.id }.distinct()
            val checked = async { ids.zip(kernel.networkResumed(ids)).toMap() }
            for ((serial, owner) in active) launch {
                val op = OperationId(kernel.instance(), serial)
                kernel.terminal(op)?.use { terminal ->
                    terminal.beginResume(epoch)
                    owner.reconcileResume(
                        verified = {
                            val id = owner.binding.route.network?.id
                            id == null || checked.await()[id] == true ||
                                (source != null && kernel.networkWaitVerified(source, id))
                        },
                        current = {
                            resumes.get().toULong() == epoch && boundTo(kernel, root) &&
                                networkSource == source && owners[serial] === owner
                        },
                    ) { valid -> terminal.reconcileResume(epoch, valid) }
                }
            }
        }
    }

    suspend fun <T> submit(owner: KernelOwner, block: suspend (Kernel, OperationId) -> T): T {
        val kernel = start()
        return producer.withLock {
            check(shutdown == Shutdown.OPEN && running === kernel)
            val op = OperationId(kernel.instance(), ++serial)
            owners[op.serial] = owner
            try {
                block(kernel, op)
            } catch (failure: Throwable) {
                // A lost admission receipt does not prove that no work started.
                withContext(NonCancellable) {
                    try {
                        if (kernel.operation(op) != null) dispose(op)
                    } finally {
                        forget(op)
                    }
                }
                throw failure
            }
        }
    }

    /**
     * Admits an owner together with the guard of its resources. The kernel
     * admits both or neither; a guard it admitted ends itself and is always
     * settled, never cancelled.
     */
    suspend fun <T> submitGuarded(owner: HostAttempt, guard: HostAttempt, block: suspend (Kernel, OperationId, OperationId) -> T): T {
        val kernel = start()
        return producer.withLock {
            check(shutdown == Shutdown.OPEN && running === kernel)
            val op = OperationId(kernel.instance(), ++serial)
            val paired = OperationId(kernel.instance(), ++serial)
            owners[op.serial] = owner
            owners[paired.serial] = guard
            val result = try {
                block(kernel, op, paired)
            } catch (failure: Throwable) {
                // A lost admission receipt does not prove that neither was admitted.
                withContext(NonCancellable) {
                    try {
                        if (kernel.operation(op) != null) dispose(op)
                    } finally {
                        forget(op)
                        if (kernel.operation(paired) != null) scope.launch { settle(paired) } else forget(paired)
                    }
                }
                throw failure
            }
            scope.launch { settle(paired) }
            result
        }
    }

    /**
     * Admits an owner the kernel tracks by its root alone, such as a file owner. A lost admission receipt is
     * taken over through the root: an owner the kernel admitted is revoked and drained before the root is
     * forgotten.
     */
    suspend fun <T> submitOwned(owner: HostAttempt, block: suspend (Kernel, OperationId) -> T): T {
        val kernel = start()
        return producer.withLock {
            check(shutdown == Shutdown.OPEN && running === kernel)
            val op = OperationId(kernel.instance(), ++serial)
            owner.fileRoot = "${op.instance}:${op.serial}"
            owners[op.serial] = owner
            try {
                block(kernel, op)
            } catch (failure: Throwable) {
                withContext(NonCancellable) {
                    if (kernel.filesCancel(op) == null || kernel.filesDrain(op)) {
                        forget(op)
                    } else {
                        drainDetached(kernel, op, owner)
                    }
                }
                throw failure
            }
        }
    }

    // Nobody may come back for the root of a failed admission, a finished upload or a closed page.
    // Keep its owner, and its place in the kernel, until the original network return has settled.
    private fun drainDetached(kernel: Kernel, root: OperationId, owner: HostAttempt) {
        if (owner.draining.getAndSet(true)) return
        scope.launch {
            while (owners[root.serial] === owner && running === kernel) {
                if (drained(kernel, root)) {
                    forget(root)
                    return@launch
                }
            }
        }
    }

    /** Waits for a bounded time. Of several waits for one root only one takes it, and the others find it gone. */
    private suspend fun drained(kernel: Kernel, root: OperationId): Boolean =
        kernel.filesDrain(root) || kernel.filesLookup(root) == null

    /** Fails if the network keeps the root for too long. It is drained in the background from then on, and a retry
     * waits for the same end. A retry may find the root already drained. It still waits for the original attempt's
     * work. After this point no request can open another dial for the root. */
    suspend fun closeOwned(root: OperationId, owner: HostAttempt) {
        // The admitted owner pins its kernel until the page has drained. A retry
        // after that point only waits for the original attempt's remaining work.
        if (owners[root.serial] === owner) {
            val kernel = checkNotNull(running)
            if (kernel.filesCancel(root) != null && !drained(kernel, root)) {
                drainDetached(kernel, root, owner)
                error("File dial cleanup pending")
            }
            forget(root)
        }
        withTimeout(FILE_RETIREMENT_MILLIS) {
            reclaimedWork.first { work.values.none { it.owner === owner } }
        }
        check(!owner.cleanupFailed.getAndSet(false))
    }

    /** Waits until a guard has ended by itself, then releases it. */
    private suspend fun settle(root: OperationId) {
        val kernel = running ?: return
        val attempt = owners[root.serial] ?: return
        attempt.terminalAck.await()
        if (kernel.dispose(root)) forget(root)
    }

    fun forget(root: OperationId) { owners.remove(root.serial)?.cancel() }

    suspend fun dispose(root: OperationId) {
        val kernel = running ?: return
        val attempt = owners[root.serial] ?: return
        attempt.cancel()
        kernel.cancel(root)
        attempt.terminalAck.await()
        if (kernel.dispose(root)) forget(root)
    }

    internal class Work(val owner: KernelOwner?) {
        val waiter = TailscaleSshAuth.Owner()
        /** A local descriptor an answer handed over, until the kernel takes it. */
        @Volatile var handed: AutoCloseable? = null

        suspend fun respond(response: HostAnswer, release: () -> Job?, send: suspend () -> Decision): Decision {
            // A cancellation batch may already be disposing this request.
            // Withhold abandonment until the unoffered resource is closed.
            val abandoned = handed != null && response !is HostAnswer.File && response !is HostAnswer.Attempt
            if (abandoned) release()?.join()
            val decision = send()
            if (!abandoned && decision == Decision.INVALID && handed != null) {
                release()
            }
            return decision
        }
    }
    internal class WorkTable(private val clock: () -> ULong = { SystemClock.elapsedRealtime().toULong() }) {
        private val trust = com.briqt.moke.data.kernel.TrustGate(clock)
        private val items = ConcurrentHashMap<OperationId, Work>()
        val values get() = items.values
        operator fun get(id: OperationId) = items[id]
        fun isEmpty() = items.isEmpty()
        fun begin(id: OperationId, owner: KernelOwner?): Work? =
            Work(owner).takeIf { items.putIfAbsent(id, it) == null }

        fun arm(id: OperationId, task: Work, job: HostWork) {
            val call = (job.request as? HostRequest.Storage)?.call
            if (job.request is HostRequest.Verify || call is StoreCall.Write && call.waiter != null) {
                trust.register(id, job.deadlineMs, job.request is HostRequest.Verify)
                task.waiter.onCancel { trust.close(id) }
            }
        }

        /** The interrupt of an expired request may arrive later than its deadline. */
        fun live(task: Work, job: HostWork) = !task.waiter.isCancelled && clock() < job.deadlineMs
        fun claim(id: OperationId, waiter: ULong) = trust.claim(id, waiter)
        fun close(id: OperationId) = trust.close(id)
        fun interrupt(id: OperationId) {
            close(id)
            items[id]?.waiter?.cancel()
        }
        fun remove(id: OperationId) {
            close(id)
            items.remove(id)
        }
    }

    private val work = WorkTable()
    /** Counts reclaimed requests, so a waiter rechecks [work] after each. */
    private val reclaimedWork = MutableStateFlow(0L)
    private val reclaims = Reclaims(
        scope,
        owns = { it.serial shr 63 != 0uL },
        dispose = { op -> checkNotNull(running).dispose(op) },
        reclaimed = { op -> work.remove(op); reclaimedWork.update { it + 1 } },
    )

    /** Returns what a request holds off the control reader; its disposal waits for that. */
    private fun release(id: RequestId): Job? {
        val item = work[id.owner] ?: return null
        return reclaims.close(id.owner) {
            try {
                release(item)
            } catch (failure: Throwable) {
                (item.owner as? HostAttempt)?.cleanupFailed?.set(true)
                throw failure
            }
        }
    }

    private suspend fun release(item: Work) {
        item.handed?.let { handed ->
            item.handed = null
            withContext(cleanup) { handed.close() }
        }
    }

    // Delivery commits us to one answer, even if the body is gone or the
    // scope is cancelled before a worker starts. The reader only dispatches.
    @OptIn(DelicateCoroutinesApi::class)
    private fun launchNetwork(kernel: Kernel, id: RequestId, adapter: NetHost?) {
        scope.launch(Dispatchers.Default, start = CoroutineStart.ATOMIC) {
            withContext(NonCancellable) {
                val job = runCatching { kernel.hostWork(id) }.getOrNull()
                val response = when (val request = job?.request) {
                    null -> HostAnswer.Net(NetReply.NotExecuted)
                    is HostRequest.Net -> try {
                        HostAnswer.Net(adapter?.answer(id.owner.instance, request.call, job.deadlineMs) ?: NetReply.NotExecuted)
                    } finally {
                        (request.call as? NetCall.StartLocalRelay)?.auth?.clear()
                    }
                    else -> HostAnswer.Failed
                }
                work.close(id.owner)
                val decision = kernel.answerHost(id, response)
                reclaims.answered(id.owner, response, decision)
            }
        }
    }

    private fun launchWork(kernel: Kernel, item: Notice.Request) {
        val op = item.id.owner
        // Classify by the source, since an expired request has no body.
        val source = networkSource
        if (source != null && source.instance == op.instance && source.serial == item.source) {
            work.begin(op, null) ?: return
            launchNetwork(kernel, item.id, netRequests)
            return
        }
        val task = work.begin(op, owners[item.source]) ?: return
        scope.launch {
            val owner = task.owner as? HostAttempt
            var file = false
            val response = try {
                val job = checkNotNull(kernel.hostWork(item.id))
                file = job.request.isFile()
                val call = (job.request as? HostRequest.Storage)?.call
                work.arm(op, task, job)
                val revoked = job.request as? HostRequest.NetworkRevoked
                if (job.request is HostRequest.Sync) {
                    syncPermits.withPermit {
                        val adapter = checkNotNull(syncRequests)
                        HostAnswer.Sync(adapter.answer((job.request as HostRequest.Sync).call, task.waiter))
                    }
                } else if (revoked != null) {
                    app.sessions.applyNetworkEpoch(OperationId(op.instance, item.source), revoked.network, revoked.epoch.toLong())
                    HostAnswer.Done
                } else if (job.request == HostRequest.AttachSettle) {
                    owner?.settleAttachment(task.waiter) ?: HostAnswer.Settled(false)
                } else if (job.request is HostRequest.Transfer) {
                    val call = (job.request as HostRequest.Transfer).call
                    withContext(if (call is TransferCall.Measure || call is TransferCall.Discard) removals else storage) {
                        when (val source = task.owner) {
                            is TransferOwner -> source.host.answer(call, { work.live(task, job) }) { task.handed = it }
                            is HostAttempt -> source.transferHost?.answer(call, source) ?: HostAnswer.Failed
                            else -> HostAnswer.Failed
                        }
                    }
                } else if (file) withContext(local) {
                    val files = owner?.transferFiles ?: fileRequests ?: return@withContext HostAnswer.Failed
                    files.answer(item.source, op.serial, job) { task.handed = it }
                } else if (call != null) {
                    withContext(if (call is StoreCall.Resolve) resolution else records) {
                        val adapter = storeRequests ?: app.legacyBlobs
                        suspend fun respond() = adapter.answer(call) {
                            val serial = (call as? StoreCall.Write)?.waiter
                            serial != null && work.claim(op, serial)
                        }
                        val reply = if (call is StoreCall.Resolve) respond() else permits.withPermit { respond() }
                        HostAnswer.Storage(reply)
                    }
                } else {
                    val pool = when (job.request) {
                        is HostRequest.Verify -> Dispatchers.IO
                        else -> storage
                    }
                    withContext(pool) {
                        checkNotNull(owner).answer(job, task.waiter, op.serial) {
                            scope.launch { runCatching { kernel.dismissApproval(op) } }
                        }
                    }
                }
            } catch (failure: Exception) {
                if (file) HostAnswer.Failed else owner?.failed(failure, op.serial) ?: HostAnswer.Failed
            }
            work.close(op)
            val decision = task.respond(response, { release(item.id) }) { kernel.answerHost(item.id, response) }
            // A prompt whose answer came too late for the kernel is over: no dial will name it.
            if (response is HostAnswer.Approval && decision != Decision.ACCEPTED) owner?.withdraw(op.serial)
            reclaims.answered(op, response, decision)
        }
    }

    private var delivered = 0uL
    private suspend fun consume(kernel: Kernel) {
        while (currentCoroutineContext().isActive) {
            val batch = kernel.nextControl()
            deliveringTmux = batch.items.any { it is Notice.Tmux }
            // Counted before anything in the batch can try to dispose them.
            val requests = reclaims.received(batch)
            val ended = mutableSetOf<OperationId>()
            for (item in batch.items) {
                when (item) {
                    is Notice.Request -> launchWork(kernel, item)
                    is Notice.Interrupt -> work.interrupt(item.id.owner)
                    is Notice.Handoff -> if (!item.accepted) release(item.id)
                    is Notice.Release -> release(item.id)
                    is Notice.Terminal -> ended.add(item.op)
                    is Notice.Result -> Unit
                    is Notice.Tmux -> if (item.sequence > delivered) {
                        // What tmux shows is not worth the only control reader, and every terminal with it.
                        try {
                            val delivery = checkNotNull(kernel.tmuxDelivery(item.sequence))
                            checkNotNull(multiplexer).deliver(kernel, delivery)
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (failure: Exception) {
                            Log.w("moke-terminal", "tmux update lost", failure)
                        }
                        delivered = item.sequence
                    }
                }
            }
            // The acknowledgement confirms delivery only; disposal waits for closes.
            check(kernel.ack(batch.instance, batch.sequence))
            deliveringTmux = false
            for (op in ended) owners[op.serial]?.terminalAck?.complete(Unit)
            reclaims.acknowledged(requests)
        }
    }
}

/**
 * Disposes control requests, whichever path ends one: an acknowledged batch,
 * a finished close or an answer. A request is disposed once, only after
 * every batch that carried its notices was acknowledged and every close of
 * what it held has finished. A refused disposal keeps the duty for the next
 * of those events. Closes run off the control reader, and a repeated notice
 * reuses the close already under way.
 */
internal class Reclaims(
    private val scope: CoroutineScope,
    private val owns: (OperationId) -> Boolean,
    private val dispose: suspend (OperationId) -> Boolean,
    private val reclaimed: (OperationId) -> Unit,
) {
    private class Duty {
        var unacknowledged = 0
        var closeStarted = false
        var closing = false
        var disposing = false
        var again = false
        var done = false
    }
    private val duties = ConcurrentHashMap<OperationId, Duty>()

    val idle get() = duties.isEmpty()

    /** The requests [batch] carries, counted until [acknowledged]. */
    fun received(batch: ControlBatch): List<OperationId> =
        batch.items.mapNotNull { it.owner() }.filter(owns).distinct().onEach { op ->
            val duty = duties.computeIfAbsent(op) { Duty() }
            synchronized(duty) { duty.unacknowledged++ }
        }

    /** After the batch of [requests] was acknowledged. */
    suspend fun acknowledged(requests: List<OperationId>) {
        for (op in requests) {
            duties[op]?.let { synchronized(it) { it.unacknowledged-- } }
            attempt(op)
        }
    }

    /** Closes what [op] holds at most once, off the caller. `null` when nothing new started. */
    fun close(op: OperationId, close: suspend () -> Unit): Job? {
        val duty = duties[op] ?: return null
        synchronized(duty) {
            if (duty.closeStarted) return null
            duty.closeStarted = true
            duty.closing = true
        }
        return scope.launch {
            try {
                close()
            } finally {
                withContext(NonCancellable) {
                    synchronized(duty) { duty.closing = false }
                    attempt(op)
                }
            }
        }
    }

    /**
     * After the host answered [op]. A resource it handed over comes back as a
     * handoff the reader registers, so only that batch, a later release and
     * the close drive disposal; trying here could pass the checks before the
     * reader registers the close. Any other answer tries once.
     */
    suspend fun answered(op: OperationId, answer: HostAnswer, decision: Decision) {
        val handedOver = answer is HostAnswer.File || answer is HostAnswer.Attempt
        if (!handedOver || decision == Decision.INVALID) attempt(op)
    }

    /** Disposes [op] unless a batch or a close still holds it back. */
    suspend fun attempt(op: OperationId) {
        val duty = duties[op] ?: return
        while (true) {
            synchronized(duty) {
                if (duty.disposing) {
                    duty.again = true
                    return
                }
                if (duty.done || duty.unacknowledged > 0 || duty.closing) return
                duty.disposing = true
                duty.again = false
            }
            val disposed = try {
                dispose(op)
            } catch (failure: Throwable) {
                synchronized(duty) { duty.disposing = false }
                throw failure
            }
            val retry = synchronized(duty) {
                duty.disposing = false
                duty.done = disposed
                !disposed && duty.again
            }
            if (disposed) {
                duties.remove(op, duty)
                reclaimed(op)
                return
            }
            if (!retry) return
        }
    }
}

private fun Notice.owner(): OperationId? = when (this) {
    is Notice.Request -> id.owner
    is Notice.Interrupt -> id.owner
    is Notice.Handoff -> id.owner
    is Notice.Release -> id.owner
    is Notice.Result -> op
    is Notice.Terminal -> op
    is Notice.Tmux -> null
}

private fun HostRequest.isFile() = this is HostRequest.FileOpen || this is HostRequest.FileCreate ||
    this is HostRequest.FileStat || this is HostRequest.FileFinish

/** Answers the file requests of file owners. */
internal interface FileRequests {
    /**
     * Answers [job] of the root [source]. An answer that hands over a descriptor names [resource] and registers
     * the descriptor with [hand] as its last step; the host closes it unless the kernel takes it over.
     */
    suspend fun answer(source: ULong, resource: ULong, job: HostWork, hand: (AutoCloseable) -> Unit): HostAnswer
}

/** What the host keeps for one admitted root until the kernel reports its end. */
internal open class KernelOwner {
    val terminalAck = CompletableDeferred<Unit>()
    open fun cancel() {}
}

internal class HostAttempt(
    internal val app: MokeApplication,
    private val access: ConnectionAccess,
    val binding: ConnectionBinding,
    private val cancelApproval: () -> Unit,
) : KernelOwner() {
    private val route = binding.route
    /** Set before publishing a file owner. Terminal dials have no file root. */
    internal var fileRoot: String? = null
    internal var transferFiles: TransferFiles? = null
    internal var transferHost: TransferHost? = null
    internal val cleanupFailed = AtomicBoolean()
    /** Its root is being drained in the background. */
    internal val draining = AtomicBoolean()
    internal var attachmentBarrier: (() -> AttachmentBarrier?)? = null

    /** The control reader never waits for the terminal pump. Interrupt, close and pump exit all
     * settle this one request, even when the command it waits for never runs. */
    suspend fun settleAttachment(waiter: TailscaleSshAuth.Owner): HostAnswer.Settled {
        val interrupted = CompletableDeferred<Unit>()
        val unregister = owner.onCancel(waiter::cancel)
        val release = waiter.onCancel { interrupted.complete(Unit) }
        return try {
            withContext(Dispatchers.Main.immediate) {
                val barrier = if (waiter.isCancelled) null else attachmentBarrier?.invoke()
                val passed = barrier != null && kotlinx.coroutines.selects.select {
                    interrupted.onAwait { false }
                    barrier.gate.onAwait { it }
                }
                // A later context command may still be waiting behind this barrier.
                HostAnswer.Settled(passed && !waiter.isCancelled && barrier.current())
            }
        } catch (_: Exception) {
            HostAnswer.Settled(false)
        } finally {
            release()
            unregister()
        }
    }
    val owner = TailscaleSshAuth.Owner()
    @Volatile var failure: Throwable? = null
    /** The prompt on show and the request whose answer showed it. */
    private class Shown(val request: ULong, val approval: TailscaleSshAuth.Approval)
    // The kernel numbers requests in the order it makes them, so a later dial's prompt has the higher number.
    private val prompts = Any()
    private var shown: Shown? = null
    /** The highest request that showed a prompt. Taking a prompt down does not lower it. */
    private var newest = 0uL
    private var ended = false
    /** Runs just before an authentication request shows or withdraws a prompt. */
    @Volatile internal var beforePromptChangeForTest: ((ULong) -> Unit)? = null

    override fun cancel() {
        owner.cancel()
        val taken = synchronized(prompts) {
            ended = true
            shown.also { shown = null }
        }
        taken?.approval?.close()
    }

    /**
     * Shows [approval] for [request] unless a later request already showed one or the attempt ended, and closes the
     * prompt it replaces. A refused prompt is closed and nothing on show changes.
     */
    private fun show(request: ULong, approval: TailscaleSshAuth.Approval): Boolean {
        var accepted = false
        val replaced = synchronized(prompts) {
            if (ended || request <= newest) return@synchronized null
            accepted = true
            newest = request
            shown.also { shown = Shown(request, approval) }
        }
        if (accepted) replaced?.approval?.close() else approval.close()
        return accepted
    }

    /**
     * Closes the prompt that [request]'s answer showed, if it is still the one on show. A late request from an
     * earlier dial names an earlier prompt and leaves the current one alone.
     */
    fun withdraw(request: ULong?) {
        if (request == null) return
        val taken = synchronized(prompts) { shown?.takeIf { it.request == request }?.also { shown = null } }
        taken?.approval?.close()
    }

    /** Text for the prompt that [request]'s answer showed, if it is still the one on show. */
    private fun banner(request: ULong?, text: String) {
        val current = synchronized(prompts) { shown?.takeIf { request != null && it.request == request } }
        current?.approval?.banner(text)
    }

    private val dials = DialRecords()

    /** The failure the host recorded for the dial whose preparation was request [dial], if any. */
    fun dialRecord(dial: ULong): Throwable? = dials[dial]

    private fun note(request: ULong?, cause: Throwable) {
        failure = cause
        if (request != null) dials.note(request, cause)
    }

    fun failed(cause: Throwable, request: ULong? = null): HostAnswer {
        note(request, cause)
        val network = cause.networkException()
        val known = network != null || cause.routeUnavailable() != null ||
            cause is SshIdentityException || cause is TailscaleSshAuthException
        if (!known) return HostAnswer.Failed
        val line = TerminalStatusText.connectFailed(app, cause.connectFailureText(app))
        val code = network?.code ?: cause.routeUnavailable()?.let {
            when (it.refusal) {
                Route.Loading -> "BUSY"
                is Route.Unreadable -> "INTERNAL"
                else -> "ROUTE_CHANGED"
            }
        }
        return HostAnswer.Failure(line, code)
    }

    // Cancel only the read. The worker must still answer and settle any resources.
    private suspend fun <T> read(
        waiter: TailscaleSshAuth.Owner, deadline: ULong, block: suspend () -> T,
    ): T = coroutineScope {
        val reading = coroutineContext.job
        val detach = waiter.onCancel { reading.cancel() }
        try {
            reading.ensureActive()
            val now = SystemClock.elapsedRealtime().toULong()
            if (now >= deadline) throw CancellationException()
            val remaining = (deadline - now).coerceAtMost(Long.MAX_VALUE.toULong()).toLong()
            val result = withTimeout(remaining) { block() }
            reading.ensureActive()
            if (owner.isCancelled || waiter.isCancelled || SystemClock.elapsedRealtime().toULong() >= deadline) {
                throw CancellationException()
            }
            result
        } finally {
            detach()
        }
    }

    suspend fun revalidate() = read(owner, ULong.MAX_VALUE) { access.check(binding) }

    /** A lease sample alone cannot authorize a suspended session. */
    suspend fun reconcileResume(
        verified: suspend () -> Boolean,
        current: () -> Boolean,
        settle: suspend (Boolean) -> Unit,
    ) {
        val worker = currentCoroutineContext().job
        val detach = owner.onCancel { worker.cancel() }
        try {
            if (!verified()) return
            var backoff = 100L
            while (current() && !owner.isCancelled) {
                worker.ensureActive()
                val valid = try {
                    withContext(app.kernelHost.storage) {
                        if (!current()) throw CancellationException()
                        revalidate()
                    }
                    true
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (unavailable: RouteUnavailable) {
                    when (unavailable.refusal) {
                        Route.Loading, is Route.Unreadable -> null
                        else -> false
                    }
                } catch (_: Exception) {
                    null
                }
                // Even a waiting read can be refused at admission. Keep this
                // round pending until we have evidence about the binding.
                if (valid == null) {
                    delay(backoff)
                    backoff = (backoff * 2).coerceAtMost(2_000L)
                    continue
                }
                worker.ensureActive()
                if (current() && !owner.isCancelled) settle(valid)
                return
            }
        } finally {
            detach()
        }
    }

    /**
     * Shows the approval prompt that [request]'s answer asks for; a later prompt, its withdrawal or [cancel] closes
     * it. Null when a later request already showed one or the attempt ended.
     */
    internal fun prompt(request: ULong, name: String, dismissed: () -> Unit): TailscaleSshAuth.Approval? {
        val pending = TailscaleSshAuth.approval(name) {
            cancelApproval()
            dismissed()
        }
        beforePromptChangeForTest?.invoke(request)
        return pending.takeIf { show(request, it) }
    }

    private fun host(jump: Boolean) = if (jump) requireNotNull(route.jump) else route.host

    /**
     * [resource] is this request's serial, which names what its answer hands over, a prompt included. [dismissed] tells
     * the kernel which request's approval prompt the user dismissed.
     */
    suspend fun answer(job: HostWork, waiter: TailscaleSshAuth.Owner, resource: ULong, dismissed: () -> Unit = {}): HostAnswer {
        val release = owner.onCancel(waiter::cancel)
        val worker = currentCoroutineContext().job
        fun live() = worker.isActive && !owner.isCancelled && !waiter.isCancelled &&
            SystemClock.elapsedRealtime().toULong() < job.deadlineMs
        try {
            // Each preparation starts the record of a new dial, which keeps even its own failure.
            if (job.request is HostRequest.Prepare) dials.open(resource)
            check(live())
            val request = job.request
            // On a Telnet route the jump host is the only secure shell hop.
            if (route.host.isTelnet) check(when (request) {
                is HostRequest.Verify -> request.jump
                is HostRequest.Authenticate -> request.jump
                else -> true
            })
            return when (request) {
                is HostRequest.Sync -> HostAnswer.Failed
                is HostRequest.NetworkRevoked, is HostRequest.Storage, is HostRequest.Net -> HostAnswer.Failed
                HostRequest.Prepare -> if (route.host.isTelnet) {
                    val jump = route.jump
                    check(jump == null || validTailscaleSshRoute(jump, null, route.network))
                    val commands = read(waiter, job.deadlineMs) { access.commands(binding) }
                    val trust = jump != null && app.knownHosts.awaitsTrust(jump, route.network)
                    check(live())
                    HostAnswer.Commands(null, commands.login, trust)
                } else {
                    check(validTailscaleSshRoute(route.host, route.jump, route.network))
                    val commands = read(waiter, job.deadlineMs) { access.commands(binding) }
                    val trust = app.knownHosts.awaitsTrust(route.host, route.network.takeIf { route.jump == null }) ||
                        route.jump?.let { app.knownHosts.awaitsTrust(it, route.network) } == true
                    check(live())
                    HostAnswer.Commands(commands.startup, commands.login, trust)
                }
                is HostRequest.Route -> {
                    // A later hop ends the prompt of an earlier hop of the same dial.
                    withdraw(request.approval)
                    val current = read(waiter, job.deadlineMs) { app.sessions.storedRouteOf(route.host.id, wait = true) }
                    val verified = current.route as? Route.Ok ?: throw RouteUnavailable(route.host.id, current.route)
                    fun Route.Ok.target() = EffectiveTarget(host.routeSpec(), jump?.routeSpec(), network?.routeSpec())
                    if (current.epoch != binding.networkEpoch || !sameConnectionTarget(route.target(), verified.target())) {
                        throw RouteUnavailable(route.host.id)
                    }
                    check(live())
                    HostAnswer.Route(verified.target(), current.epoch.toULong(), current.lineage)
                }
                is HostRequest.Diagnostic -> failed(
                    NetworkException(request.code, requireNotNull(route.network), request.detail), resource,
                )
                is HostRequest.Verify -> {
                    val h = host(request.jump)
                    var notice: String? = null
                    val network = route.network.takeIf { request.jump || route.jump == null }
                    val root = app.kernelHost.storeRoot
                    val verifier = MokeHostKeyVerifier(app.knownHosts, app, { notice = it }, network?.id,
                        read = { runBlocking { app.kernelStores.fingerprints(root) } },
                        commit = { id, expected ->
                            runBlocking {
                                if (live()) app.kernelStores.fingerprint(id, expected, resource, root)
                                else KnownHosts.Commit.Cancelled
                            }
                        },
                    )
                    val key = SshHostKeyInfo(request.algorithm, request.fingerprint, request.legacy)
                    val verdict = verifier.verifyFingerprint(h.host, h.port, key, waiter, ::live)
                    if (verdict != SshHostKeyVerdict.TRUST) {
                        note(resource, SshIdentityException(notice.orEmpty()))
                        notice = notice?.let { TerminalStatusText.connectFailed(app, it) }
                    }
                    HostAnswer.Verified(verdict == SshHostKeyVerdict.TRUST, verdict == SshHostKeyVerdict.CHANGED, notice)
                }
                is HostRequest.Authenticate -> {
                    val material = read(waiter, job.deadlineMs) { access.authenticate(binding, request.jump) { it } }
                    check(live())
                    when (material) {
                        is AuthenticationMaterial.Key -> HostAnswer.Key(material.pem, material.passphrase)
                        is AuthenticationMaterial.Password -> HostAnswer.Password(material.value)
                        AuthenticationMaterial.None -> {
                            if (prompt(resource, host(request.jump).displayName, dismissed) == null) HostAnswer.Failed else {
                                if (!live()) withdraw(resource)
                                HostAnswer.Approval
                            }
                        }
                    }
                }
                is HostRequest.Banner -> {
                    banner(request.approval, request.text)
                    HostAnswer.Done
                }
                is HostRequest.Authenticated -> {
                    beforePromptChangeForTest?.invoke(resource)
                    withdraw(request.approval)
                    HostAnswer.Done
                }
                is HostRequest.Transfer -> HostAnswer.Failed
                HostRequest.AttachSettle -> HostAnswer.Settled(false)
                // The file owner's host answers these.
                is HostRequest.FileOpen, is HostRequest.FileCreate, is HostRequest.FileStat,
                is HostRequest.FileFinish -> HostAnswer.Failed
            }
        } finally { release() }
    }
}

/**
 * What the host recorded for each dial of one root, by the request number of the dial's preparation. A request
 * belongs to the latest preparation not after it, so a late answer only ever writes the record of its own dial,
 * and the first failure of a dial is kept.
 */
internal class DialRecords {
    private val dials = java.util.TreeMap<ULong, Throwable?>()

    @Synchronized fun open(prepare: ULong) {
        dials[prepare] = null
        while (dials.size > 4) dials.pollFirstEntry()
    }

    @Synchronized fun note(request: ULong, cause: Throwable) {
        val dial = dials.floorKey(request) ?: return
        if (dials[dial] == null) dials[dial] = cause
    }

    /** What was recorded for the dial whose preparation was request [prepare]; nothing for any other dial. */
    @Synchronized operator fun get(prepare: ULong): Throwable? = dials[prepare]
}
