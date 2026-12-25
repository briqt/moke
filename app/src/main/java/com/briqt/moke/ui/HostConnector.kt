package com.briqt.moke.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.res.stringResource
import com.briqt.moke.R
import com.briqt.moke.data.HostSummary
import com.briqt.moke.net.NetworkRecovery
import com.briqt.moke.net.RecoveryKind
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

/**
 * 从点主机（或在表单里「保存并连接」）到打开会话：先检查，能连就连，不能连才提示。检查可能要等一会儿，所以只有最后一次点的算数，
 * 用户离开了当时所在的 [place]（或 [scope] 结束）就不再连接，也不再提示。
 */
@Stable
internal class HostConnector(
    private val scope: CoroutineScope,
    /** 第二个参数为 true：是「重试」，先重新读取。 */
    private val preflight: suspend (HostSummary, Boolean) -> MokeViewModel.Preflight,
    private val place: () -> Any?,
    private val connect: (HostSummary) -> Unit,
) {
    var prompt by mutableStateOf<Pair<HostSummary, MokeViewModel.Preflight>?>(null)
        private set
    private var job: Job? = null
    /** 正在检查的这台是在哪里点的。 */
    private var from: Any? = null

    fun open(host: HostSummary, again: Boolean = false) {
        cancel()
        from = place()
        job = scope.launch {
            val left = launch {
                snapshotFlow(place).first { it != from }
                cancel()
            }
            val answer = preflight(host, again)
            when {
                place() != from -> cancel()
                answer == MokeViewModel.Preflight.Ok -> { left.cancel(); connect(host) }
                else -> prompt = host to answer
            }
        }
    }

    /** [step] 换了页面，但不是用户离开：正在检查的这台照常继续。 */
    fun keep(step: () -> Unit) {
        val here = place() == from
        step()
        if (here) from = place()
    }

    /** 作废等待中的检查，收起提示。 */
    fun cancel() {
        job?.cancel()
        prompt = null
    }

    /** 「重试」就是重新检查并连接；其余恢复动作由页面处理。 */
    fun recover(host: HostSummary, recovery: NetworkRecovery, other: (HostSummary, NetworkRecovery) -> Unit) {
        cancel()
        if (recovery.kind == RecoveryKind.RETRY) open(host, again = true) else other(host, recovery)
    }
}

/** Why a host is not connected to, and what can be done about it. */
@Composable
internal fun ConnectPrompt(connector: HostConnector, onRecover: (HostSummary, NetworkRecovery) -> Unit) {
    connector.prompt?.let { (host, p) ->
        when (p) {
            is MokeViewModel.Preflight.NeedsLogin -> ConfirmDialog(
                title = stringResource(if (p.expired) R.string.preflight_expired_title else R.string.preflight_login_title, p.network.name),
                message = stringResource(if (p.expired) R.string.preflight_expired_message else R.string.preflight_login_message, p.network.name),
                confirmLabel = stringResource(R.string.action_login),
                onConfirm = { connector.recover(host, NetworkRecovery(RecoveryKind.LOGIN_NETWORK, p.network), onRecover) },
                onDismiss = connector::cancel,
            )
            is MokeViewModel.Preflight.Refused -> ConfirmDialog(
                title = stringResource(R.string.preflight_refused_title),
                message = p.reason,
                confirmLabel = stringResource(p.recovery?.let { recoveryActionLabel(it, host.id) } ?: R.string.action_ok),
                onConfirm = { p.recovery?.let { connector.recover(host, it, onRecover) } ?: connector.cancel() },
                onDismiss = connector::cancel,
            )
            MokeViewModel.Preflight.Ok -> Unit
        }
    }
}
