package com.briqt.moke.terminal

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
import com.briqt.moke.data.Host
import com.briqt.moke.data.HostStore
import com.briqt.moke.data.KeyStore
import com.briqt.moke.data.NetworkStore
import com.briqt.moke.data.SessionPersistence
import java.nio.file.Files
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class TmuxMemoryTest {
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
                                serial.apply(requireNotNull(serial.prepare(effect.step, attachedFrame(effect.plan.requestId))))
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
