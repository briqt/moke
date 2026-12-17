package com.briqt.moke.terminal

import com.briqt.moke.ui.canCreateTmuxFromEndNotice
import com.briqt.moke.data.summary
import com.briqt.moke.data.TmuxTargetStamp
import com.briqt.moke.core.uniffi.TmuxAction
import com.briqt.moke.core.uniffi.TmuxEffect
import com.briqt.moke.core.uniffi.TmuxInput
import com.briqt.moke.core.uniffi.TmuxRegistration
import com.briqt.moke.core.uniffi.TmuxReady
import kotlinx.coroutines.flow.first
import android.app.Application
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.test.core.app.ApplicationProvider
import com.briqt.moke.data.Host
import com.briqt.moke.data.HostStore
import com.briqt.moke.data.KeyStore
import com.briqt.moke.data.NetworkStore
import com.briqt.moke.data.Route
import com.briqt.moke.data.SessionPersistence
import com.briqt.moke.data.SettingsStore
import java.nio.file.Files
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class SessionTmuxTrackerTest {
    private val server = TmuxServerId(31, 42, "/tmp/socket", "boot", 14, 3, 7)

    private fun observed(scope: TmuxScope, created: Long): TmuxUiState {
        val row = TmuxSession("\$1", "work", 1, 1, created)
        val owner = TmuxOwnerProof("a".repeat(32), 2, 1, 3, "/dev/pts/2")
        val binding = TmuxBinding(scope, owner, TmuxClientId(4, 5, owner.tty), row.ref(server))
        val observation = TmuxObservation(TmuxProbeKind.READY, owner, server, listOf(row))
        return TmuxUiState(sessions = listOf(row), snapshot = TmuxSnapshot(scope, 1, observation, verified = true),
            presence = TmuxPresence.Attached(binding))
    }

    @Test
    fun `reattaching to the same witnessed instance does not replay scroll setup`() = runBlocking {
        val scope = TmuxScope("target", "connection")
        val attempts = mutableListOf<TmuxSessionRef>()
        val tracker = SessionTmuxTracker(scope) { _, binding -> attempts += binding.session }
        val first = observed(scope, 100)
        val second = observed(scope, 101)
        val state = MutableStateFlow(first)
        val job = launch(start = CoroutineStart.UNDISPATCHED) { state.collect { tracker.observe(it, true) } }
        try {
            repeat(2) {
                val view = launch(start = CoroutineStart.UNDISPATCHED) { state.collect {} }
                state.value = first.copy(message = "refresh $it")
                yield()
                view.cancelAndJoin()
            }
            state.value = second
            yield()
        } finally {
            job.cancelAndJoin()
        }
        assertEquals(listOf(100L, 101L), attempts.map { it.created })
    }

    @Test
    fun `registered session remembers the witnessed target and observes route edits without a view model`(): Unit = runBlocking {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val dir = Files.createTempDirectory("session-store").toFile()
        val io = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        fun preferences(name: String) = PreferenceDataStoreFactory.create(scope = io) { dir.resolve("$name.preferences_pb") }
        val hosts = HostStore(preferences("hosts"), { it }, { it })
        val settings = SettingsStore(dir, preferences("settings"))
        val networks = NetworkStore(preferences("networks"), { it }, { it })
        val keys = KeyStore(preferences("keys"), { it }, { it })
        val mutex = Mutex()
        val manager = SessionManager(app, hosts, networks, keys, settings, mutex) { sessions ->
            LegacyTmuxBackend(sessions, app, hosts, networks, keys, settings, mutex) { observed(it, 100) }
        }
        val host = Host(id = "host", host = "host.example", persistence = SessionPersistence.TMUX)
        try {
            assertTrue(hosts.updateAll { listOf(host) })
            settings.setTmuxScrollSetup(false)
            val session = manager.open(host.summary(), rememberEpoch = manager.nextTmuxChoice(host.id), ephemeral = true)
            try {
                withTimeout(5_000) {
                    while ((manager.storedRouteOf(host.id) as Route.Ok).host.tmuxTargetStamp != session.scopeKey.targetStamp) {
                        shadowOf(app.mainLooper).idle()
                        delay(10)
                    }
                }
                assertEquals("work", (manager.storedRouteOf(host.id) as Route.Ok).host.tmuxSessionName)
                hosts.updateAll { listOf(host.copy(port = 2222)) }
                withTimeout(5_000) {
                    while (!session.tmuxState.value.targetChanged) {
                        shadowOf(app.mainLooper).idle()
                        delay(10)
                    }
                }
            } finally {
                manager.close(session.id)
                shadowOf(app.mainLooper).idle()
            }
        } finally {
            io.cancel()
            dir.deleteRecursively()
        }
    }

    @Test
    fun `refused terminal can create only after its original route returns`(): Unit = runBlocking {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val dir = Files.createTempDirectory("session-store").toFile()
        val io = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        fun preferences(name: String) = PreferenceDataStoreFactory.create(scope = io) { dir.resolve("$name.preferences_pb") }
        val hosts = HostStore(preferences("hosts"), { it }, { it })
        val manager = SessionManager(app, hosts, NetworkStore(preferences("networks"), { it }, { it }),
            KeyStore(preferences("keys"), { it }, { it }), SettingsStore(dir, preferences("settings")), Mutex())
        val host = Host(id = "host", host = "host.example", persistence = SessionPersistence.TMUX)
        val source = manager.open(host.summary(), refusal = "unavailable", ephemeral = true)
        suspend fun drainUntil(done: () -> Boolean) = withTimeout(5_000) {
            while (!done()) {
                shadowOf(app.mainLooper).idle()
                yield()
            }
        }
        try {
            source.session.updateSize(80, 24, 0, 0)
            shadowOf(app.mainLooper).idle()
            assertTrue(source.connectFailed.value)
            assertTrue(source.tmuxState.value.presence is TmuxPresence.Ended)
            assertFalse(canCreateTmuxFromEndNotice(source.tmuxState.value))
            assertTrue(hosts.updateAll { listOf(host) })
            drainUntil { canCreateTmuxFromEndNotice(source.tmuxState.value) }
            assertTrue(hosts.updateAll { listOf(host.copy(port = 2222)) })
            drainUntil { !canCreateTmuxFromEndNotice(source.tmuxState.value) }
            assertFalse(source.tmuxState.value.targetChanged)
            val rejected = async { manager.tmux.create(source, "work") }
            drainUntil { rejected.isCompleted }
            assertEquals(null, rejected.await())
            assertEquals(listOf(source), manager.sessions.value)
        } finally {
            manager.close(source.id)
            shadowOf(app.mainLooper).idle()
            io.cancel()
            dir.deleteRecursively()
        }
    }

    @Test
    fun `ssh fallback for a mosh host keeps the saved route and carries over to the next session`(): Unit = runBlocking {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val dir = Files.createTempDirectory("session-store").toFile()
        val io = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        fun preferences(name: String) = PreferenceDataStoreFactory.create(scope = io) { dir.resolve("$name.preferences_pb") }
        val hosts = HostStore(preferences("hosts"), { it }, { it })
        val manager = SessionManager(app, hosts, NetworkStore(preferences("networks"), { it }, { it }),
            KeyStore(preferences("keys"), { it }, { it }), SettingsStore(dir, preferences("settings")), Mutex())
        val host = Host(id = "host", host = "host.example", useMosh = true)
        try {
            assertTrue(hosts.updateAll { listOf(host) })
            val mosh = manager.open(host.summary(), ephemeral = true)
            val ssh = manager.open(host.summary(), ephemeral = true, sshInsteadOfMosh = true)
            val next = manager.openTmux(ssh, TmuxSessionRef(TmuxServerId(42, 1, "/tmp/tmux-1/default", "01234567-89ab-cdef-0123-456789abcdef", 1, 1, 1), "\$1", 1, "work"))
            try {
                assertTrue(mosh.transport is MoshTransport && mosh.usesMosh)
                assertTrue(ssh.transport is SshTransport && !ssh.usesMosh && ssh.sshInsteadOfMosh)
                assertEquals("SSH", ssh.protocol)
                assertEquals("mosh", mosh.protocol)
                // Authentication and tmux identity bind to the saved settings, which still say mosh.
                assertTrue(ssh.host.useMosh)
                assertTrue(manager.routeMatches(ssh, manager.storedRouteOf(host.id)))
                assertTrue(next.transport is SshTransport && next.sshInsteadOfMosh)
                assertTrue(manager.keepsSshFallback(ssh, manager.storedRouteOf(host.id)))
                assertFalse(manager.keepsSshFallback(mosh, manager.storedRouteOf(host.id)))
                // Once the host points elsewhere, a copy uses the host setting (mosh) again.
                assertTrue(hosts.updateAll { listOf(host.copy(host = "other.example")) })
                withTimeout(5_000) { while (manager.keepsSshFallback(ssh, manager.storedRouteOf(host.id))) delay(10) }
                assertFalse(manager.routeMatches(ssh, manager.storedRouteOf(host.id)))
            } finally {
                listOf(mosh, ssh, next).forEach { manager.close(it.id) }
                shadowOf(app.mainLooper).idle()
            }
        } finally {
            io.cancel()
            dir.deleteRecursively()
        }
    }

    @Test
    fun newerTicketInsideEditPreventsAssignment(): Unit = runBlocking {
        val dir = Files.createTempDirectory("tmux-memory").toFile()
        val io = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        fun preferences(name: String) = PreferenceDataStoreFactory.create(scope = io) { dir.resolve("$name.preferences_pb") }
        val prefs = preferences("hosts")
        val networks = NetworkStore(preferences("networks"), { it }, { it })
        val keys = KeyStore(preferences("keys"), { it }, { it })
        val host = Host(id = "source", host = "test", persistence = SessionPersistence.TMUX)
        val stamp = TmuxTargetStamp.of(host.summary(), null, null)
        val samples = object : TmuxCoordinatorFixture() {
            fun reply(request: String) = frame(observed(), request)
        }
        try {
            withTimeout(5_000) {
                for (supersede in listOf(false, true)) {
                    var editing = false
                    var issued = false
                    lateinit var serial: TmuxSerial
                    lateinit var memory: TmuxMemory
                    val hosts = HostStore(prefs, { bytes ->
                        if (editing && supersede) {
                            // The candidate is encoded inside the edit, immediately before authorization.
                            issued = runBlocking { serial.send(TmuxInput.Issue(host.id)).ticket == 2uL }
                        }
                        bytes
                    }, { it })
                    assertTrue(hosts.save(listOf(host)))
                    val before = prefs.data.first()
                    serial = TmuxSerial(io, {}, { effect, _ ->
                        when (effect) {
                            is TmuxEffect.Observe -> {
                                check(serial.send(TmuxInput.Claim(effect.step, null)).accepted)
                                serial.apply(requireNotNull(serial.prepare(effect.step, samples.reply(effect.plan.requestId))))
                            }
                            is TmuxEffect.RememberPrepare -> memory.remember(effect.evidence, host.summary())
                            else -> error("Unexpected operation")
                        }
                    }, clock = { 10L })
                    memory = TmuxMemory(serial, hosts, networks, keys, Mutex()) { 0L }
                    val ticket = requireNotNull(serial.send(TmuxInput.Issue(host.id)).ticket)
                    val key = TmuxScope(stamp, "session").core()
                    val registration = TmuxRegistration(key, host.id, null, TmuxIntent.None.core(),
                        TmuxReady("a".repeat(32), true, null), ticket, true, false, false)
                    assertTrue(serial.send(TmuxInput.Register(registration)).accepted)
                    serial.request(key, TmuxAction.Refresh)
                    editing = true
                    serial.request(key, TmuxAction.Track(false))
                    assertEquals(supersede, issued)
                    if (supersede) assertEquals(before, prefs.data.first())
                    else assertEquals("first", hosts.hosts.first().single().tmuxSessionName)
                }
            }
        } finally {
            io.cancel()
            dir.deleteRecursively()
        }
    }
}
