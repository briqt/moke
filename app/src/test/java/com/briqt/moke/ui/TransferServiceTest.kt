package com.briqt.moke.ui

import android.app.ForegroundServiceStartNotAllowedException
import android.app.Notification
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Looper
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ApplicationProvider
import com.briqt.moke.MainActivity
import com.briqt.moke.MokeApplication
import com.briqt.moke.data.Host
import com.briqt.moke.data.StoreResult.Saved
import com.briqt.moke.data.summary
import com.briqt.moke.terminal.MokeTransferService
import java.net.InetAddress
import java.net.ServerSocket
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.android.controller.ServiceController
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements

/** Starts that the system refuses while [refused], as it does from the background. */
@Implements(ContextCompat::class, isInAndroidSdk = false)
internal class RefusableStarts {
    companion object {
        @Volatile var refused = false
        @JvmStatic @Implementation fun startForegroundService(context: Context, intent: Intent) {
            if (refused) throw ForegroundServiceStartNotAllowedException("in the background")
            context.startForegroundService(intent)
        }
    }
}

/** A foreground that fails with [failure], as when the time for transfers is used up. */
@Implements(ServiceCompat::class, isInAndroidSdk = false)
internal class RefusableForeground {
    companion object {
        @Volatile var failure: RuntimeException? = null
        @JvmStatic @Implementation fun startForeground(service: Service, id: Int, notification: Notification, type: Int) {
            failure?.let { throw it }
            service.startForeground(id, notification, type)
        }
    }
}

/** The transfer service follows what the queue was told, whoever is still there to see it. */
@RunWith(RobolectricTestRunner::class)
@Config(
    sdk = [36], application = MokeApplication::class,
    shadows = [PreviewTestStorage::class, NotedFiles::class, RefusableStarts::class, RefusableForeground::class],
)
class TransferServiceTest {
    private val app = ApplicationProvider.getApplicationContext<MokeApplication>()
    /** Takes connections and never says a word, so that a transfer goes on connecting. */
    private val silent = ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))
    private val host = Host(host = "127.0.0.1", port = silent.localPort, username = "u", password = "x")
    private var page: ActivityController<MainActivity>? = null
    private var running: ServiceController<MokeTransferService>? = null
    private var starts = 0

    @Before fun reset() {
        NotedFiles.asked.clear()
        NotedFiles.failing = null
        NotedFiles.gate = null
        RefusableStarts.refused = false
        RefusableForeground.failure = null
    }

    @After fun finish() {
        silent.close()
        leave()
        running?.destroy()
        finishTerminalApplication()
    }

    private fun idle() = shadowOf(Looper.getMainLooper()).idle()
    private suspend fun until(ready: () -> Boolean) = withTimeout(20_000) { while (!ready()) { idle(); yield() } }

    private val place get() = FilesPlace.OfHost(host.id)
    private fun MokeViewModel.files() = files(place)

    /** Opens the application at the files of the host. */
    private suspend fun visit(): MokeViewModel {
        val opened = Robolectric.buildActivity(MainActivity::class.java).create().also { page = it }
        // The default factory keeps the application of the first test that used it.
        val vm = ViewModelProvider(opened.get(), ViewModelProvider.AndroidViewModelFactory(app))[MokeViewModel::class.java]
        opened.start().postCreate(null).resume().visible()
        vm.files().open(host.summary())
        until { vm.files().state.value.path == "/" && !vm.files().state.value.loading }
        return vm
    }
    /** Removes the application from the recent ones. The process goes on. */
    private fun leave() {
        page?.pause()?.stop()?.destroy()
        page = null
        idle()
    }

    /** Runs the service if the application asked for it, as the system would. */
    private fun requested(): Boolean {
        idle()
        val intent = generateSequence { shadowOf(app).nextStartedService }
            .firstOrNull { it.component?.className == MokeTransferService::class.java.name } ?: return false
        val service = running ?: Robolectric.buildService(MokeTransferService::class.java, intent).create().also { running = it }
        service.startCommand(0, ++starts)
        idle()
        return true
    }
    /** Whether the service is there in the foreground. One that stopped itself is destroyed, as the system would. */
    private fun serving(): Boolean {
        idle()
        val service = shadowOf(running?.get() ?: return false)
        if (!service.isStoppedBySelf) return true
        assertTrue("a stopped service leaves the foreground", service.isForegroundStopped || service.lastForegroundNotification == null)
        running?.destroy()
        running = null
        return false
    }

    private val task get() = app.transfers.tasks.value.single()
    private fun MokeViewModel.downloadDoc() = files().run { download(state.value.entries.single { it.name == "doc" }, null) }
    private fun test(body: suspend () -> Unit) = runBlocking {
        app.maintenance?.join()
        assertTrue(app.kernelStores.putHost(host, false) is Saved)
        body()
    }

    @Test(timeout = 90_000)
    fun leavingBeforeTheQueueAnswersDoesNotLeaveTheTransferAlone() = test {
        for (again in listOf(false, true)) {
            val vm = visit()
            var asked = false
            app.withRoutesHeld {
                if (again) vm.resumeTransfer(task.id, null) else vm.downloadDoc()
                asked = requested()
                leave()
            }
            until { app.transfers.tasks.value.any { it.active } }
            assertTrue("someone keeps it alive", asked || requested())
            assertTrue(serving())
            app.transfers.cancel(task.id)
            until { !serving() }
            assertFalse(task.active)
        }
    }

    @Test(timeout = 90_000)
    fun aRefusedStartIsMadeUpForWhenTheUserIsBack() = test {
        val vm = visit()
        RefusableStarts.refused = true
        vm.downloadDoc()
        until { app.transfers.tasks.value.any { it.active } }
        assertFalse(requested())
        leave()
        RefusableStarts.refused = false
        visit()
        assertTrue(requested())
        assertTrue(serving())
        leave()
        app.transfers.cancel(task.id)
        until { !serving() }
        assertFalse(task.active)
        visit()
        assertFalse("nothing runs any more", requested())
    }

    @Test(timeout = 90_000)
    fun aCommandThatStartsNothingLetsTheServiceGo() = test {
        val vm = visit()
        assertTrue(app.kernelStores.putHost(host.copy(host = "127.0.0.2"), true) is Saved)
        app.withRoutesHeld {
            vm.downloadDoc()
            assertTrue(requested())
            assertTrue("it waits for the answer", serving())
        }
        until { !serving() }
        assertEquals(0, app.transfers.starting.value)
        assertTrue(app.transfers.tasks.value.isEmpty())
    }

    @Test(timeout = 90_000)
    fun aForegroundThatIsNotGrantedDoesNotEndTheTransfer() = test {
        val vm = visit()
        val refusal = ForegroundServiceStartNotAllowedException("no time left")
        RefusableForeground.failure = refusal
        vm.downloadDoc()
        assertTrue(requested())
        assertFalse(serving())
        until { app.transfers.tasks.value.any { it.active } }
        leave()
        RefusableForeground.failure = null
        visit()
        assertTrue(requested())
        assertTrue(serving())
        // One that is refused later does not end the service that runs.
        RefusableForeground.failure = refusal
        leave()
        visit()
        assertTrue(requested())
        assertTrue(serving())
        // Any other failure is not taken for a refusal.
        val mistake = IllegalStateException("not a refusal")
        RefusableForeground.failure = mistake
        assertSame(mistake, assertThrows(IllegalStateException::class.java) { running?.startCommand(0, ++starts) })
    }

    @Test(timeout = 90_000)
    fun aServiceThatRanOutOfTimeFollowsTheQueueAgainWhenItIsStartedMeanwhile() = test {
        val vm = visit()
        vm.downloadDoc()
        assertTrue(requested())
        until { app.transfers.tasks.value.any { it.active } }
        val service = checkNotNull(running)
        // The system does not stop the instance if another start came in since.
        service.get().onTimeout(starts, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        assertTrue(shadowOf(service.get()).isForegroundStopped)
        until { !task.active }
        vm.resumeTransfer(task.id, null)
        assertTrue(requested())
        assertFalse(shadowOf(service.get()).isForegroundStopped)
        until { task.active }
        app.transfers.cancel(task.id)
        // It ends with its work.
        until { shadowOf(service.get()).isForegroundStopped }
        assertFalse(task.active)
    }
}
