package com.briqt.moke.terminal

import android.content.Context
import com.briqt.moke.MokeApplication
import com.briqt.moke.core.uniffi.*
import com.briqt.moke.core.uniffi.TmuxScope as CoreScope
import com.briqt.moke.data.*
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import java.util.concurrent.atomic.AtomicInteger

/** The application owns deliveries even when there are no visible terminals. */
internal class KernelTmuxBackend(
    sessions: SessionManager,
    context: Context,
    hosts: HostStore,
    networks: NetworkStore,
    keys: KeyStore,
    settings: SettingsStore,
    storeMutex: Mutex,
) : TmuxBackend(sessions, context, hosts, networks, keys, settings, storeMutex) {
    private val host get() = (context.applicationContext as MokeApplication).kernelHost
    private val ingress = Mutex()
    private val workers = AtomicInteger()
    private val polling = Semaphore(4)
    private val observations = Semaphore(4)
    private val mutations = Semaphore(4)
    private lateinit var authorization: TmuxAuthorization
    internal val busy get() = workers.get() != 0 || ingress.isLocked || links.isNotEmpty()

    private suspend fun start(): Kernel {
        val kernel = host.start()
        if (!::authorization.isInitialized) {
            check(host.multiplexer == null || host.multiplexer === this)
            host.multiplexer = this
            authorization = kernel.tmuxStart()
        }
        return kernel
    }

    override fun post(input: TmuxInput) = scope.launch(start = CoroutineStart.UNDISPATCHED) {
        val result = fact(input)
        if (input is TmuxInput.Register && !result.accepted) cancel()
    }

    override suspend fun fact(input: TmuxInput): TmuxReceipt = withContext(NonCancellable) {
        ingress.withLock { start().tmuxFact(input) }
    }

    override suspend fun snapshot(key: CoreScope) = host.start().tmuxSnapshot(key)

    override suspend fun reconnectIntent(key: CoreScope) = ingress.withLock { start().tmuxIntent(key) }

    override suspend fun request(source: CoreScope, action: TmuxAction, waiterOnly: Boolean): TmuxOutcome {
        currentCoroutineContext().ensureActive()
        var pending: OperationId? = null
        try {
            withContext(NonCancellable) {
                ingress.withLock {
                    start()
                    host.admission { kernel, id ->
                        pending = id
                        if (kernel.tmuxSubmit(id, source, action) != Admission.ACCEPTED) pending = null
                    }
                }
            }
            val id = pending ?: return TmuxOutcome.Rejected
            return host.start().tmuxResult(id) ?: TmuxOutcome.Rejected
        } finally {
            pending?.let { withContext(NonCancellable) { host.start().tmuxRetire(it, waiterOnly) } }
        }
    }

    private var position = 0
    suspend fun deliver(kernel: Kernel, packet: TmuxDelivery) {
        var index = 0
        suspend fun item(body: suspend () -> Unit) {
            if (index++ < position) return
            body()
            position++
        }
        packet.views.forEachIndexed { i, view ->
            item {
                val ts = links[view.scope]?.session ?: return@item
                ts.notePaneSample(view.pane?.sample())
                if (packet.samples[i] > 0uL && ts.transport is KernelSshTransport) {
                    withContext(Dispatchers.Main.immediate) { ts.transport.projectedSample(packet.samples[i]) }
                }
            }
        }
        for (view in packet.views) item { links[view.scope]?.publish(view) }
        for (resource in packet.resources) item {
            when (resource) {
                is TmuxResource.CheckRoute -> links[resource.scope]?.let { link ->
                    link.tracker?.let { parent ->
                        scope.launch(parent) { storeMutex.withLock { updateRoute(link) } }
                    }
                }
                is TmuxResource.Finished -> host.forget(resource.root)
                is TmuxResource.Release -> dispose(resource.scope)
                is TmuxResource.Handoff -> if (!resource.accepted) dispose(resource.scope) else {
                    withContext(Dispatchers.Main.immediate) {
                        val ts = links[resource.scope]?.session ?: return@withContext
                        if (ts.isClosedByUser || !kernel.tmuxStartTemp(resource.id, resource.scope)) return@withContext
                        runCatching { ts.session.updateSize(resource.columns.toInt(), resource.rows.toInt(), 0, 0) }
                            .onFailure { post(TmuxInput.Eof(resource.scope)) }
                    }
                }
            }
        }
        for (task in packet.tasks) item {
            workers.incrementAndGet()
            scope.launch {
                try { execute(kernel, task) } finally { workers.decrementAndGet() }
            }
        }
        position = 0
    }

    private suspend fun dispose(key: CoreScope) = withContext(Dispatchers.Main.immediate) {
        val link = links.remove(key) ?: return@withContext
        link.tracker?.cancel()
        sessions.dispose(link.session)
    }

    private suspend fun route(source: CoreScope): Route.Ok? {
        val link = links[source]?.takeUnless { it.session.isClosedByUser } ?: return null
        return updateRoute(link)
    }

    private suspend fun execute(kernel: Kernel, task: TmuxTask) {
        val id = task.id
        var execution: ULong? = null
        var transferred = false
        suspend fun claim(route: Route.Ok? = null): Boolean {
            execution = kernel.tmuxClaim(id, route?.checkedRoute())
            return execution != null
        }
        suspend fun finish(reply: TmuxAnswer) {
            kernel.tmuxAnswer(id, execution, reply)
            transferred = true
        }
        try {
            when (val effect = task.effect) {
                is TmuxEffect.RememberPrepare -> {
                    if (!claim()) return
                    val evidence = effect.evidence
                    val failure = memory.remember(evidence, links[evidence.step.scope]?.session?.host,
                        authorization::commitRemember)
                    finish(TmuxAnswer.Stored(failure))
                }
                is TmuxEffect.Reuse -> storeMutex.withLock {
                    claim(route(effect.source))
                    transferred = true
                }
                is TmuxEffect.OpenTemp, is TmuxEffect.OpenSession -> withContext(Dispatchers.Main.immediate) {
                    storeMutex.withLock {
                        val key = if (effect is TmuxEffect.OpenTemp) effect.step.scope
                            else (effect as TmuxEffect.OpenSession).step.scope
                        val route = route(key)
                        if (!claim(route) || route == null) return@withLock
                        if (effect is TmuxEffect.OpenTemp) {
                            val temporary = sessions.open(
                                host = route.host.copy(persistence = SessionPersistence.NONE, forwardPorts = ""),
                                jumpHost = route.jump, network = route.network, observeTmux = true,
                                sshInsteadOfMosh = effect.sshFallback, ephemeral = true, suppressLogin = true,
                                startupCommand = "sh -c 'while IFS= read -r moke_unused; do :; done'",
                                temporaryObserver = true,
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
                                host = route.host, jumpHost = route.jump, network = route.network,
                                tmuxIntent = TmuxIntent.Open(effect.target.ref(), effect.takeOver),
                                rememberEpoch = effect.ticket.toLong(), sshInsteadOfMosh = effect.sshFallback,
                            )
                            finish(TmuxAnswer.Opened(destination.id))
                        }
                    }
                }
                is TmuxEffect.Observe, is TmuxEffect.Operate -> {
                    val key = if (effect is TmuxEffect.Observe) effect.step.scope
                        else (effect as TmuxEffect.Operate).step.scope
                    val transport = links[key]?.session?.transport ?: return
                    val create = effect is TmuxEffect.Operate && effect.plan.mutation is TmuxMutation.Create
                    if (!task.mosh && transport is KernelSshTransport && effect is TmuxEffect.Operate) {
                        val owner = transport.operationAttempt { scope.launch { kernel.tmuxCancelApproval(id) } }
                        suspend fun submit(saved: Route.Ok?) = host.submit(owner) { _, root ->
                            transferred = kernel.tmuxWrite(id, root, saved?.checkedRoute())
                            if (!transferred) host.forget(root)
                        }
                        if (create) storeMutex.withLock { submit(route(key)) } else submit(null)
                    } else if (task.mosh && transport is MoshTransport) {
                        val read = effect is TmuxEffect.Observe
                        // A management action also needs a fresh read. Reserve
                        // capacity for that check separately from idle polling.
                        val permits = when {
                            task.backgroundRead -> polling
                            read -> observations
                            else -> mutations
                        }
                        val output = permits.withPermit {
                            val command = kernel.tmuxScript(id) ?: return
                            val accepted = if (create) storeMutex.withLock { claim(route(key)) } else claim()
                            if (!accepted) return
                            withContext(Dispatchers.IO) {
                                if (read) transport.exec(command) else transport.executeClaimedMutation(command)
                            }
                        }
                        finish(TmuxAnswer.Output(output))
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
