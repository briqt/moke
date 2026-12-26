package com.briqt.moke.ui

import androidx.test.core.app.ApplicationProvider
import android.content.pm.PackageInfo
import android.content.pm.Signature
import com.briqt.moke.BuildConfig
import com.briqt.moke.MokeApplication
import com.briqt.moke.R
import com.briqt.moke.data.Host
import com.briqt.moke.data.ListState
import com.briqt.moke.data.summary
import com.briqt.moke.data.NetworkEntry
import com.briqt.moke.data.NetworkKind
import com.briqt.moke.data.StoreResult.Saved
import com.briqt.moke.localized
import com.briqt.moke.move.Exchange
import com.briqt.moke.move.Identities
import kotlinx.coroutines.flow.first
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowToast

/** What was on show already when the other app took over. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = MokeApplication::class, shadows = [PreviewTestStorage::class, PreviewTestShell::class], qualifiers = "w411dp-h891dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class MovedEntriesTest {
    private val app = ApplicationProvider.getApplicationContext<MokeApplication>()
    private val sessions get() = app.sessions.sessions.value
    private val nothing = object : Identities {
        override suspend fun giveAway() = true
        override fun keep() = Unit
    }

    @Before fun open() = runBlocking { app.maintenance?.join(); Unit }

    /** The next test classes share what is stored, and nothing can be removed while the other app has it. */
    @After fun finish() {
        app.changes.reopen()
        runBlocking {
            app.hostStore.hosts.first().forEach { assertTrue(app.kernelStores.removeHost(it.id) is Saved) }
            val networks = app.networkStore.state.first { it is ListState.Ready } as ListState.Ready
            networks.items.forEach { assertTrue(app.kernelStores.retireNetwork(it.summary(), delete = true) is Saved) }
        }
        finishTerminalApplication(timeoutMs = 20_000L)
    }

    /** All the way: before that, this app is used again as soon as it finds the other one gone, which it is here. */
    private suspend fun ShownApplication.moveOut() {
        assertEquals(Exchange.DONE, meanwhile { app.movedOut.leave(nothing, "parcel", "sum", { true }, { true }, { "sum" }) })
        assertTrue(meanwhile { app.movedOut.arrived("parcel") })
    }

    private fun installTheNewApp() {
        val packages = shadowOf(app.packageManager)
        val signed = arrayOf(Signature("00"))
        @Suppress("DEPRECATION")
        packages.getInternalMutablePackageInfo(app.packageName).signatures = signed
        @Suppress("DEPRECATION")
        packages.installPackage(PackageInfo().apply { packageName = BuildConfig.OTHER_PACKAGE; signatures = signed })
    }

    @Test(timeout = 90_000)
    fun theOldAppLeadsToTheNewOneOnce() {
        installTheNewApp()
        val asked = app.localized(R.string.move_old_installed_body)
        onApplication {
            see(asked)
            tap(app.localized(R.string.move_action_later))
            until("the question to go") { !shows(asked) }
            until("it to be noted") { File(app.noBackupFilesDir, "move-remind").exists() }
        }
        onApplication {
            see(app.localized(R.string.add_host))
            assertFalse(shows(asked))
        }
    }

    @Test(timeout = 90_000)
    fun aQuestionAboutConnectingGoesWithTheList() = onApplication {
        val network = NetworkEntry(id = "office", name = "Office", kind = NetworkKind.TAILSCALE)
        assertTrue(app.kernelStores.putNetwork(network, false) is Saved)
        val host = Host(label = "web", host = "server.example", username = "me", networkId = network.id)
        assertTrue(app.kernelStores.putHost(host, false) is Saved)
        until { vm.networks.value.isNotEmpty() }
        val asked = app.localized(R.string.preflight_login_title, "Office")
        tap("web")
        see(asked)
        moveOut()
        see(app.localized(R.string.move_reinstall_title))
        until("the question to go") { !shows(asked) }
        assertTrue(sessions.isEmpty())
    }

    @Test(timeout = 90_000)
    fun theHostOfAnEndedTerminalIsNotOpenedForEditing() = onApplication {
        val host = Host(label = "web", host = "server.example", username = "me")
        assertTrue(app.kernelStores.putHost(host, false) is Saved)
        tap("web")
        until { vm.navigator.screen.sessionId != null }
        val ended = sessions.single()
        ended.endedInBackground.value = true
        ended.controller.onSessionFinished(1)
        see(app.localized(R.string.action_edit_host))
        moveOut()
        val here = vm.navigator.screen
        ShadowToast.reset()
        tap(app.localized(R.string.action_edit_host))
        until("why not") { ShadowToast.getTextOfLatestToast() == app.localized(R.string.move_moved_body) }
        assertEquals(here, vm.navigator.screen)
    }
}
