package com.briqt.moke

import android.app.Application
import android.os.StrictMode
import android.util.Log
import com.briqt.moke.data.HostStore
import com.briqt.moke.data.SettingsStore
import com.briqt.moke.diag.Breadcrumb
import com.briqt.moke.diag.CrashBreadcrumbs
import com.briqt.moke.diag.CrashHandler
import com.briqt.moke.terminal.HostKeyPrompt
import com.briqt.moke.terminal.SessionManager
import com.briqt.moke.terminal.sftp.TransferManager
import com.termux.terminal.TerminalSession
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import org.bouncycastle.jce.provider.BouncyCastleProvider
import java.io.File
import java.security.Security

/**
 * Android 自带的是精简版 BouncyCastle（注册名 "BC"，缺 X25519 等算法），
 * 会导致 sshj 的 curve25519-sha256 密钥交换报 "no such algorithm: X25519 for provider BC"。
 * 这里在进程启动时把 "BC" 替换为随包的完整 BouncyCastle（bcprov-jdk18on），使其支持完整算法集。
 *
 * 会话管理器 [sessions] 提升到 **Application 作用域**：会话不随 Activity/ViewModel 销毁而消失，
 * 配合前台服务 [com.briqt.moke.terminal.MokeSessionService] 让会话在应用退到后台或关屏时保持存活。
 */
class MokeApplication : Application() {

    /** 全应用唯一的会话管理器。 */
    val sessions: SessionManager by lazy { SessionManager(this) }

    /** 全应用唯一的传输队列（与会话同理：不能随 Activity/ViewModel 销毁而中断）。 */
    val transfers: TransferManager by lazy { TransferManager(this, HostStore(this)) }

    /** 网络（tailnet / 代理）运行时：第一次有连接走网络时才加载 Go。 */
    val networks: com.briqt.moke.net.NetworkManager by lazy { com.briqt.moke.net.NetworkManager(this) }

    override fun onCreate() {
        super.onCreate()
        // 独立崩溃救援进程（:crash）绝不触碰 DataStore / Keystore / BouncyCastle / 原生库，
        // 彻底杜绝多进程 DataStore 锁冲突或因主进程启动缺陷引起连环崩溃。
        if (isCrashProcess()) return

        CrashHandler.install(this)
        CrashBreadcrumbs.record(Breadcrumb.APP_CREATE, this)
        if (BuildConfig.DEBUG) {
            installDebugStrictMode()
        }
        installTerminalStatusText()
        mirrorHostKeyPolicy()
        cleanLegacyTempKeys()
        com.briqt.moke.terminal.TerminalAlerts.cancelStale(this)
        try {
            Security.removeProvider(BouncyCastleProvider.PROVIDER_NAME) // "BC"
            Security.insertProviderAt(BouncyCastleProvider(), 1)
        } catch (t: Throwable) {
            // 极少数系统禁止替换；保底不崩，连接时再由 sshj 报错。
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
        val settings = SettingsStore(this)
        val scope = CoroutineScope(
            SupervisorJob() + Dispatchers.Default + CoroutineExceptionHandler { _, t ->
                Log.w("moke", "Background settings observer failed", t)
            },
        )
        scope.launch {
            settings.autoTrustNewHostKey.collect { HostKeyPrompt.autoTrust = it }
        }
        // 终端提醒同理：回调来自终端（可能没有界面），读进程作用域的镜像。
        scope.launch {
            settings.terminalAlerts.collect { com.briqt.moke.terminal.TerminalAlerts.enabled = it }
        }
        scope.launch {
            settings.backgroundWakeLock.collect { com.briqt.moke.terminal.BackgroundKeepalive.wakeLockEnabled = it }
        }
    }

    private fun cleanLegacyTempKeys() {
        val dir = cacheDir
        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            try {
                dir.listFiles { f -> f.isFile && f.name.startsWith("moke_key_") && f.name.endsWith(".pem") }
                    ?.forEach { f -> try { f.delete() } catch (_: Exception) {} }
                listOf("shared_readonly", "pdf_viewer", "viewer_cache").forEach { sub ->
                    File(dir, sub).takeIf { it.exists() }?.deleteRecursively()
                }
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
                localized(R.string.term_connect_failed, reason)

            override fun sessionEnded(exitCode: Int): String = when {
                exitCode > 0 -> localized(R.string.term_session_ended_code, exitCode)
                exitCode < 0 -> localized(R.string.term_session_ended_signal, -exitCode)
                else -> localized(R.string.term_session_ended)
            }
        }
    }
}
