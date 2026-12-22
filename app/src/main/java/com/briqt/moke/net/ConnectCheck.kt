package com.briqt.moke.net

import com.briqt.moke.MokeApplication
import com.briqt.moke.core.uniffi.PreflightAnswer
import com.briqt.moke.core.uniffi.RouteDecision
import com.briqt.moke.data.MissingKind
import com.briqt.moke.data.NetworkSummary
import com.briqt.moke.data.Route
import com.briqt.moke.data.RouteUnavailable
import com.briqt.moke.data.UnreadableKind
import java.io.IOException
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull

/** What is known about connecting to a host before anything is dialled. */
internal sealed interface ConnectCheck {
    data object Ok : ConnectCheck
    data class NeedsLogin(val network: NetworkSummary, val expired: Boolean) : ConnectCheck
    data class Refused(val route: Route) : ConnectCheck

    /** Whether the network is logged in could not be read. That is neither yes nor no. */
    data object Checking : ConnectCheck
}

/**
 * The failure dialling would certainly end with, in the same terms, or null. What cannot be told now is left to the
 * dial: something still loading or unreadable is not a refusal.
 */
internal fun ConnectCheck.failure(hostId: String): IOException? = when (this) {
    ConnectCheck.Ok, ConnectCheck.Checking -> null
    is ConnectCheck.NeedsLogin -> NetworkException(if (expired) "LOGIN_EXPIRED" else "NEEDS_LOGIN", network, "")
    is ConnectCheck.Refused -> when (route) {
        is Route.Ok, Route.Loading, is Route.Unreadable -> null
        is Route.Missing, is Route.InvalidNetwork -> RouteUnavailable(hostId, route)
    }
}

/** Not known yet, though it will be soon: what an application that just started has not read. */
private val ConnectCheck.unsettled: Boolean
    get() = this == ConnectCheck.Checking || this == ConnectCheck.Refused(Route.Loading)

/**
 * [connectCheck], waiting up to [limitMs] for what is still being read. Its last answer may then still be that
 * nobody knows.
 */
internal suspend fun MokeApplication.settledConnectCheck(hostId: String, limitMs: Long): ConnectCheck {
    var answer: ConnectCheck = ConnectCheck.Checking
    withTimeoutOrNull(limitMs) {
        var pause = 50L
        while (true) {
            answer = connectCheck(hostId)
            if (!answer.unsettled) break
            delay(pause)
            pause = (pause * 2).coerceAtMost(400L)
        }
    }
    return answer
}

/** The check every connection to a stored host makes first. The kernel decides; nothing is dialled or started. */
internal suspend fun MokeApplication.connectCheck(hostId: String): ConnectCheck =
    connectCheck(hostId, sessions.storedRouteOf(hostId).route)

/** [route] is how the host was just read. Without a network there is nothing more to ask. */
internal suspend fun MokeApplication.connectCheck(hostId: String, route: Route): ConnectCheck {
    if (route !is Route.Ok) return ConnectCheck.Refused(route)
    val network = route.network ?: return ConnectCheck.Ok
    val kernel = kernelHost.networkBindings.value?.kernel ?: return ConnectCheck.Refused(Route.Loading)
    val check = kernel.networkPreflight(hostId)
    return when (val answer = check.answer) {
        PreflightAnswer.Ok -> ConnectCheck.Ok
        PreflightAnswer.Checking -> ConnectCheck.Checking
        PreflightAnswer.Refused -> ConnectCheck.Refused(check.decision.refusal(network))
        // The host may have moved to another network since it was read; the login is not that one's.
        is PreflightAnswer.NeedsLogin -> if (check.decision.network != network.id) ConnectCheck.Checking
            else ConnectCheck.NeedsLogin(network, answer.expired)
    }
}

private val RouteDecision.network get() = (this as? RouteDecision.Ready)?.target?.network?.id

private fun RouteDecision.refusal(network: NetworkSummary): Route = when (this) {
    is RouteDecision.Missing -> Route.Missing(MissingKind.valueOf(kind.name), targetHostId)
    is RouteDecision.Unreadable -> Route.Unreadable(UnreadableKind.valueOf(catalog.name))
    is RouteDecision.InvalidNetwork -> if (id == network.id) Route.InvalidNetwork(network) else Route.Loading
    RouteDecision.Loading, is RouteDecision.Ready -> Route.Loading
}
