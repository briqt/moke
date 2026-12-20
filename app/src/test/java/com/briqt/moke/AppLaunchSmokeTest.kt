package com.briqt.moke

import com.briqt.moke.core.uniffi.Block
import com.briqt.moke.data.kernel.LegacyBlobs
import android.content.Intent
import android.view.ViewGroup
import android.widget.TextView
import androidx.datastore.core.handlers.ReplaceFileCorruptionHandler
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ApplicationProvider
import com.briqt.moke.data.Host
import com.briqt.moke.data.SettingsStore
import com.briqt.moke.core.uniffi.Admission
import com.briqt.moke.core.uniffi.Kernel
import com.briqt.moke.core.uniffi.OperationId
import com.briqt.moke.net.NetworkRecovery
import com.briqt.moke.net.RecoveryKind
import com.briqt.moke.terminal.KernelScreen
import com.briqt.moke.terminal.KernelSeed
import com.briqt.moke.terminal.RefusedTransport
import com.briqt.moke.terminal.TerminalController
import com.briqt.moke.terminal.TerminalStatusText
import com.briqt.moke.ui.finishTerminalApplication
import com.termux.terminal.TerminalSession
import kotlinx.coroutines.yield
import org.junit.After
import com.briqt.moke.terminal.TmuxPresence
import com.briqt.moke.ui.canCreateTmuxFromEndNotice
import com.briqt.moke.data.summary
import com.briqt.moke.diag.Breadcrumb
import com.briqt.moke.diag.CrashActivity
import com.briqt.moke.diag.CrashKind
import com.briqt.moke.diag.CrashReport
import com.briqt.moke.diag.CrashStorage
import com.briqt.moke.ui.MokeViewModel
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config

/**
 * JVM 应用启动与存量态冒烟测试（Robolectric + Android API 36）。
 *
 * 真实实例化 [MokeApplication] → [MainActivity] → [MokeViewModel] 与 DataStore 完整组合链路，
 * 直接封死「纯逻辑单测全绿、真机带存量数据冷启动崩溃」（如 #10 预热 DataStore 同步发射触发前向引用 NPE）的盲区。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = MokeApplication::class)
class AppLaunchSmokeTest {

    @Test
    fun `fresh cold launch boots MainActivity and MokeViewModel without error`() {
        val app = ApplicationProvider.getApplicationContext<MokeApplication>()
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        Shadows.shadowOf(app.mainLooper).idle()
        val activity = controller.get()
        assertNotNull(activity)
        controller.pause().stop().destroy()
    }

    @Test
    fun `seeded existing-user DataStore with latest_seen_tag boots cleanly without NPE`(): Unit = runBlocking {
        val app = ApplicationProvider.getApplicationContext<MokeApplication>()
        val settings = SettingsStore(app)
        settings.recordUpdateCheck(
            at = System.currentTimeMillis(),
            tag = "v9.9.9",
            url = "https://github.com/briqt/moke/releases/tag/v9.9.9",
        )
        settings.setColorScheme("tokyo_night")
        settings.setFontSize(13.0f)
        // 确认 DataStore 内存缓存已处于预热状态（复现 MokeApplication.mirrorHostKeyPolicy 之后的真实时序）
        assertEquals("v9.9.9", settings.latestSeenTag.first())

        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        Shadows.shadowOf(app.mainLooper).idle()
        val activity = controller.get()
        val vm = ViewModelProvider(activity)[MokeViewModel::class.java]

        // 等待异步 Dispatchers.Default 计算完成 updateInfo（并验证宿主 libmoke_core.so 正常比较 SemVer）
        var resolved = vm.updateInfo.value
        repeat(40) {
            if (resolved != null) return@repeat
            delay(25)
            Shadows.shadowOf(app.mainLooper).idle()
            resolved = vm.updateInfo.value
        }
        assertNotNull("Expected seeded latest_seen_tag to resolve updateInfo", resolved)
        assertEquals("v9.9.9", resolved!!.tag)

        controller.pause().stop().destroy()
    }

    @Test
    fun `corrupt DataStore file self-heals via ReplaceFileCorruptionHandler`(): Unit = runBlocking {
        val app = ApplicationProvider.getApplicationContext<MokeApplication>()
        val corruptFile = File(app.cacheDir, "corrupt_smoke_${System.nanoTime()}.preferences_pb")
        corruptFile.writeBytes(byteArrayOf(0xFF.toByte(), 0x00, 0xFE.toByte(), 0x13, 0x37, 0x42))
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val ds = PreferenceDataStoreFactory.create(
                corruptionHandler = ReplaceFileCorruptionHandler { emptyPreferences() },
                scope = scope,
                produceFile = { corruptFile },
            )
            val prefs = ds.data.first()
            assertNull(prefs[stringPreferencesKey("latest_seen_tag")])
        } finally {
            scope.cancel()
            corruptFile.delete()
        }
    }

    @Test
    fun `isolated CrashActivity renders stored sanitized report and does not misattribute missing reportId`() {
        val app = ApplicationProvider.getApplicationContext<MokeApplication>()
        val storage = CrashStorage(File(app.filesDir, CrashStorage.DIR_NAME))
        val report = CrashReport(
            reportId = "smoke_crash_1",
            appVersion = "0.2.6-rc.5",
            versionCode = 86,
            buildType = "debug",
            osVersion = "16 (API 36)",
            androidSdk = 36,
            deviceModel = "RoboDevice",
            abi = "arm64-v8a",
            kind = CrashKind.UNCAUGHT,
            createdAt = "2026-12-08T04:00:00Z",
            timestampMs = 1_765_166_400_000L,
            fingerprint = "deadbeef01234567",
            summary = "Simulated startup crash",
            breadcrumbs = listOf(Breadcrumb.APP_CREATE.wire),
            stackTrace = "java.lang.IllegalStateException: simulated",
        )
        storage.save(report)

        // 指定存在的 reportId 正常展示脱敏 JSON
        val okIntent = Intent(app, CrashActivity::class.java).apply {
            putExtra(CrashActivity.EXTRA_REPORT_ID, report.reportId)
        }
        val okController = Robolectric.buildActivity(CrashActivity::class.java, okIntent).setup()
        Shadows.shadowOf(app.mainLooper).idle()
        val okActivity = okController.get()
        assertNotNull(okActivity)
        assertTrue(!okActivity.isFinishing)
        assertTrue(collectAllText(okActivity.window.decorView as ViewGroup).contains("Simulated startup crash"))
        okController.pause().stop().destroy()

        // 指定缺失的 reportId 时提示缺失，绝不拿旧报告张冠李戴
        val missingIntent = Intent(app, CrashActivity::class.java).apply {
            putExtra(CrashActivity.EXTRA_REPORT_ID, "non_existent_report_id")
        }
        val missingController = Robolectric.buildActivity(CrashActivity::class.java, missingIntent).setup()
        Shadows.shadowOf(app.mainLooper).idle()
        val missingText = collectAllText(missingController.get().window.decorView as ViewGroup)
        assertFalse(missingText.contains("Simulated startup crash"))
        missingController.pause().stop().destroy()
    }

    @Test
    fun `application graph survives activity destruction and stops delivering upload events to its view model`(): Unit = runBlocking {
        val app = ApplicationProvider.getApplicationContext<MokeApplication>()
        val activity = Robolectric.buildActivity(MainActivity::class.java).setup()
        val vm = ViewModelProvider(activity.get())[MokeViewModel::class.java]
        fun field(owner: Any, name: String): Any = owner.javaClass.getDeclaredField(name).run {
            isAccessible = true
            checkNotNull(get(owner))
        }
        assertSame(app.sessions, vm.sessions)
        assertSame(app.transfers, vm.transfers)
        assertSame(app.storeMutex, app.sessions.tmuxMemoryMutex)
        assertSame(app.storeMutex, field(vm, "storeMutex"))
        for ((name, value) in mapOf("store" to app.hostStore, "settings" to app.settingsStore,
            "keyStore" to app.keyStore, "networkStore" to app.networkStore,
            "syncConfigStore" to app.syncConfigStore, "knownHosts" to app.knownHosts)) {
            assertSame(value, field(vm, name))
        }
        val legacy = app.transfers is com.briqt.moke.terminal.sftp.ManagedTransfers
        val queue = if (legacy) field(app.transfers, "queue") else app.transfers
        if (!legacy) assertSame(app.kernelHost, field(queue, "host"))
        for ((name, value) in mapOf("hostStore" to app.hostStore, "networkStore" to app.networkStore, "keyStore" to app.keyStore)) {
            assertSame(value, field(app.sessions, name))
            if (legacy) {
                val route = field(queue, "routeResolver")
                assertTrue(route.javaClass.declaredFields.any {
                    it.isAccessible = true
                    it.get(route) === value
                })
            }
        }
        val events = (if (legacy) field(queue, "_uploadCompletions") else field(field(queue, "commands"), "events"))
            as kotlinx.coroutines.flow.MutableSharedFlow<*>
        Shadows.shadowOf(app.mainLooper).idle()
        assertEquals(1, events.subscriptionCount.value)
        activity.pause().stop().destroy()
        Shadows.shadowOf(app.mainLooper).idle()
        assertEquals(0, events.subscriptionCount.value)
        app.settingsStore.setDownloadTreeUri("content://downloads/tree")
        app.transfers.onTreeUnusable()
        kotlinx.coroutines.withTimeout(5_000) { app.settingsStore.downloadTreeUri.first { it.isEmpty() } }
    }

    private suspend fun until(label: String, condition: () -> Boolean) {
        val limit = System.nanoTime() + 20_000_000_000L
        while (!condition()) {
            check(System.nanoTime() < limit) { label }
            Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
            yield()
        }
    }

    @After fun finishApplication() = finishTerminalApplication()

    @Test(timeout = 60_000)
    fun `a refused terminal shows its reason with the way out and cannot create a session after route recovery or close`(): Unit = runBlocking {
        val app = ApplicationProvider.getApplicationContext<MokeApplication>()
        val host = Host(id = "retired", host = "host.example")
        val sessions = app.sessions
        val io = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val files = listOf(Block.HOSTS, Block.NETWORKS, Block.KEYS).associateWith { name ->
            PreferenceDataStoreFactory.create(scope = io) { File(app.cacheDir, "refused-$name.preferences_pb") }
        }
        app.kernelHost.storeRequests = LegacyBlobs(files, app.knownHosts, { it }, { it })
        val source = sessions.open(host.summary(), refusal = "unavailable", networkEpoch = 0, ephemeral = true)
        var observedAtEnd: Pair<Boolean, RecoveryKind?>? = null
        val observer = CoroutineScope(Dispatchers.Unconfined).launch(start = CoroutineStart.UNDISPATCHED) {
            source.alive.collect { isAlive ->
                if (!isAlive && observedAtEnd == null) {
                    observedAtEnd = source.connectFailed.value to source.recovery.value?.kind
                }
            }
        }
        try {
            source.session.updateSize(80, 24, 8, 16)
            val screen = source.session.emulator as KernelScreen
            screen.viewport(1, 0, 0f)
            val line = TerminalStatusText.connectFailed(app, "unavailable")
            // The leading line break leaves the first row empty; nothing else is written.
            until("failure line drawn") {
                screen.frame(1, 0, 0f, -1, -1, -1, -1, null, null)?.let { screen.displayed(it) }
                screen.visibleText(0).lines().withIndex().filter { it.value.isNotEmpty() }
                    .map { it.index to it.value } == listOf(1 to line)
            }
            until("session ended") { !source.alive.value }
            assertEquals(true to RecoveryKind.EDIT_HOST, observedAtEnd)
            assertTrue(source.connectFailed.value)
            assertEquals(RecoveryKind.EDIT_HOST, source.recovery.value?.kind)
            assertEquals(-1, source.session.exitStatus)
            assertFalse(source.controller.engineFailed.value)
            assertNull(source.controller.staticNotice.value)
            assertTrue(source.tmuxState.value.presence is TmuxPresence.Ended)
            assertTrue(app.kernelStores.updateHosts { listOf(host) })
            assertTrue(sessions.routeMatches(source, sessions.storedRouteOf(host.id)))
            assertNull(source.tmux.tracker)
            assertFalse(canCreateTmuxFromEndNotice(source.tmuxState.value))
            assertNull(sessions.tmux.create(source, "work"))
            sessions.close(source.id)
            assertNull(sessions.tmux.create(source, "work"))
        } finally {
            observer.cancel()
            sessions.close(source.id)
            until("refused terminal reclaimed") { app.kernelHost.idle }
            app.kernelHost.finishApplication()
            app.kernelHost.storeRequests = null
            io.cancel()
        }
    }

    @Test(timeout = 30_000)
    fun `session end sets connectFailed and default recovery before alive turns false without affecting engine failure`() {
        val app = ApplicationProvider.getApplicationContext<MokeApplication>()
        val sessions = app.sessions
        val host = Host(id = "order-check", host = "host.example").summary()

        val failed = sessions.open(host, refusal = "unavailable", networkEpoch = 0, ephemeral = true)
        var observedOnFailure: Pair<Boolean, RecoveryKind?>? = null
        val failureObserver = CoroutineScope(Dispatchers.Unconfined).launch(start = CoroutineStart.UNDISPATCHED) {
            failed.alive.collect { isAlive ->
                if (!isAlive && observedOnFailure == null) {
                    observedOnFailure = failed.connectFailed.value to failed.recovery.value?.kind
                }
            }
        }
        try {
            failed.session.onProjectedEnd(-1)
            assertFalse(failed.alive.value)
            assertEquals(true to RecoveryKind.EDIT_HOST, observedOnFailure)
        } finally {
            failureObserver.cancel()
            sessions.close(failed.id)
        }

        val preset = sessions.open(host, refusal = "unavailable", networkEpoch = 0, ephemeral = true)
        try {
            preset.recovery.value = NetworkRecovery(RecoveryKind.USE_SSH)
            preset.session.onProjectedEnd(-1)
            assertTrue(preset.connectFailed.value)
            assertEquals(RecoveryKind.USE_SSH, preset.recovery.value?.kind)
        } finally {
            sessions.close(preset.id)
        }

        val engineBroken = sessions.open(host, refusal = "unavailable", networkEpoch = 0, ephemeral = true)
        try {
            engineBroken.session.onEngineFailure()
            assertFalse(engineBroken.alive.value)
            assertTrue(engineBroken.controller.engineFailed.value)
            assertFalse(engineBroken.connectFailed.value)
            assertNull(engineBroken.recovery.value)
        } finally {
            sessions.close(engineBroken.id)
        }
    }

    @Test(timeout = 60_000)
    fun `a refused terminal the kernel does not admit shows the same reason and ends once`(): Unit = runBlocking {
        val app = ApplicationProvider.getApplicationContext<MokeApplication>()
        val busy = object : RefusedTransport(app, "unavailable") {
            override suspend fun open(kernel: Kernel, op: OperationId, seed: KernelSeed) = Admission.BUSY
        }
        val exitCodes = mutableListOf<Int>()
        val controller = TerminalController(app, onFinished = { exitCodes += it })
        val session = TerminalSession(busy, 2000, controller, busy)
        try {
            session.updateSize(80, 24, 8, 16)
            until("session ended") { exitCodes.isNotEmpty() }
            until("admission released") { app.kernelHost.idle }
            assertEquals(TerminalStatusText.connectFailed(app, "unavailable"), controller.staticNotice.value)
            assertEquals(listOf(-1), exitCodes)
            assertEquals(-1, session.exitStatus)
            assertFalse(controller.engineFailed.value)
        } finally {
            session.dispose()
        }
    }

    private fun collectAllText(root: ViewGroup): String = buildString {
        fun walk(group: ViewGroup) {
            for (i in 0 until group.childCount) {
                val child = group.getChildAt(i)
                if (child is TextView) appendLine(child.text)
                if (child is ViewGroup) walk(child)
            }
        }
        walk(root)
    }
}
