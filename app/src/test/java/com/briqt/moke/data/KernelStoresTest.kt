package com.briqt.moke.data

import com.briqt.moke.data.StoreResult.Saved
import androidx.test.core.app.ApplicationProvider
import com.briqt.moke.MokeApplication
import com.briqt.moke.core.uniffi.Block
import com.briqt.moke.core.uniffi.StoreCall
import com.briqt.moke.core.uniffi.StoreReply
import com.briqt.moke.data.kernel.LegacyBlobs
import com.briqt.moke.localized
import com.briqt.moke.terminal.KernelHost
import com.briqt.moke.terminal.TmuxScope
import com.briqt.moke.terminal.TmuxUiFixture
import com.briqt.moke.terminal.ui
import com.briqt.moke.ui.finishTerminalApplication
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = MokeApplication::class)
class KernelStoresTest : PreferencesStoreFixture() {
    @org.junit.Before fun isolateStorage() = finishTerminalApplication()

    private val app get() = ApplicationProvider.getApplicationContext<MokeApplication>()
    private val host = Host(id = "source", host = "test", persistence = SessionPersistence.TMUX)
    private val stamp get() = TmuxTargetStamp.of(host.summary(), null, null)

    private suspend fun withHost(
        failure: StoreFailure? = null,
        writing: suspend () -> Unit = {},
        test: suspend (TmuxUiFixture, HostStore, suspend () -> String) -> Unit,
    ) {
        val bridge = app.kernelHost
        val files = listOf(Block.HOSTS, Block.NETWORKS, Block.KEYS).associateWith {
            preferences(it.name.lowercase() + "_json", "[]")
        }
        var editing = false
        val seal: (String) -> String = {
            check(!editing || failure != StoreFailure.ENCRYPTION)
            "encoded:$it"
        }
        val open: (String) -> String = {
            check(!editing || failure != StoreFailure.UNREADABLE)
            it.removePrefix("encoded:")
        }
        val adapter = LegacyBlobs(files, app.knownHosts, seal, open)
        val hosts = HostStore(files.getValue(Block.HOSTS), open)
        bridge.storeRequests = object : KernelHost.StoreRequests {
            override suspend fun answer(request: StoreCall, authorize: () -> Boolean): StoreReply {
                if (editing && request is StoreCall.Write && request.name == Block.HOSTS) writing()
                return adapter.answer(request, authorize)
            }
        }
        try {
            assertTrue(app.kernelStores.putHost(host, false) is Saved)
            TmuxUiFixture(TmuxScope(stamp, "session"), host.id, bridge).use { terminal ->
                terminal.refresh()
                editing = true
                test(terminal, hosts) { raw(files.getValue(Block.HOSTS), "hosts_json") }
            }
        } finally {
            try {
                finishTerminalApplication(timeoutMs = 5_000L)
            } finally {
                bridge.storeRequests = null
            }
        }
    }

    @Test(timeout = 25_000) fun rememberIsDecidedInTheStoreExecutor(): Unit = runBlocking {
        withTimeout(15_000) {
            for (failure in listOf(null, StoreFailure.CONFLICT, StoreFailure.ENCRYPTION, StoreFailure.UNREADABLE)) {
                var writes = 0
                withHost(failure, { writes++ }) { terminal, hosts, snapshot ->
                    val before = snapshot()
                    terminal.remember { evidence ->
                        if (failure == StoreFailure.CONFLICT) terminal.issue()
                        app.kernelStores.remember(evidence, host.summary())
                    }
                    val expected = failure?.takeUnless { it == StoreFailure.CONFLICT }
                    assertEquals(expected?.let { app.localized(storeFailureMessage(it)) }, terminal.state.ui(app).message)
                    if (failure == null) {
                        val saved = hosts.hosts.first().single()
                        assertEquals("first", saved.tmuxSessionName)
                        assertEquals(stamp, saved.tmuxTargetStamp)
                    } else {
                        assertEquals(before, snapshot())
                        if (failure == StoreFailure.CONFLICT) assertEquals(0, writes)
                    }
                }
            }
        }
    }

    @Test(timeout = 20_000) fun concurrentTouchAndRememberBothLand(): Unit = runBlocking {
        withTimeout(12_000) {
            val entered = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            withHost(writing = {
                entered.complete(Unit)
                withTimeout(5_000) { release.await() }
            }) { terminal, hosts, _ ->
                coroutineScope {
                    val memory = async(Dispatchers.Default) {
                        terminal.remember { app.kernelStores.remember(it, host.summary()) }
                    }
                    val touch = try {
                        entered.await()
                        async(start = CoroutineStart.UNDISPATCHED) { app.kernelStores.touchHost(host.id, 42) }
                    } finally {
                        release.complete(Unit)
                    }
                    memory.await()
                    assertTrue(touch.await())
                    val saved = hosts.hosts.first().single()
                    assertEquals("first", saved.tmuxSessionName)
                    assertEquals(42L, saved.lastConnectedAt)
                }
            }
        }
    }
}
