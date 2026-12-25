package com.briqt.moke.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import com.briqt.moke.data.Host
import com.briqt.moke.data.HostSummary
import com.briqt.moke.data.summary
import com.briqt.moke.net.NetworkRecovery
import com.briqt.moke.net.RecoveryKind
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class HostConnectorTest {
    private val scope = CoroutineScope(Job() + Dispatchers.Unconfined)
    private val asked = mutableListOf<Boolean>()
    private var answer = CompletableDeferred<MokeViewModel.Preflight>()
    private val connected = mutableListOf<HostSummary>()
    private val connector = HostConnector(scope, { _, again -> asked += again; answer.await() }, { place }) { connected += it }
    private var place by mutableStateOf("hosts")
    private val a = Host(id = "a").summary()
    private val b = Host(id = "b").summary()

    @After fun finish() = scope.cancel()

    @Test fun retryChecksAgainAndThenConnects() {
        connector.open(a)
        val retry = NetworkRecovery(RecoveryKind.RETRY)
        answer.complete(MokeViewModel.Preflight.Refused("checking", retry))
        assertEquals(a, connector.prompt?.first)
        answer = CompletableDeferred()
        connector.recover(a, retry) { _, _ -> error("a retry is not the page's to do") }
        assertNull(connector.prompt)
        assertEquals(emptyList<HostSummary>(), connected)
        answer.complete(MokeViewModel.Preflight.Ok)
        assertEquals(listOf(a), connected)
        assertEquals(listOf(false, true), asked)

        var handed: NetworkRecovery? = null
        val login = NetworkRecovery(RecoveryKind.LOGIN_NETWORK)
        connector.recover(a, login) { _, recovery -> handed = recovery }
        assertEquals(login, handed)
        assertEquals(listOf(a), connected)
    }

    @Test fun aCancelledCheckNeitherConnectsNorAsks() {
        for (late in listOf(MokeViewModel.Preflight.Ok, MokeViewModel.Preflight.Refused("checking"))) {
            answer = CompletableDeferred()
            connector.open(a)
            connector.cancel()
            answer.complete(late)
            assertEquals(emptyList<HostSummary>(), connected)
            assertNull(connector.prompt)
        }
        answer = CompletableDeferred(MokeViewModel.Preflight.Refused("missing"))
        connector.open(a)
        assertEquals(a, connector.prompt?.first)
        connector.cancel()
        assertNull(connector.prompt)
    }

    @Test fun onlyTheLastTapConnectsAndNoneAfterThePageIsGone() {
        connector.open(a)
        connector.open(a)
        connector.open(b)
        answer.complete(MokeViewModel.Preflight.Ok)
        assertEquals(listOf(b), connected)
        answer = CompletableDeferred()
        connector.open(a)
        scope.cancel()
        answer.complete(MokeViewModel.Preflight.Ok)
        assertEquals(listOf(b), connected)
    }

    @Test fun aCheckEndsWithThePageItWasAskedOn() {
        for (late in listOf(MokeViewModel.Preflight.Ok, MokeViewModel.Preflight.Refused("checking"))) {
            // It settles before anybody has heard of the other page, or after.
            for (heard in listOf(false, true)) {
                place = "hosts"
                answer = CompletableDeferred()
                connector.open(a)
                place = "sessions"
                if (heard) Snapshot.sendApplyNotifications()
                answer.complete(late)
                place = "hosts"
                assertEquals(emptyList<HostSummary>(), connected)
                assertNull(connector.prompt)
            }
        }
        // What was asked already goes with the page as well, and does not come back with it.
        answer = CompletableDeferred(MokeViewModel.Preflight.Refused("missing"))
        connector.open(a)
        assertEquals(a, connector.prompt?.first)
        place = "sessions"
        Snapshot.sendApplyNotifications()
        place = "hosts"
        assertNull(connector.prompt)
    }
}
