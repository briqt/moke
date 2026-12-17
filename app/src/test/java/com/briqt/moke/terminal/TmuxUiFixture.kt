package com.briqt.moke.terminal

import com.briqt.moke.core.uniffi.TmuxAction
import com.briqt.moke.core.uniffi.TmuxEffect
import com.briqt.moke.core.uniffi.TmuxHub
import com.briqt.moke.core.uniffi.TmuxInput
import com.briqt.moke.core.uniffi.TmuxReady
import com.briqt.moke.core.uniffi.TmuxRegistration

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

/** Drive a single connection without a transport or a timer. */
internal class TmuxUiFixture(scope: TmuxScope) : AutoCloseable {
    private val hub = TmuxHub()
    private val key = scope.core()
    val state get() = requireNotNull(hub.snapshot(key)).view

    init {
        val ready = TmuxReady("a".repeat(32), true, null)
        check(hub.dispatch(TmuxInput.Register(TmuxRegistration(key, "host", null, TmuxIntent.None.core(),
            ready, 0uL, false, false, false))).accepted)
    }

    suspend fun refresh(reply: suspend (String) -> String? = { attachedFrame(it) }) {
        val effects = hub.dispatch(TmuxInput.Request(key, TmuxAction.Refresh)).effects
        val read = effects.filterIsInstance<TmuxEffect.Observe>().singleOrNull() ?: return
        check(hub.dispatch(TmuxInput.Claim(read.step, null)).accepted)
        val output = reply(read.plan.requestId)
        val completion = requireNotNull(hub.decoder(read.step)).use { it.prepare(output) }
        completion.use { check(hub.apply(it).accepted) }
    }

    fun route(matches: Boolean) {
        hub.dispatch(TmuxInput.RouteChanged(key, key.targetStamp.takeIf { matches }, key.networkEpoch))
    }

    fun end() { hub.dispatch(TmuxInput.Eof(key)) }
    override fun close() = hub.close()
}
