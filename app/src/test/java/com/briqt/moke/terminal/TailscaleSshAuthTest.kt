package com.briqt.moke.terminal

import com.briqt.moke.data.AuthType
import com.briqt.moke.data.Host
import com.briqt.moke.data.NetworkEntry
import com.briqt.moke.data.NetworkKind
import com.briqt.moke.data.summary
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.*
import org.junit.Test

class TailscaleSshAuthTest {
    @Test fun pushedBannersAreScopedToOneApprovalAndNeverLeakTheUrlIntoFailures() {
        val requests = TailscaleSshAuthRequests()
        val cancellations = AtomicInteger()
        val approval = requests.approval("host") { cancellations.incrementAndGet() }
        approval.use {
            it.banner("Approve https://login.example/check?token=secret")
            val request = requests.pending.value.single()
            assertEquals("Approve", it.detail)
            assertEquals("https://login.example/check?token=secret", request.url)
            repeat(2) { requests.cancel(request.id) }
            it.banner("late")
            assertTrue(requests.pending.value.isEmpty())
            assertEquals(1, cancellations.get())
        }
        approval.banner("late")
        assertTrue(requests.pending.value.isEmpty())
    }

    @Test fun bannersUpdateOneRequestAndRetireWithoutLeakingTheApprovalLink() {
        val requests = TailscaleSshAuthRequests()
        val approval = requests.approval("\u001b[31muser@host\u0000\u202e") { error("unexpected cancellation") }
        approval.use {
            assertTrue(requests.pending.value.isEmpty())
            it.banner("Check https://login.example/check?token=secret")
            val first = requests.pending.value.single()
            assertEquals("user@host", first.target)
            assertEquals("Check", it.detail)
            it.banner("Denied by policy")
            val current = requests.pending.value.single()
            assertEquals(first.id, current.id)
            assertEquals("Denied by policy", current.message)
            assertNull(current.url)
            it.banner("")
            assertTrue(requests.pending.value.isEmpty())
            it.banner("Retry")
            assertEquals(first.id, requests.pending.value.single().id)
        }
        assertTrue(requests.pending.value.isEmpty())
        assertEquals("", approval.detail)
        approval.banner("late")
        assertTrue(requests.pending.value.isEmpty())
    }

    @Test fun simultaneousApprovalsAndStaleCancellationStayIsolated() {
        val requests = TailscaleSshAuthRequests()
        val cancelled = mutableListOf<String>()
        val first = requests.approval("host") { cancelled += "first" }
        val second = requests.approval("host") { cancelled += "second" }
        first.banner("a")
        second.banner("b")
        val (old, current) = requests.pending.value
        assertNotEquals(old.id, current.id)
        requests.cancel(old.id)
        assertEquals(listOf(current), requests.pending.value)
        first.close()
        second.close()
        requests.approval("host") { cancelled += "new" }.use {
            it.banner("c")
            requests.cancel(old.id)
            requests.cancel(current.id)
            assertEquals("c", requests.pending.value.single().message)
        }
        assertEquals(listOf("first"), cancelled)
        assertTrue(requests.pending.value.isEmpty())
    }

    @Test fun cancellingRetiresTheRequestBeforeSignallingTheTransport() {
        val requests = TailscaleSshAuthRequests()
        var signals = 0
        val approval = requests.approval("host") {
            assertTrue(requests.pending.value.isEmpty())
            signals++
        }
        approval.banner("Approve")
        val id = requests.pending.value.single().id
        requests.cancel(id)
        approval.close()
        requests.cancel(id)
        assertEquals(1, signals)
    }

    @Test fun ownerCancelsOnlyLiveBindingsAndRejectsLateRegistrations() {
        val owner = TailscaleSshAuth.Owner()
        val other = TailscaleSshAuth.Owner()
        val notified = mutableListOf<String>()
        val release = owner.onCancel { notified += "completed" }
        release()
        owner.onCancel { notified += "bootstrap" }
        owner.onCancel { notified += "control" }
        other.onCancel { notified += "independent" }
        owner.cancel()
        owner.cancel()
        owner.onCancel { notified += "late" }
        assertEquals(listOf("bootstrap", "control", "late"), notified)
        other.cancel()
        assertEquals("independent", notified.last())
    }

    @Test fun `route validation rejects non-tailnet non22 mismatched network and second-hop none auth`() {
        val network = NetworkEntry(id = "tailnet", kind = NetworkKind.TAILSCALE)
        val tssh = Host(authType = AuthType.TAILSCALE_SSH, networkId = network.id)
        val ordinary = Host(authType = AuthType.PASSWORD)
        assertTrue(validTailscaleSshRoute(tssh.summary(), null, network.summary()))
        assertFalse(validTailscaleSshRoute(tssh.summary(), ordinary.summary(), network.summary()))
        assertFalse(validTailscaleSshRoute(tssh.summary(), null, null))
        assertFalse(validTailscaleSshRoute(tssh.summary(), null, network.copy(kind = NetworkKind.PROXY).summary()))
        assertFalse(validTailscaleSshRoute(tssh.copy(port = 2222).summary(), null, network.summary()))
        assertFalse(validTailscaleSshRoute(tssh.summary(), null, network.copy(id = "other-tailnet").summary()))
        assertTrue(validTailscaleSshRoute(ordinary.summary(), tssh.summary(), network.summary()))
        assertFalse(validTailscaleSshRoute(ordinary.summary(), tssh.copy(port = 2222).summary(), network.summary()))
        assertFalse(validTailscaleSshRoute(ordinary.summary(), tssh.copy(jumpHostId = "another-jump").summary(), network.summary()))
        assertFalse(validTailscaleSshRoute(ordinary.summary(), tssh.summary(), network.copy(id = "other-tailnet").summary()))
        assertFalse(validTailscaleSshRoute(ordinary.summary(), tssh.summary(), null))
        // Existing password/key routes retain exactly their old validation semantics.
        assertTrue(validTailscaleSshRoute(ordinary.copy(port = 2222).summary(), ordinary.copy(authType = AuthType.KEY).summary(), null))
    }
}
