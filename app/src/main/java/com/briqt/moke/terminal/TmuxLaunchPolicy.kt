package com.briqt.moke.terminal

import com.briqt.moke.data.Route
import com.briqt.moke.data.SessionPersistence
import com.briqt.moke.data.TmuxTargetStamp

object TmuxLaunchPolicy {
    fun matches(scope: TmuxScope, route: Route, networkEpoch: Long): Boolean =
        route is Route.Ok && scope.networkEpoch == networkEpoch &&
            scope.targetStamp == TmuxTargetStamp.of(route.host, route.jump, route.network)

    /** A one-time SSH fallback stays with the route it was chosen on; any other route uses the host setting. */
    fun keepsSshFallback(sshInsteadOfMosh: Boolean, scope: TmuxScope, route: Route, networkEpoch: Long): Boolean =
        sshInsteadOfMosh && matches(scope, route, networkEpoch)

    fun requestsPicker(route: Route): Boolean =
        route is Route.Ok && route.host.persistence == SessionPersistence.TMUX

    fun offersPlainShell(state: TmuxUiState): Boolean =
        !state.targetChanged && state.presence is TmuxPresence.Shell
}
