package com.briqt.moke.terminal

import com.briqt.moke.core.uniffi.*
import com.briqt.moke.kernel.checkSharedKernel
import com.briqt.moke.ui.finishKernelHost
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

internal fun attachedFrame(request: String, panes: Int = 1) = """
    __MOKE_TMUX_V1__|BEGIN|$request
    __MOKE_TMUX_V1__|PEER|12345678-1234-1234-1234-123456789abc
    __MOKE_TMUX_V1__|OWNER|${"a".repeat(32)}|70|1000|150|/dev/pts/2
    __MOKE_TMUX_V1__|DEFAULT_SOCKET|/tmp/tmux-1000/default
    __MOKE_TMUX_V1__|SERVER|90|100|200|7|800|12345678-1234-1234-1234-123456789abc|/tmp/tmux-1000/default
    __MOKE_TMUX_V1__|SESSION|$0|1000|1|1|first
    __MOKE_TMUX_V1__|CLIENT_PANE|80|900|$0|1000|/dev/pts/2|%1|title|/work/pane|0|bash|$panes
    __MOKE_TMUX_V1__|KIND|READY
    __MOKE_TMUX_V1__|END|$request|0
""".trimIndent() + "\n"

/** Keep the fixture synchronous up to the test's explicit reply barrier. */
internal class TmuxUiFixture(scope: TmuxScope, private val host: String? = null,
    private val bridge: KernelHost? = null,
) : AutoCloseable, KernelHost.TmuxDeliveries {
    private val packets = kotlinx.coroutines.channels.Channel<TmuxDelivery>(8)
    override val busy get() = false
    override suspend fun deliver(kernel: Kernel, packet: TmuxDelivery) {
        check(packets.trySend(packet).isSuccess)
    }
    private fun <T> turn(action: suspend () -> T): T = runBlocking { withTimeout(5_000) { action() } }
    private val kernel = turn {
        checkSharedKernel()
        if (bridge == null) applicationKernel() else {
            check(bridge.multiplexer == null)
            bridge.multiplexer = this@TmuxUiFixture
            try {
                bridge.start()
            } catch (failure: Throwable) {
                bridge.multiplexer = null
                throw failure
            }
        }
    }
    init { turn { kernel.tmuxStart() } }
    private val key = scope.core()
    private var serial = 0uL
    lateinit var state: TmuxView
        private set

    fun issue() = turn { checkNotNull(kernel.tmuxFact(TmuxInput.Issue(checkNotNull(host))).ticket) }

    init {
        val ready = TmuxReady("a".repeat(32), true, null)
        val registration = TmuxRegistration(key, host ?: "host", null, TmuxIntent.None.core(),
            ready, if (host == null) 0uL else issue(), host != null, true, false)
        fact(TmuxInput.Register(registration))
    }

    private suspend fun receive(): TmuxTask? {
        if (bridge != null) {
            val packet = packets.receive()
            packet.views.lastOrNull()?.let { state = it }
            return packet.tasks.singleOrNull()
        }
        val batch = kernel.nextControl()
        check(kernel.nextControl() == batch)
        val sequence = (batch.items.single() as Notice.Tmux).sequence
        val delivery = checkNotNull(kernel.tmuxDelivery(sequence))
        delivery.views.lastOrNull()?.let { state = it }
        check(kernel.ack(batch.instance, batch.sequence))
        return delivery.tasks.singleOrNull()
    }

    private fun fact(input: TmuxInput) = turn {
        check(kernel.tmuxFact(input).accepted)
        check(receive() == null)
    }

    private suspend fun request(action: TmuxAction, answer: suspend (TmuxEffect) -> TmuxAnswer) {
        val op = turn { OperationId(kernel.instance(), ++serial) }
        val pending = turn {
            check(kernel.tmuxSubmit(op, key, action) == Admission.ACCEPTED)
            receive()?.let { it to (kernel.tmuxClaim(it.id, null) as TmuxClaim.Claimed).execution }
        }
        if (pending != null) {
            val (task, execution) = pending
            val value = answer(task.effect)
            turn { if (kernel.tmuxAnswer(task.id, execution, value)) check(receive() == null) }
        }
        turn {
            checkNotNull(kernel.tmuxResult(op))
            kernel.tmuxRetire(op, false)
        }
    }

    suspend fun refresh(reply: suspend (String) -> String? = { attachedFrame(it) }) =
        request(TmuxAction.Refresh) { TmuxAnswer.Output(reply((it as TmuxEffect.Observe).plan.requestId)) }

    suspend fun remember(save: suspend (TmuxRemember) -> TmuxRememberFailure?) =
        request(TmuxAction.Track(false)) {
            TmuxAnswer.Stored(save((it as TmuxEffect.RememberPrepare).evidence))
        }

    fun route(matches: Boolean) = fact(TmuxInput.RouteChanged(key, key.targetStamp.takeIf { matches }, key.networkEpoch))
    fun end() = fact(TmuxInput.Eof(key))
    override fun close() {
        if (bridge == null) {
            fact(TmuxInput.Close(key))
            turn { check(kernel.tmuxFinish()) }
            kernel.close()
            return
        }
        var failure: Throwable? = null
        try {
            fact(TmuxInput.Close(key))
            turn { check(kernel.tmuxFinish()) }
            bridge.multiplexer = null
        } catch (error: Throwable) {
            failure = error
        }
        try {
            runBlocking { finishKernelHost(bridge, timeoutMs = 5_000L) }
        } catch (shutdown: Throwable) {
            if (failure != null) failure.addSuppressed(shutdown) else failure = shutdown
        }
        failure?.let { throw it }
    }
}
