package com.briqt.moke.data

import com.briqt.moke.core.uniffi.tmuxTargetStamp

object TmuxTargetStamp {
    fun of(host: HostSummary, jump: HostSummary?, network: NetworkSummary?): String =
        tmuxTargetStamp(host.routeSpec(), jump?.routeSpec(), network?.routeSpec())
}
