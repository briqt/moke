package com.briqt.moke.ui

import com.briqt.moke.core.uniffi.NetworkLoginReason
import com.briqt.moke.core.uniffi.NetworkLoginState
import com.briqt.moke.core.uniffi.NetworkStatus

/** A login that waits for the browser. The address is asked for when a page opens it; it is no part of this. */
data class LoginPage(val network: String, val attempt: ULong, val autoOpen: ULong)

/** What pages show of the networks. Null states say nothing about any of them: they show as being checked. */
internal fun networkLive(states: Map<String, NetworkStatus>?): MokeViewModel.NetworkLive {
    val known = states.orEmpty()
    return MokeViewModel.NetworkLive(
        loggedIn = known.mapNotNull { (id, s) -> s.loggedIn?.let { id to it } }.toMap(),
        leases = known.mapValues { it.value.leases.toInt() },
        expired = known.filterValues { it.expired }.keys,
        phases = known.mapNotNull { (id, s) -> s.phase?.let { id to TailnetPhase.valueOf(it.name) } }.toMap(),
        nodes = known.mapNotNull { (id, s) -> s.node?.let { id to it } }.toMap(),
    )
}

internal fun loginFlows(
    states: Map<String, NetworkStatus>?,
    describe: (network: String, reason: NetworkLoginReason) -> String,
): Map<String, MokeViewModel.LoginFlow> = states.orEmpty().mapNotNull { (id, status) ->
    val login = status.login ?: return@mapNotNull null
    val state = login.state
    id to MokeViewModel.LoginFlow(
        error = (state as? NetworkLoginState.Failed)?.let { describe(id, it.reason) },
        busy = state == NetworkLoginState.Busy,
        attempt = login.attempt.toLong(),
    )
}.toMap()

internal fun loginPages(states: Map<String, NetworkStatus>?): List<LoginPage> = states.orEmpty().mapNotNull { (id, status) ->
    val login = status.login ?: return@mapNotNull null
    (login.state as? NetworkLoginState.Browser)?.let { LoginPage(id, login.attempt, it.autoOpen) }
}

/** An unsaved network has no state; a saved one the kernel has not shown yet is still being checked. */
internal fun MokeViewModel.NetworkLive.phase(id: String, saved: Boolean = true): TailnetPhase =
    phases[id] ?: if (saved) TailnetPhase.CHECKING else TailnetPhase.NOT_LOGGED_IN
