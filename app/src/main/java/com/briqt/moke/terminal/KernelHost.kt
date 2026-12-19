package com.briqt.moke.terminal

import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import com.briqt.moke.MokeApplication
import com.briqt.moke.core.uniffi.*
import com.briqt.moke.data.*
import com.briqt.moke.net.DialTicket
import com.briqt.moke.net.connectFailureText
import com.briqt.moke.net.networkException
import com.briqt.moke.net.routeUnavailable
import com.termux.terminal.TerminalSession
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** One application reader. Views may disappear while a prompt or ticket is outstanding. */
internal class KernelHost(private val app: MokeApplication, val scope: CoroutineScope) {
    @Volatile var multiplexer: KernelTmuxBackend? = null
    private val startup = Mutex()
    private val producer = Mutex()
    private var serial = System.nanoTime().toULong() and Long.MAX_VALUE.toULong()
    private var reader: Job? = null
    @Volatile private var running: Kernel? = null
    private val owners = ConcurrentHashMap<ULong, HostAttempt>()
    private val network = Dispatchers.IO.limitedParallelism(4)
    private val storage = Dispatchers.IO.limitedParallelism(4)
    private val cleanup = Dispatchers.IO.limitedParallelism(2)

    suspend fun start(): Kernel = startup.withLock {
        running ?: applicationKernel().also { kernel ->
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
        }
    }

    /** A test application can end while the process and its native runtime survive. */
    internal suspend fun finishApplication() {
        startup.withLock {
            check(owners.isEmpty() && work.isEmpty())
            if (multiplexer != null) withTimeout(5_000) {
                check(running?.tmuxFinish() != false)
            }
            reader?.cancelAndJoin()
            reader = null
            multiplexer = null
            delivered = 0uL
            running?.close()
            running = null
        }
    }

    internal val idle get() = owners.isEmpty() && work.isEmpty() && multiplexer?.busy != true

    suspend fun <T> admission(block: suspend (Kernel, OperationId) -> T): T {
        val kernel = start()
        return producer.withLock { block(kernel, OperationId(kernel.instance(), ++serial)) }
    }

    private val resumes = java.util.concurrent.atomic.AtomicLong()
    fun resume() {
        val kernel = running ?: return
        val epoch = resumes.incrementAndGet().toULong()
        scope.launch {
            kernel.reportResume()
            for ((serial, owner) in owners) launch {
                val op = OperationId(kernel.instance(), serial)
                kernel.terminal(op)?.use { terminal ->
                    terminal.beginResume(epoch)
                    val valid = runCatching {
                        withContext(storage) { owner.revalidate() }
                        owner.binding.route.network?.let { withContext(network) { app.networks.refreshLeases(it) } }
                        !owner.owner.isCancelled
                    }.getOrDefault(false)
                    terminal.reconcileResume(epoch, valid && owners[serial] === owner)
                }
            }
        }
    }

    suspend fun <T> submit(owner: HostAttempt, block: suspend (Kernel, OperationId) -> T): T {
        val kernel = start()
        return producer.withLock {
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

    /** Waits until a guard has ended by itself, then releases it. */
    private suspend fun settle(root: OperationId) {
        val kernel = start()
        val attempt = owners[root.serial] ?: return
        attempt.terminalAck.await()
        if (kernel.dispose(root)) forget(root)
    }

    fun forget(root: OperationId) { owners.remove(root.serial)?.cancel() }

    suspend fun dispose(root: OperationId) {
        val kernel = start()
        val attempt = owners[root.serial] ?: return
        attempt.cancel()
        kernel.cancel(root)
        attempt.terminalAck.await()
        if (kernel.dispose(root)) forget(root)
    }

    private class Work(val owner: HostAttempt?) {
        val waiter = TailscaleSshAuth.Owner()
        @Volatile var ticket: DialTicket? = null
        @Volatile var relay: com.briqt.moke.net.UdpRelay? = null
        /** Set once what this request holds is being returned. */
        val returning = AtomicBoolean()
    }
    private val work = ConcurrentHashMap<OperationId, Work>()
    private val returns = Returns(scope)

    private suspend fun retire(kernel: Kernel, op: OperationId) {
        // Terminal may be acknowledged before a late offer and its rejected handoff.
        if (kernel.dispose(op)) work.remove(op)
    }

    /**
     * Returns what a request holds without holding up the control reader, then
     * confirms the request once that is closed. `false` when the request has
     * no work here.
     */
    private fun release(kernel: Kernel, id: RequestId): Boolean {
        val item = work[id.owner] ?: return false
        returns.launch(item.returning, close = { release(item) }, confirm = { retire(kernel, id.owner) })
        return true
    }

    private suspend fun release(item: Work) {
        item.relay?.let { relay ->
            item.relay = null
            withContext(cleanup) { app.networks.closeRelay(relay) }
        }
        val ticket = item.ticket ?: return
        withContext(cleanup) {
            try {
                app.networks.cancelDial(ticket).getOrThrow()
            } catch (_: IOException) {
                // Only retry transient cleanup, never replay an entire batch.
                delay(250)
                app.networks.cancelDial(ticket).getOrThrow()
            }
        }
        item.ticket = null
    }

    private fun launchWork(kernel: Kernel, item: Notice.Request) {
        val op = item.id.owner
        val task = Work(owners[item.source])
        if (work.putIfAbsent(op, task) != null) return
        scope.launch {
            val owner = task.owner
            val response = try {
                val job = checkNotNull(kernel.hostWork(item.id))
                val pool = when (job.request) {
                    is HostRequest.Verify -> Dispatchers.IO
                    is HostRequest.Gateway, HostRequest.Diagnostic, HostRequest.Resolve,
                    is HostRequest.RelayOpen, is HostRequest.RelayStart -> network
                    else -> storage
                }
                withContext(pool) {
                    val relays = object : RelayBook {
                        override fun keep(relay: com.briqt.moke.net.UdpRelay) { task.relay = relay }
                        override fun find(resource: ULong) = work[OperationId(op.instance, resource)]?.relay
                    }
                    checkNotNull(owner).answer(job, task.waiter, op.serial, { task.ticket = it }, relays) {
                        scope.launch { runCatching { kernel.dismissApproval(op) } }
                    }
                }
            } catch (failure: Exception) {
                owner?.failed(failure) ?: HostAnswer.Failed
            }
            kernel.answerHost(item.id, response)
            retire(kernel, op)
        }
    }

    private var delivered = 0uL
    private suspend fun consume(kernel: Kernel) {
        while (currentCoroutineContext().isActive) {
            val batch = kernel.nextControl()
            val touched = mutableSetOf<OperationId>()
            val ended = mutableSetOf<OperationId>()
            for (item in batch.items) {
                when (item) {
                    is Notice.Request -> launchWork(kernel, item)
                    is Notice.Interrupt -> work[item.id.owner]?.waiter?.cancel()
                    is Notice.Handoff ->
                        if (item.accepted || !release(kernel, item.id)) touched.add(item.id.owner)
                    is Notice.Release -> if (!release(kernel, item.id)) touched.add(item.id.owner)
                    is Notice.Terminal -> { touched.add(item.op); ended.add(item.op) }
                    is Notice.Result -> Unit
                    is Notice.Tmux -> if (item.sequence > delivered) {
                        val delivery = checkNotNull(kernel.tmuxDelivery(item.sequence))
                        checkNotNull(multiplexer).deliver(kernel, delivery)
                        delivered = item.sequence
                    }
                }
            }
            check(kernel.ack(batch.instance, batch.sequence))
            for (op in ended) owners[op.serial]?.terminalAck?.complete(Unit)
            for (op in touched) if (op.serial shr 63 != 0uL) retire(kernel, op)
        }
    }
}

/**
 * Returns what control requests hold without stalling the one control reader.
 * Each request is returned at most once and confirmed only after its close
 * has finished.
 */
internal class Returns(private val scope: CoroutineScope) {
    fun launch(claim: AtomicBoolean, close: suspend () -> Unit, confirm: suspend () -> Unit) {
        if (!claim.compareAndSet(false, true)) return
        scope.launch {
            try {
                close()
            } finally {
                withContext(NonCancellable) { confirm() }
            }
        }
    }
}

/** Relays held by the requests that opened them. */
internal interface RelayBook {
    fun keep(relay: com.briqt.moke.net.UdpRelay)
    fun find(resource: ULong): com.briqt.moke.net.UdpRelay?
}

internal class HostAttempt(
    internal val app: MokeApplication,
    private val access: ConnectionAccess,
    val binding: ConnectionBinding,
    private val cancelApproval: () -> Unit,
) {
    val terminalAck = CompletableDeferred<Unit>()
    private val route = binding.route
    val owner = TailscaleSshAuth.Owner()
    @Volatile var failure: Throwable? = null
    @Volatile private var approval: TailscaleSshAuth.Approval? = null
    @Volatile private var ticket: DialTicket? = null

    fun cancel() {
        owner.cancel()
        approval?.close()
    }

    fun failed(cause: Throwable): HostAnswer {
        failure = cause
        val network = cause.networkException()
        val known = network != null || cause.routeUnavailable() != null ||
            cause is SshIdentityException || cause is TailscaleSshAuthException
        if (!known) return HostAnswer.Failed
        val line = TerminalSession.statusText.connectFailed(cause.connectFailureText(app))
        return HostAnswer.Failure(line, network?.code)
    }

    fun revalidate() = access.check(binding)

    private fun host(jump: Boolean) = if (jump) requireNotNull(route.jump) else route.host

    /** [dismissed] tells the kernel which request's approval prompt the user dismissed. */
    fun answer(job: HostWork, waiter: TailscaleSshAuth.Owner, resource: ULong, offer: (DialTicket) -> Unit,
               relays: RelayBook, dismissed: () -> Unit = {}): HostAnswer {
        val release = owner.onCancel(waiter::cancel)
        fun live() = !waiter.isCancelled && SystemClock.elapsedRealtime().toULong() < job.deadlineMs
        try {
            check(live())
            val request = job.request
            // On a Telnet route the jump host is the only secure shell hop.
            if (route.host.isTelnet) check(when (request) {
                is HostRequest.Verify -> request.jump
                is HostRequest.Authenticate -> request.jump
                else -> true
            })
            return when (request) {
                HostRequest.Prepare -> if (route.host.isTelnet) {
                    val jump = route.jump
                    check(jump == null || validTailscaleSshRoute(jump, null, route.network))
                    val commands = access.commands(binding)
                    HostAnswer.Commands(null, commands.login, jump != null && app.knownHosts.awaitsTrust(jump, route.network))
                } else {
                    check(validTailscaleSshRoute(route.host, route.jump, route.network))
                    val commands = access.commands(binding)
                    val trust = app.knownHosts.awaitsTrust(route.host, route.network.takeIf { route.jump == null }) ||
                        route.jump?.let { app.knownHosts.awaitsTrust(it, route.network) } == true
                    HostAnswer.Commands(commands.startup, commands.login, trust)
                }
                is HostRequest.Route -> {
                    approval?.close()
                    approval = null
                    access.check(binding)
                    HostAnswer.Route(EffectiveTarget(route.host.routeSpec(), route.jump?.routeSpec(), route.network?.routeSpec()),
                        binding.networkEpoch.toULong())
                }
                is HostRequest.Gateway -> {
                    access.check(binding)
                    check(live())
                    val opened = app.networks.openDial(requireNotNull(route.network))
                    offer(opened)
                    ticket = opened
                    HostAnswer.Ticket(resource, opened.host, opened.port.toUShort(), opened.username, opened.password)
                }
                HostRequest.Diagnostic -> {
                    val reason = app.networks.dialError(requireNotNull(ticket), requireNotNull(route.network))
                    if (reason == null) HostAnswer.Diagnostic(null) else failed(reason)
                }
                is HostRequest.Verify -> {
                    ticket = null
                    val h = host(request.jump)
                    var notice: String? = null
                    val network = route.network.takeIf { request.jump || route.jump == null }
                    val verifier = MokeHostKeyVerifier(app.knownHosts, app, { notice = it }, network?.id) { commit ->
                        access.commitUnderRoute(binding) {
                            if (live()) commit() else KnownHosts.Commit.Cancelled
                        }
                    }
                    val key = SshHostKeyInfo(request.algorithm, request.fingerprint, request.legacy)
                    val verdict = verifier.verifyFingerprint(h.host, h.port, key, waiter, ::live)
                    if (verdict != SshHostKeyVerdict.TRUST) {
                        failure = SshIdentityException(notice.orEmpty())
                        notice = notice?.let { TerminalSession.statusText.connectFailed(it) }
                    }
                    HostAnswer.Verified(verdict == SshHostKeyVerdict.TRUST, verdict == SshHostKeyVerdict.CHANGED, notice)
                }
                is HostRequest.Authenticate -> access.authenticate(binding, request.jump) { material ->
                    check(live())
                    when (material) {
                        is AuthenticationMaterial.Key -> HostAnswer.Key(material.pem, material.passphrase)
                        is AuthenticationMaterial.Password -> HostAnswer.Password(material.value)
                        AuthenticationMaterial.None -> {
                            val pending = TailscaleSshAuth.approval(host(request.jump).displayName) {
                                cancelApproval()
                                dismissed()
                            }
                            approval = pending
                            if (!live()) pending.close()
                            HostAnswer.Approval
                        }
                    }
                }
                is HostRequest.Banner -> {
                    approval?.banner(request.text)
                    HostAnswer.Done
                }
                HostRequest.Authenticated -> {
                    approval?.close()
                    approval = null
                    HostAnswer.Done
                }
                HostRequest.Resolve, is HostRequest.RelayOpen, is HostRequest.RelayStart -> answerMosh(request, resource, relays)
            }
        } finally { release() }
    }
}

/** Platform answers for a datagram link through a network. */
private fun HostAttempt.answerMosh(request: HostRequest, resource: ULong, relays: RelayBook): HostAnswer {
    val network = requireNotNull(binding.route.network)
    return when (request) {
        HostRequest.Resolve -> {
            revalidate()
            check(network.kind == NetworkKind.TAILSCALE)
            val target = binding.route.host
            HostAnswer.Resolved(app.networks.resolveTarget(network, target.host, target.port))
        }
        is HostRequest.RelayOpen -> {
            revalidate()
            val relay = app.networks.openRelay(network, request.target)
            relays.keep(relay)
            HostAnswer.Relay(resource, relay.localPort.toUShort())
        }
        is HostRequest.RelayStart -> {
            val relay = checkNotNull(relays.find(request.resource))
            app.networks.startRelay(relay, network, request.port.toInt(), request.key)
            HostAnswer.Done
        }
        else -> HostAnswer.Failed
    }
}
