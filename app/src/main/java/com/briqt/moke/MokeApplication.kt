package com.briqt.moke

import kotlinx.coroutines.async
import android.app.Application
import android.content.ComponentName
import android.content.pm.PackageManager
import android.os.StrictMode
import android.util.Log
import com.briqt.moke.data.HostStore
import com.briqt.moke.data.KeyStore
import com.briqt.moke.data.NetworkStore
import com.briqt.moke.data.SettingsStore
import com.briqt.moke.data.kernel.KernelStores
import com.briqt.moke.data.kernel.LegacyBlobs
import com.briqt.moke.core.uniffi.OperationId
import com.briqt.moke.core.uniffi.Phase
import com.briqt.moke.diag.Breadcrumb
import com.briqt.moke.diag.CrashBreadcrumbs
import com.briqt.moke.diag.CrashHandler
import com.briqt.moke.data.settingsDataStore
import com.briqt.moke.move.Changes
import com.briqt.moke.move.Delivery
import com.briqt.moke.move.MovedOut
import com.briqt.moke.move.Mover
import com.briqt.moke.move.UnsettledActivity
import com.briqt.moke.move.otherAppGone
import com.briqt.moke.net.NetHost
import com.briqt.moke.sync.SyncConfigStore
import com.briqt.moke.terminal.HostKeyPrompt
import com.briqt.moke.terminal.KernelHost
import com.briqt.moke.terminal.KnownHosts
import com.briqt.moke.terminal.SessionManager
import com.briqt.moke.terminal.sftp.AttachmentSources
import com.briqt.moke.terminal.sftp.FileHost
import com.briqt.moke.terminal.sftp.KernelTransfers
import com.briqt.moke.terminal.sftp.Transfers
import com.briqt.moke.terminal.sftp.ViewerFiles
import com.briqt.moke.terminal.sftp.TransferState
import java.io.File
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex

/**
 * 会话管理器 [sessions] 提升到 **Application 作用域**：会话不随 Activity/ViewModel 销毁而消失，
 * 配合前台服务 [com.briqt.moke.terminal.MokeSessionService] 让会话在应用退到后台或关屏时保持存活。
 */
class MokeApplication : Application() {

    private val appScope by lazy {
        CoroutineScope(SupervisorJob() + Dispatchers.Default + CoroutineExceptionHandler { _, t ->
            Log.w("moke-terminal", "Background application task failed", t)
        })
    }
    internal val attachmentSources by lazy { AttachmentSources(this, appScope) }
    internal val kernelHost by lazy {
        KernelHost(this, appScope).also { host ->
            host.syncRequests = com.briqt.moke.sync.SyncHost(this)
            host.netRequests = NetHost(this, appScope, host::networkPathChanged, evicted = host::evicted, givenAway = movedOut.moved)
            host.fileRequests = FileHost(viewerFiles, sources = attachmentSources, live = { source ->
                val kernel = host.start()
                kernel.filesLookup(OperationId(kernel.instance(), source)) == Phase.OPEN
            })
        }
    }
    /** The private copies file owners write for their reads. */
    internal val viewerFiles by lazy { ViewerFiles(cacheDir) }
    internal val legacyBlobs by lazy { LegacyBlobs(this, knownHosts) }
    internal val kernelStores by lazy { KernelStores(kernelHost, changes, sessions::applyNetworkEpoch) }
    val storeMutex by lazy { Mutex() }
    val hostStore by lazy { HostStore(this) }
    val networkStore by lazy { NetworkStore(this) }
    val keyStore by lazy { KeyStore(this) }
    val settingsStore by lazy { SettingsStore(this, changes.following(settingsDataStore)) }
    val syncConfigStore by lazy { SyncConfigStore(this) }
    val knownHosts by lazy { KnownHosts(this) }
    internal val connectionAccess get() = sessions.connectionAccess
    val sessions by lazy { SessionManager(this, hostStore, networkStore, keyStore, settingsStore, storeMutex) }
    internal val transfers: Transfers by lazy {
        KernelTransfers(this, onTreeUnusable = {
            appScope.launch(Dispatchers.IO) { settingsStore.setDownloadTreeUri("") }
        })
    }

    internal val updates by lazy {
        com.briqt.moke.update.UpdateInstaller(this, appScope, interrupts = { workInUse().any })
    }

    /** Downloads and installs the last version under the earlier package name, so that it can hand over what it has. */
    internal val earlierUpdates by lazy {
        com.briqt.moke.update.UpdateInstaller(
            this, appScope,
            // It replaces another app.
            interrupts = { false },
            otherInstalled = { mover.other() == Mover.Other.READY },
            target = BuildConfig.OTHER_PACKAGE,
            place = { File(noBackupFilesDir, "update-earlier") },
            marker = { File(noBackupFilesDir, "update-earlier-resume.json") },
        )
    }

    internal fun openWork(): Pair<Int, Int> = workInUse().let { it.sessions to it.transfers }

    /** What would be cut if this process ended now. */
    internal fun workInUse() = com.briqt.moke.update.WorkInUse(
        sessions = sessions.sessions.value.count { it.keepAliveEligible && it.alive.value },
        transfers = transfers.tasks.value.count { it.state == TransferState.QUEUED || it.state == TransferState.RUNNING },
    )

    /** Which of the two package names this build has. Only a test sets the other one. */
    internal var legacy = BuildConfig.LEGACY

    /** 网络（tailnet / 代理）运行时：第一次有连接走网络时才加载 Go。 */
    val networks: com.briqt.moke.net.NetworkManager by lazy { com.briqt.moke.net.NetworkManager(this) }

    internal val networkStates by lazy {
        com.briqt.moke.net.NetworkStates(kernelHost, appScope, com.briqt.moke.terminal.TerminalAlerts.appVisibleFlow)
    }

    override fun onCreate() {
        super.onCreate()
        // 独立崩溃救援进程（:crash）绝不触碰 DataStore / Keystore / 原生库，
        // 彻底杜绝多进程 DataStore 锁冲突或因主进程启动缺陷引起连环崩溃。
        if (isCrashProcess()) return

        CrashHandler.install(this)
        CrashBreadcrumbs.record(Breadcrumb.APP_CREATE, this)
        if (!legacy) settleDelivery()
        // Nothing may open a store before the delivery is in place.
        if (unsettled) return
        // Before any work below can reach the native binding from another thread.
        CoreBinding.prepare()
        if (BuildConfig.DEBUG) installDebugStrictMode()
        mirrorHostKeyPolicy()
        cleanLegacyTempKeys()
        com.briqt.moke.terminal.TerminalAlerts.cancelStale(this)
        maintainStores()
        updates.startUp()
        // Android 11 ends the process when installing is allowed, and the download goes on in the next one.
        if (!legacy) earlierUpdates.startUp()
        if (legacy) {
            appScope.launch(Dispatchers.IO) { movedOut.matchSharing() }
            recoverIfAlone()
        }
    }

    /** A delivery waits that could not be put in place, for want of space. [MainActivity] gives way to [UnsettledActivity]. */
    internal var unsettled = false
        private set

    /** What the app with the other package name handed over waits beside our own files until nothing has opened those. */
    private fun settleDelivery() {
        unsettled = false
        try {
            Delivery(dataDir).settle(
                trust = { saved -> knownHosts.withRecords { _, save -> save(saved) } == KnownHosts.SaveResult.DURABLE },
                language = { tag -> runBlocking { runCatching { LocaleManager.setTag(this@MokeApplication, tag) }.isSuccess } },
            )
        } catch (e: Exception) {
            // It stays where it is, and the next start goes on with it.
            unsettled = true
            Log.w("moke-terminal", "Could not put the delivery in place: ${e.javaClass.simpleName}")
        }
    }

    /** Both apps hold these back while one takes over from the other. */
    internal val changes = Changes()
    internal val mover by lazy { Mover(this, appScope) }
    internal fun recoverIfAlone() {
        appScope.launch(Dispatchers.IO) { movedOut.recover(checkNotNull(kernelHost.netRequests), ::otherAppGone) }
    }

    /** Never set but under the earlier package name. */
    internal val movedOut: MovedOut get() = runBlocking { movedOutRead.await() }
    /** Making it reads a file, so that is done off the main thread, and whoever comes first waits. */
    private val movedOutRead by lazy {
        appScope.async(Dispatchers.IO) {
            MovedOut(File(noBackupFilesDir, "moved-out"), changes) { shareable ->
                // Files are shared to the app that goes on. Both would be offered otherwise.
                val receiver = ComponentName(this@MokeApplication, ShareReceiverActivity::class.java)
                val state = if (shareable) PackageManager.COMPONENT_ENABLED_STATE_DEFAULT else PackageManager.COMPONENT_ENABLED_STATE_DISABLED
                if (packageManager.getComponentEnabledSetting(receiver) != state) {
                    packageManager.setComponentEnabledSetting(receiver, state, PackageManager.DONT_KILL_APP)
                }
            }
        }
    }

    internal fun isCrashProcess(): Boolean =
        runCatching { getProcessName() }.getOrDefault("").endsWith(":crash")

    private fun installDebugStrictMode() {
        StrictMode.setThreadPolicy(
            StrictMode.ThreadPolicy.Builder()
                .detectDiskReads()
                .detectDiskWrites()
                .detectNetwork()
                .penaltyLog()
                .build(),
        )
        StrictMode.setVmPolicy(
            StrictMode.VmPolicy.Builder()
                .detectLeakedClosableObjects()
                .detectActivityLeaks()
                .penaltyLog()
                .build(),
        )
    }

    /**
     * 把「首连自动信任主机密钥」镜像给 [HostKeyPrompt]。
     *
     * 主机密钥校验发生在连接线程上、必须同步返回 true/false，不能在那儿读一次 DataStore；
     * 也不能挂在 ViewModel 上——后台传输/保活会话在没有界面时同样会建连接。所以在**进程作用域**
     * 维护这个开关的镜像；默认 false（先问），拿不到值时的失败方向是"问"，而不是"静默信任"。
     */
    private fun mirrorHostKeyPolicy() {
        appScope.launch {
            settingsStore.autoTrustNewHostKey.collect { HostKeyPrompt.autoTrust = it }
        }
        // 终端提醒同理：回调来自终端（可能没有界面），读进程作用域的镜像。
        appScope.launch {
            settingsStore.terminalAlerts.collect { com.briqt.moke.terminal.TerminalAlerts.enabled = it }
        }
        appScope.launch {
            settingsStore.backgroundWakeLock.collect { com.briqt.moke.terminal.BackgroundKeepalive.wakeLockEnabled = it }
        }
    }

    internal var maintenance: kotlinx.coroutines.Job? = null
        private set

    private fun maintainStores() {
        appScope.launch(Dispatchers.IO) { settingsStore.repairUnavailableFontSelections() }
        maintenance = appScope.launch(Dispatchers.IO) {
            kernelStores.maintain()
        }
    }

    private fun cleanLegacyTempKeys() {
        val dir = cacheDir
        appScope.launch(Dispatchers.IO) {
            try {
                dir.listFiles { f -> f.isFile && f.name.startsWith("moke_key_") && f.name.endsWith(".pem") }
                    ?.forEach { f -> try { f.delete() } catch (_: Exception) {} }
                // Private file copies of earlier processes go before this process writes its first one.
            } catch (_: Exception) {
            }
        }
    }
}
