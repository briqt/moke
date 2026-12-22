package com.briqt.moke.ui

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
    private val connector = HostConnector(scope, { _, again -> asked += again; answer.await() }) { connected += it }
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
}
