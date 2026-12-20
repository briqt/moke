package com.briqt.moke

import android.app.Application
import android.os.StrictMode
import android.util.Log
import com.briqt.moke.data.HostStore
import com.briqt.moke.data.KeyStore
import com.briqt.moke.data.ListState
import com.briqt.moke.data.NetworkStore
import com.briqt.moke.data.SettingsStore
import com.briqt.moke.data.clearDanglingJumps
import com.briqt.moke.data.kernel.KernelStores
import com.briqt.moke.data.kernel.LegacyBlobs
import com.briqt.moke.data.migrateInlineKeysIfNeeded
import com.briqt.moke.core.uniffi.OperationId
import com.briqt.moke.core.uniffi.Phase
import com.briqt.moke.diag.Breadcrumb
import com.briqt.moke.diag.CrashBreadcrumbs
import com.briqt.moke.diag.CrashHandler
import com.briqt.moke.sync.SyncConfigStore
import com.briqt.moke.terminal.HostKeyPrompt
import com.briqt.moke.terminal.KernelHost
import com.briqt.moke.terminal.KnownHosts
import com.briqt.moke.terminal.SessionManager
import com.briqt.moke.terminal.Tmux
import com.briqt.moke.terminal.sftp.AttachmentSources
import com.briqt.moke.terminal.sftp.FileHost
import com.briqt.moke.terminal.sftp.TransferManager
import com.briqt.moke.terminal.sftp.ViewerFiles
import com.termux.terminal.TerminalSession
import java.io.File
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * 会话管理器 [sessions] 提升到 **Application 作用域**：会话不随 Activity/ViewModel 销毁而消失，
 * 配合前台服务 [com.briqt.moke.terminal.MokeSessionService] 让会话在应用退到后台或关屏时保持存活。
 */
class MokeApplication : Application() {

    private val appScope by lazy {
        CoroutineScope(SupervisorJob() + Dispatchers.Default + CoroutineExceptionHandler { _, t ->
            Log.w("moke", "Background application task failed", t)
        })
    }
    internal val attachmentSources by lazy { AttachmentSources(this, appScope) }
    internal val kernelHost by lazy {
        KernelHost(this, appScope).also { host ->
            host.fileRequests = FileHost(viewerFiles, sources = attachmentSources, live = { source ->
                val kernel = host.start()
                kernel.filesLookup(OperationId(kernel.instance(), source)) == Phase.OPEN
            })
        }
    }
    /** The private copies file owners write for their reads. */
    internal val viewerFiles by lazy { ViewerFiles(cacheDir) }
    internal val legacyBlobs by lazy { LegacyBlobs(this, knownHosts) }
    internal val kernelStores by lazy { KernelStores(kernelHost, sessions::applyNetworkEpoch) }
    val storeMutex by lazy { Mutex() }
    val hostStore by lazy { HostStore(this) }
    val networkStore by lazy { NetworkStore(this) }
    val keyStore by lazy { KeyStore(this) }
    val settingsStore by lazy { SettingsStore(this) }
    val syncConfigStore by lazy { SyncConfigStore(this) }
    val knownHosts by lazy { KnownHosts(this) }
    internal val connectionAccess get() = sessions.connectionAccess
    val sessions by lazy { SessionManager(this, hostStore, networkStore, keyStore, settingsStore, storeMutex) }
    val transfers by lazy {
        TransferManager(this, hostStore, networkStore, keyStore, onTreeUnusable = {
            appScope.launch(Dispatchers.IO) { settingsStore.setDownloadTreeUri("") }
        })
    }

    /** 网络（tailnet / 代理）运行时：第一次有连接走网络时才加载 Go。 */
    val networks: com.briqt.moke.net.NetworkManager by lazy { com.briqt.moke.net.NetworkManager(this) }

    override fun onCreate() {
        super.onCreate()
        // 独立崩溃救援进程（:crash）绝不触碰 DataStore / Keystore / 原生库，
        // 彻底杜绝多进程 DataStore 锁冲突或因主进程启动缺陷引起连环崩溃。
        if (isCrashProcess()) return

        CrashHandler.install(this)
        CrashBreadcrumbs.record(Breadcrumb.APP_CREATE, this)
        // Before any work below can reach the native binding from another thread.
        CoreBinding.prepare()
        if (BuildConfig.DEBUG) installDebugStrictMode()
        installTerminalStatusText()
        mirrorHostKeyPolicy()
        cleanLegacyTempKeys()
        com.briqt.moke.terminal.TerminalAlerts.cancelStale(this)
        maintainStores()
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

    private fun maintainStores() {
        appScope.launch(Dispatchers.IO) { settingsStore.repairUnavailableFontSelections() }
        appScope.launch(Dispatchers.IO) {
            storeMutex.withLock {
                val saved = hostStore.state.first() as? ListState.Ready ?: return@withLock
                if (saved.items.any { Tmux.isLegacyInjectedLoginCommand(it.loginCommand) }) {
                    kernelStores.updateHosts { current ->
                        current.map { host ->
                            if (Tmux.isLegacyInjectedLoginCommand(host.loginCommand)) host.copy(loginCommand = "") else host
                        }.takeIf { it != current }
                    }
                }
                if (!settingsStore.danglingJumpsCleared.first() &&
                    (saved.items.none { it.jumpHostId.isNotBlank() } || kernelStores.updateHosts(::clearDanglingJumps))) {
                    settingsStore.setDanglingJumpsCleared()
                }
            }
            migrateInlineKeysIfNeeded(hostStore, keyStore, storeMutex, kernelStores)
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

    /**
     * 会话状态行（「连接失败」「会话结束」）直接写进终端画面，属于用户可见文案，但产生它们的
     * `TerminalSession` 在 vendored 模块里、拿不到 Android 资源，默认只能是英文。这里换成
     * 按**应用内语言**取资源的实现——每次调用现取，切语言即时生效（issue #1）。
     */
    private fun installTerminalStatusText() {
        TerminalSession.statusText = object : TerminalSession.StatusText {
            override fun connectFailed(reason: String): String =
                if (reason.isBlank() || reason == localized(R.string.session_connect_failed)) {
                    localized(R.string.session_connect_failed)
                } else localized(R.string.term_connect_failed, reason)

            override fun sessionEnded(exitCode: Int): String = when {
                exitCode > 0 -> localized(R.string.term_session_ended_code, exitCode)
                exitCode < 0 -> localized(R.string.term_session_ended_signal, -exitCode)
                else -> localized(R.string.term_session_ended)
            }
        }
    }
}
