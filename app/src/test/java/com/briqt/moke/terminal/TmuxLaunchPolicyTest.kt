package com.briqt.moke.terminal

import com.briqt.moke.data.summary
import com.briqt.moke.data.Host
import com.briqt.moke.data.MissingKind
import com.briqt.moke.data.NetworkEntry
import com.briqt.moke.data.NetworkKind
import com.briqt.moke.data.Route
import com.briqt.moke.data.SessionPersistence
import com.briqt.moke.data.TmuxTargetStamp
import com.briqt.moke.data.UnreadableKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

// type: pure tmux launch route and memory regression tests
class TmuxLaunchPolicyTest {
    private val network = NetworkEntry(id = "network", name = "Network", kind = NetworkKind.TAILSCALE, revision = 7,
        controlUrl = "https://control.example")
    private val host = Host(id = "host", host = "target.example", username = "test-user", networkId = network.id,
        persistence = SessionPersistence.TMUX, tmuxSessionName = "chosen session")
    private val route = Route.Ok(host.summary(), null, network.summary())
    private val stamp = TmuxTargetStamp.of(host.summary(), null, network.summary())
    private val scope = TmuxScope(stamp, "connection", 3)
    private val remembered = route.copy(host = host.copy(tmuxTargetStamp = stamp).summary())

    @Test fun `ssh fallback is kept only on the same route`() {
        assertTrue(TmuxLaunchPolicy.keepsSshFallback(true, scope, route, 3))
        assertFalse(TmuxLaunchPolicy.keepsSshFallback(false, scope, route, 3))
        assertFalse(TmuxLaunchPolicy.keepsSshFallback(true, scope, route.copy(host = host.copy(host = "other-target.example").summary()), 3))
        assertFalse(TmuxLaunchPolicy.keepsSshFallback(true, scope, route.copy(host = host.copy(port = 2222).summary()), 3))
        assertFalse(TmuxLaunchPolicy.keepsSshFallback(true, scope, route.copy(network = network.copy(revision = 8).summary()), 3))
        assertFalse(TmuxLaunchPolicy.keepsSshFallback(true, scope, route, 4))
        assertFalse(TmuxLaunchPolicy.keepsSshFallback(true, scope, Route.Loading, 3))
    }

    @Test fun `matching route accepts the current network epoch`() {
        assertTrue(TmuxLaunchPolicy.matches(scope, route, 3))
    }

    @Test fun `different local connection ids do not change the same route`() {
        assertTrue(TmuxLaunchPolicy.matches(scope.copy(connectionId = "other-connection"), route, 3))
    }

    @Test fun `old network epoch is not a matching scope`() {
        assertFalse(TmuxLaunchPolicy.matches(scope, route, 4))
    }

    @Test fun `different target stamp is not a matching scope`() {
        assertFalse(TmuxLaunchPolicy.matches(scope.copy(targetStamp = "other-stamp"), route, 3))
    }

    @Test fun `a changed target address is not a matching route`() {
        assertFalse(TmuxLaunchPolicy.matches(scope, route.copy(host = host.copy(host = "other-target.example").summary()), 3))
    }

    @Test fun `a new tailnet identity is not a matching route`() {
        assertFalse(TmuxLaunchPolicy.matches(scope, route.copy(network = network.copy(revision = 8).summary()), 3))
    }

    @Test fun `jump first hop overrides inactive target network metadata`() {
        val jump = Host(id = "jump", host = "jump.example", username = "jump-user", networkId = network.id)
        val jumped = route.copy(host = host.copy(jumpHostId = jump.id).summary(), jump = jump.summary())
        val jumpedScope = scope.copy(targetStamp = TmuxTargetStamp.of(jumped.host, jump.summary(), network.summary()))
        assertTrue(TmuxLaunchPolicy.matches(jumpedScope, jumped.copy(host = jumped.host.copy(networkId = "hidden-network")), 3))
        assertFalse(TmuxLaunchPolicy.matches(jumpedScope, jumped.copy(jump = jump.copy(host = "other-jump.example").summary()), 3))
    }

    @Test fun `host open always selects even with a matching saved session`() {
        assertTrue(TmuxLaunchPolicy.requestsPicker(remembered))
    }

    @Test fun `legacy missing mismatched and blank memories still select`() {
        listOf(route,
            remembered.copy(host = remembered.host.copy(tmuxTargetStamp = "other-stamp")),
            remembered.copy(host = remembered.host.copy(tmuxSessionName = "   ")),
            remembered.copy(host = remembered.host.copy(tmuxSessionName = "", tmuxTargetStamp = "")),
        ).forEach { assertTrue(TmuxLaunchPolicy.requestsPicker(it)) }
    }

    @Test fun `plain persistence does not select even with an old saved pair`() {
        assertFalse(TmuxLaunchPolicy.requestsPicker(remembered.copy(host = remembered.host.copy(persistence = SessionPersistence.NONE))))
    }

    @Test fun `target and network changes require a fresh host choice`() {
        assertTrue(TmuxLaunchPolicy.requestsPicker(remembered.copy(host = remembered.host.copy(username = "other-user"))))
        assertTrue(TmuxLaunchPolicy.requestsPicker(remembered.copy(network = network.copy(revision = 8).summary())))
    }

    @Test fun `host picker policy does not erase the saved preference`() {
        assertTrue(TmuxLaunchPolicy.requestsPicker(remembered))
        assertEquals("chosen session", remembered.host.tmuxSessionName)
        assertEquals(stamp, remembered.host.tmuxTargetStamp)
    }

    @Test fun `only a confirmed shell offers a plain shell choice`() {
        val server = TmuxServerId(90, 100, "/tmp/test/socket")
        val owner = TmuxOwnerProof("a".repeat(32), 70, 1000, 150, "/dev/pts/2")
        val row = TmuxSession("\$0", "chosen", 1, 1, 1000)
        val binding = TmuxBinding(scope, owner, TmuxClientId(80, 900, owner.tty), row.ref(server))
        val attached = TmuxUiState(presence = TmuxPresence.Attached(binding))
        assertFalse(TmuxLaunchPolicy.offersPlainShell(attached))
        assertFalse(TmuxLaunchPolicy.offersPlainShell(attached.copy(presence = TmuxPresence.Unknown())))
        assertTrue(TmuxLaunchPolicy.offersPlainShell(attached.copy(presence = TmuxPresence.Shell(owner))))
    }

    @Test fun `unresolved unreadable and loading routes cannot match or start a picker`() {
        val routes: List<Route> = MissingKind.entries.map { Route.Missing(it) } +
            UnreadableKind.entries.map { Route.Unreadable(it) } + Route.Loading
        routes.forEach {
            assertFalse(it.toString(), TmuxLaunchPolicy.matches(scope, it, 3))
            assertFalse(it.toString(), TmuxLaunchPolicy.requestsPicker(it))
        }
    }
}
