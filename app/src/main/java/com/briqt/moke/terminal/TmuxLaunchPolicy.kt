package com.briqt.moke.terminal

import com.briqt.moke.data.Route
import com.briqt.moke.data.SessionPersistence
import com.briqt.moke.data.TmuxTargetStamp

// type: pure tmux launch and reuse identity policy
object TmuxLaunchPolicy {
    fun matches(scope: TmuxScope, route: Route, networkEpoch: Long): Boolean =
        route is Route.Ok && scope.networkEpoch == networkEpoch &&
            scope.targetStamp == TmuxTargetStamp.of(route.host, route.jump, route.network)

    /** A one-time SSH fallback stays with the route it was chosen on; any other route uses the host setting. */
    fun keepsSshFallback(sshInsteadOfMosh: Boolean, scope: TmuxScope, route: Route, networkEpoch: Long): Boolean =
        sshInsteadOfMosh && matches(scope, route, networkEpoch)

    fun requestsPicker(route: Route): Boolean =
        route is Route.Ok && route.host.persistence == SessionPersistence.TMUX

    fun presentsPicker(state: TmuxUiState, explicitHostChoice: Boolean): Boolean =
        !state.targetChanged && state.presence !is TmuxPresence.Ended &&
            (explicitHostChoice || state.currentBinding == null)

    fun offersPlainShell(state: TmuxUiState): Boolean =
        !state.targetChanged && state.presence is TmuxPresence.Shell

    fun canReuse(
        hostId: String,
        targetStamp: String,
        target: TmuxSessionRef,
        candidateHostId: String,
        alive: Boolean,
        state: TmuxUiState,
    ): Boolean {
        if (hostId != candidateHostId || !alive || state.targetChanged) return false
        val binding = state.currentBinding ?: return false
        val snapshot = state.snapshot ?: return false
        if (!snapshot.verified || snapshot.generation <= 0 || binding.scope != snapshot.scope ||
            binding.scope.targetStamp != targetStamp || !binding.server.witnessed || !target.server.witnessed ||
            !binding.session.sameInstance(target)) return false
        val observation = snapshot.observation
        // A verified flag alone must not bless a binding left over from another peer/client observation.
        return TmuxCoordinatorRules.confirmed(observation, binding)
    }
}
