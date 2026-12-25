package com.briqt.moke.terminal

import com.briqt.moke.data.kernel.StoredRoute
import android.content.Context
import android.util.Log
import com.briqt.moke.MokeApplication
import com.briqt.moke.core.uniffi.*
import com.briqt.moke.core.uniffi.TmuxScope as CoreScope
import com.briqt.moke.data.*
import com.briqt.moke.net.connectCheck
import com.briqt.moke.net.connectFailureText
import com.briqt.moke.net.failure
import com.briqt.moke.net.networkRecovery
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.ConcurrentHashMap

/** The application owns deliveries even when there are no visible terminals. */
internal class KernelTmuxBackend(
    sessions: SessionManager,
    context: Context,
    hosts: HostStore,
    networks: NetworkStore,
    keys: KeyStore,
    settings: SettingsStore,
    private val storeMutex: Mutex,
    private val routeRead: suspend (String, Boolean) -> StoredRoute = sessions::storedRouteOf,
) : TmuxBackend(sessions, context, hosts, networks, keys, settings), KernelHost.TmuxDeliveries {
    private val host get() = (context.applicationContext as MokeApplication).kernelHost
    private val ingress = Mutex()
    private val workers = ConcurrentHashMap<OperationId, Job>()
    internal val hasWorkers get() = workers.isNotEmpty()
    override val busy get() = ingress.isLocked || links.isNotEmpty() || host.deliveringTmux || hasWorkers

    private suspend fun start(): Kernel {
        val kernel = host.start()
        if (host.multiplexer !== this) {
            check(host.multiplexer == null)
            kernel.tmuxStart()
            host.multiplexer = this
        }
        return kernel
    }

    override fun post(input: TmuxInput) = scope.launch(start = CoroutineStart.UNDISPATCHED) {
        val result = fact(input)
        if (input is TmuxInput.Register && !result.accepted) cancel()
    }

    fun invalidateNetwork(root: OperationId, id: String, beforeEpoch: Long) {
        if (links.isEmpty()) return
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            ingress.withLock {
                // Registration and invalidation share a queue. Never start a new hub for an old receipt.
                host.withStoreRoot(root) { kernel ->
                    if (host.multiplexer === this@KernelTmuxBackend) {
                        kernel.tmuxFact(TmuxInput.NetworkInvalidated(id, beforeEpoch))
                    }
                }
            }
        }
    }

    override suspend fun fact(input: TmuxInput): TmuxReceipt = withContext(NonCancellable) {
        ingress.withLock { start().tmuxFact(input) }
    }

    override suspend fun snapshot(key: CoreScope) = host.start().tmuxSnapshot(key)

    override suspend fun reconnectIntent(key: CoreScope) = ingress.withLock { start().tmuxIntent(key) }

    override suspend fun request(source: CoreScope, action: TmuxAction, waiterOnly: Boolean): TmuxOutcome =
        withRequest(source, action, waiterOnly, Kernel::tmuxResult)

    internal suspend fun withRequest(
        source: CoreScope, action: TmuxAction, waiterOnly: Boolean,
        result: suspend (Kernel, OperationId) -> TmuxOutcome?,
    ): TmuxOutcome {
        currentCoroutineContext().ensureActive()
        var pending: Pair<Kernel, OperationId>? = null
        try {
            withContext(NonCancellable) {
                ingress.withLock {
                    start()
                    host.admission { kernel, id ->
                        pending = kernel to id
                        if (kernel.tmuxSubmit(id, source, action) != Admission.ACCEPTED) pending = null
                    }
                }
            }
            val (kernel, id) = pending ?: return TmuxOutcome.Rejected
            return result(kernel, id) ?: TmuxOutcome.Rejected
        } finally {
            // The waiter keeps this kernel alive even when new admissions have stopped.
            pending?.let { (kernel, id) ->
                withContext(NonCancellable) { kernel.tmuxRetire(id, waiterOnly) }
            }
        }
    }

    private var position = 0
    override suspend fun deliver(kernel: Kernel, packet: TmuxDelivery) {
        var index = 0
        suspend fun item(failed: suspend () -> Unit = {}, body: suspend () -> Unit) {
            if (index++ < position) return
            // Each stands for itself: a view that cannot be shown must not keep a connection or an owner.
            // The kernel does not tell twice, so it hears of what it would wait for.
            try {
                body()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                Log.w("moke-terminal", "tmux update lost", failure)
                withContext(NonCancellable) { runCatching { failed() } }
            }
            position++
        }
        packet.views.forEachIndexed { i, view ->
            item {
                val link = links[view.scope] ?: return@item
                val ts = link.session
                if (ts.isClosedByUser) return@item
                ts.notePaneSample(view)
                if (packet.samples[i] > 0uL && ts.transport is KernelTransport && !ts.transport.sampleTaken(packet.samples[i])) {
                    fun live() = links[view.scope] === link && !ts.isClosedByUser
                    if (!live()) return@item
                    withContext(Dispatchers.Main.immediate) {
                        if (live()) ts.transport.projectedSample(packet.samples[i])
                    }
                }
            }
        }
        for (view in packet.views) item { links[view.scope]?.publish(view) }
        for (resource in packet.resources) item({
            if (resource is TmuxResource.Handoff) post(TmuxInput.Eof(resource.scope))
        }) {
            when (resource) {
                is TmuxResource.CheckRoute -> links[resource.scope]?.let { link ->
                    link.tracker?.let { parent ->
                        scope.launch(parent) { updateRoute(link) }
                    }
                }
                is TmuxResource.Retired -> workers[resource.id]?.cancel()
                is TmuxResource.Finished -> host.forget(resource.root)
                is TmuxResource.Release -> dispose(resource.scope)
                is TmuxResource.Handoff -> if (!resource.accepted) dispose(resource.scope) else {
                    val ts = links[resource.scope]?.session ?: return@item
                    fun live() = links[resource.scope]?.session === ts && !ts.isClosedByUser
                    if (!live()) return@item
                    withContext(Dispatchers.Main.immediate) {
                        if (!live() || !kernel.tmuxStartTemp(resource.id, resource.scope)) return@withContext
                        if (!live()) return@withContext
                        ts.session.updateSize(resource.columns.toInt(), resource.rows.toInt(), 0, 0)
                    }
                }
            }
        }
        for (task in packet.tasks) item({ kernel.tmuxAnswer(task.id, null, TmuxAnswer.Failed) }) {
            // Register before scheduling: retirement can arrive before the worker runs.
            val worker = scope.launch(start = CoroutineStart.LAZY) { execute(kernel, task) }
            workers[task.id] = worker
            worker.invokeOnCompletion { workers.remove(task.id, worker) }
            check(worker.start())
        }
        position = 0
    }

    private suspend fun dispose(key: CoreScope) {
        val link = links.remove(key) ?: return
        // Once removed, this coroutine owns the last cleanup even if its caller is cancelled.
        withContext(NonCancellable + Dispatchers.Main.immediate) {
            link.tracker?.cancel()
            sessions.dispose(link.session)
        }
    }

    /** A stale claim did not consume the step. Leave final failure to the task owner. */
    private suspend fun retryRoute(
        key: CoreScope, attempt: suspend (Route.Ok, TmuxClaimRoute) -> Boolean,
    ) {
        val link = links[key] ?: return
        repeat(3) { index ->
            if (withRoute(link, routeRead, afterStale = index > 0, action = attempt) != true) return
        }
    }

    private suspend fun execute(kernel: Kernel, task: TmuxTask) {
        val id = task.id
        var execution: ULong? = null
        var transferred = false
        suspend fun claim(route: TmuxClaimRoute? = null): TmuxClaim {
            val result = kernel.tmuxClaim(id, route)
            execution = (result as? TmuxClaim.Claimed)?.execution
            return result
        }
        suspend fun finish(reply: TmuxAnswer) {
            kernel.tmuxAnswer(id, execution, reply)
            transferred = true
        }
        try {
            when (val effect = task.effect) {
                is TmuxEffect.RememberPrepare -> {
                    if (claim() !is TmuxClaim.Claimed) return
                    val evidence = effect.evidence
                    val session = links[evidence.step.scope]?.session
                    val failure = session?.let {
                        (context.applicationContext as MokeApplication).kernelStores.remember(evidence, it.host)
                    }
                    finish(TmuxAnswer.Stored(failure))
                }
                is TmuxEffect.Reuse -> retryRoute(effect.source) { _, saved ->
                    val result = claim(saved)
                    transferred = result is TmuxClaim.Claimed
                    result == TmuxClaim.Stale
                }
                is TmuxEffect.OpenTemp, is TmuxEffect.OpenSession -> withContext(Dispatchers.Main.immediate) {
                    val key = if (effect is TmuxEffect.OpenTemp) effect.step.scope
                        else (effect as TmuxEffect.OpenSession).step.scope
                    retryRoute(key) { route, saved ->
                        // Asked first: nothing may wait between the claim and the connection it stands for.
                        val refused = (context.applicationContext as MokeApplication)
                            .connectCheck(route.host.id, route).failure(route.host.id)
                        storeMutex.withLock {
                            val server = when (val claimed = claim(saved)) {
                                TmuxClaim.Stale -> return@withLock true
                                TmuxClaim.Rejected -> return@withLock false
                                is TmuxClaim.Claimed -> checkNotNull(claimed.server)
                            }
                            if (effect is TmuxEffect.OpenTemp) {
                                refused?.let { throw it }
                                val temporary = sessions.open(
                                    networkEpoch = saved.target.epoch,
                                    host = route.host.copy(persistence = SessionPersistence.NONE, forwardPorts = ""),
                                    jumpHost = route.jump, network = route.network, observeTmux = true,
                                    sshInsteadOfMosh = effect.sshFallback, ephemeral = true, suppressLogin = true,
                                    startupCommand = "sh -c 'while IFS= read -r moke_unused; do :; done'",
                                    temporaryObserver = true, server = server,
                                )
                                val link = temporary.tmux
                                links[link.key] = link
                                try {
                                    finish(TmuxAnswer.Temporary(link.registration()))
                                } finally {
                                    if (!transferred && kernel.tmuxExecution(id) == execution) dispose(link.key)
                                }
                            } else if (effect is TmuxEffect.OpenSession) {
                                val destination = sessions.open(
                                    networkEpoch = saved.target.epoch,
                                    host = route.host, jumpHost = route.jump, network = route.network,
                                    tmuxIntent = TmuxIntent.Open(effect.target.ref(), effect.takeOver),
                                    rememberEpoch = effect.ticket.toLong(), sshInsteadOfMosh = effect.sshFallback,
                                    refusal = refused?.connectFailureText(context), server = server,
                                )
                                destination.recovery.value = refused?.networkRecovery()
                                finish(TmuxAnswer.Opened(destination.id))
                            }
                            false
                        }
                    }
                }
                is TmuxEffect.Observe, is TmuxEffect.Operate -> {
                    val key = if (effect is TmuxEffect.Observe) effect.step.scope
                        else (effect as TmuxEffect.Operate).step.scope
                    val transport = links[key]?.session?.transport ?: return
                    val create = effect is TmuxEffect.Operate && effect.plan.mutation is TmuxMutation.Create
                    if (transport is KernelTransport && effect is TmuxEffect.Operate) {
                        suspend fun submit(saved: TmuxClaimRoute?): Boolean {
                            val owner = transport.operationAttempt { scope.launch { kernel.tmuxCancelApproval(id) } }
                            return host.submit(owner) { _, root ->
                                val result = kernel.tmuxWrite(id, root, saved)
                                transferred = result == TmuxWrite.ACCEPTED
                                if (!transferred) host.forget(root)
                                result == TmuxWrite.STALE
                            }
                        }
                        if (create) retryRoute(key) { _, saved -> submit(saved) } else submit(null)
                    }
                }
                else -> error("Unexpected terminal task")
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            // A local failure still has to settle the exact pending step.
        } finally {
            if (!transferred) withContext(NonCancellable) {
                kernel.tmuxAnswer(id, execution ?: kernel.tmuxExecution(id), TmuxAnswer.Failed)
            }
        }
    }
}
