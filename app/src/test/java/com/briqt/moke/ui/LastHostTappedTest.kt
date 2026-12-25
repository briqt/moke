package com.briqt.moke.ui

import androidx.test.core.app.ApplicationProvider
import com.briqt.moke.MokeApplication
import com.briqt.moke.data.Host
import com.briqt.moke.data.Route
import com.briqt.moke.net.ConnectCheck
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements

/** What is asked before a host is connected to, first after the tap and then as its session is opened, is answered when the test says so. */
@Implements(className = "com.briqt.moke.net.ConnectCheckKt", isInAndroidSdk = false)
internal class HeldChecks {
    companion object {
        val asked = CopyOnWriteArrayList<String>()
        @Volatile var held = emptyMap<String, CompletableDeferred<Unit>>()

        private suspend fun ask(what: String): ConnectCheck {
            asked += what
            held[what]?.await()
            return ConnectCheck.Ok
        }

        @JvmStatic @Implementation
        suspend fun settledConnectCheck(app: MokeApplication, hostId: String, limitMs: Long): ConnectCheck = ask("tap $hostId")

        @JvmStatic @Implementation
        suspend fun connectCheck(app: MokeApplication, hostId: String, route: Route): ConnectCheck = ask("open $hostId")
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = MokeApplication::class, shadows = [PreviewTestStorage::class, PreviewTestShell::class, HeldChecks::class], qualifiers = "w1280dp-h800dp-land")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class LastHostTappedTest {
    private val app = ApplicationProvider.getApplicationContext<MokeApplication>()

    private suspend fun clear() = app.hostStore.hosts.first().forEach { app.kernelStores.removeHost(it.id) }

    @Before fun open() = runBlocking {
        app.maintenance?.join()
        clear()
        for (id in listOf("first", "second", "third")) app.kernelStores.putHost(Host(id = id, label = id, host = "$id.example", username = "me"), false)
        HeldChecks.asked.clear()
    }

    @After fun finish() {
        HeldChecks.held.values.forEach { it.cancel() }
        HeldChecks.held = emptyMap()
        runBlocking { clear() }
        finishTerminalApplication(timeoutMs = 20_000L)
    }

    /** With the list beside the page, the session of the host tapped before turns up while the next one is still being checked. */
    @Test(timeout = 90_000)
    fun theSessionOfTheHostBeforeDoesNotEndIt() = onApplication {
        fun shown() = vm.navigator.screen.sessionId?.let { id -> app.sessions.get(id)?.host?.id }
        tap("first")
        until("the first session") { shown() == "first" }
        val opening = CompletableDeferred<Unit>()
        val check = CompletableDeferred<Unit>()
        HeldChecks.held = mapOf("open second" to opening, "tap third" to check)
        tap("second")
        until("the second being opened") { "open second" in HeldChecks.asked }
        tap("third")
        until("the check of the third") { "tap third" in HeldChecks.asked }
        opening.complete(Unit)
        until("the second session") { shown() == "second" }
        check.complete(Unit)
        until("the third session") { shown() == "third" }
        assertEquals(listOf("first", "second", "third"), app.sessions.sessions.value.map { it.host.id })
    }
}
