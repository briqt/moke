package com.briqt.moke.ui

import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.briqt.moke.data.HostSummary
import com.briqt.moke.net.NetworkRecovery
import com.briqt.moke.net.RecoveryKind
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/**
 * 从点主机到打开会话：先检查，能连就连，不能连才提示。检查可能要等一会儿，所以只有最后一次点的算数，
 * 离开主机列表（[cancel] 或 [scope] 结束）就不再连接，也不再提示。
 */
@Stable
internal class HostConnector(
    private val scope: CoroutineScope,
    /** 第二个参数为 true：是「重试」，先重新读取。 */
    private val preflight: suspend (HostSummary, Boolean) -> MokeViewModel.Preflight,
    private val connect: (HostSummary) -> Unit,
) {
    var prompt by mutableStateOf<Pair<HostSummary, MokeViewModel.Preflight>?>(null)
        private set
    private var job: Job? = null

    fun open(host: HostSummary, again: Boolean = false) {
        cancel()
        job = scope.launch {
            when (val answer = preflight(host, again)) {
                MokeViewModel.Preflight.Ok -> connect(host)
                else -> prompt = host to answer
            }
        }
    }

    /** 作废等待中的检查，收起提示。 */
    fun cancel() {
        job?.cancel()
        prompt = null
    }

    /** 「重试」就是重新检查并连接；其余恢复动作由页面处理。 */
    fun recover(host: HostSummary, recovery: NetworkRecovery, other: (HostSummary, NetworkRecovery) -> Unit) {
        prompt = null
        if (recovery.kind == RecoveryKind.RETRY) open(host, again = true) else other(host, recovery)
    }
}
