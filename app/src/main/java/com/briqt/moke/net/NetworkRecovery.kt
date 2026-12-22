package com.briqt.moke.net

import com.briqt.moke.core.uniffi.networkFailureRecovery
import com.briqt.moke.data.NetworkSummary
import com.briqt.moke.data.Route
import com.briqt.moke.data.RouteUnavailable
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.Collections
import java.util.IdentityHashMap

/** Recovery is data, never inferred from translated error text. The host comes from the current UI unless [targetHostId] overrides it (e.g. jump-host key missing). */
enum class RecoveryKind { LOGIN_NETWORK, VIEW_NETWORK, EDIT_NETWORK, EDIT_HOST, RETRY, USE_SSH }
data class NetworkRecovery(
    val kind: RecoveryKind,
    val network: NetworkSummary? = null,
    val targetHostId: String? = null,
)

/** Which recovery a failure offers is the kernel's to say. */
val NetworkException.recovery: NetworkRecovery?
    get() = networkFailureRecovery(code)?.let { recovery ->
        val kind = RecoveryKind.valueOf(recovery.name)
        NetworkRecovery(kind, network.takeIf { kind != RecoveryKind.EDIT_HOST })
    }

/** Identity-based traversal also tolerates malformed/custom Throwable cause cycles. */
internal fun Throwable.causeChain(): Sequence<Throwable> = sequence {
    val seen = Collections.newSetFromMap(IdentityHashMap<Throwable, Boolean>())
    var next: Throwable? = this@causeChain
    while (next != null && seen.add(next)) {
        yield(next)
        next = next.cause
    }
}

fun Throwable.networkException(): NetworkException? = causeChain().filterIsInstance<NetworkException>().firstOrNull()

internal fun Throwable.routeUnavailable() = causeChain().filterIsInstance<RouteUnavailable>().firstOrNull()

fun Throwable.networkRecovery(): NetworkRecovery? {
    routeUnavailable()?.let { return it.refusal?.recovery ?: NetworkRecovery(RecoveryKind.EDIT_HOST, targetHostId = it.hostId) }
    networkException()?.let { return it.recovery }
    return if (causeChain().any {
        it is SocketTimeoutException || it is ConnectException || it is NoRouteToHostException ||
            it is UnknownHostException || it is SocketException
    }) NetworkRecovery(RecoveryKind.RETRY) else null
}

val Route.recovery: NetworkRecovery?
    get() = when (this) {
        is Route.InvalidNetwork -> NetworkRecovery(RecoveryKind.EDIT_NETWORK, network)
        is Route.Ok -> null
        is Route.Missing -> NetworkRecovery(RecoveryKind.EDIT_HOST, targetHostId = targetHostId)
        Route.Loading, is Route.Unreadable -> NetworkRecovery(RecoveryKind.RETRY)
    }
