package com.briqt.moke.update

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageInstaller
import android.os.Build
import androidx.core.content.ContextCompat
import androidx.core.content.IntentCompat
import java.io.File
import java.util.concurrent.ConcurrentHashMap

/** Events delivered back from a committed PackageInstaller session. */
internal sealed interface InstallEvent {
    data class PendingUserAction(val intent: Intent) : InstallEvent
    data object Success : InstallEvent
    data object Aborted : InstallEvent
    data class Failed(val reason: UpdateInstaller.Failure) : InstallEvent
}

/** Abstracts PackageInstaller session creation and status dispatch for testing. */
internal interface ApkSessionInstaller {
    /** Writes and commits [apkFile] for [expectedPackage]; returns the created session ID. */
    fun commit(apkFile: File, expectedPackage: String, onEvent: (Int, InstallEvent) -> Unit): Int
    fun abandon(sessionId: Int)
    /** Sessions an earlier process of this app created and never finished. */
    fun abandonLeftovers() = Unit
}

internal class PlatformApkSessionInstaller(private val app: Context) : ApkSessionInstaller {
    private val action = "${app.packageName}.update.INSTALL_RESULT"
    private val callbacks = ConcurrentHashMap<Int, (Int, InstallEvent) -> Unit>()
    private val lock = Any()
    @Volatile private var registered = false

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action != action) return
            val sessionId = intent.getIntExtra(PackageInstaller.EXTRA_SESSION_ID, -1)
            if (sessionId < 0) return
            val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)
            val callback = if (status == PackageInstaller.STATUS_PENDING_USER_ACTION) {
                callbacks[sessionId]
            } else {
                callbacks.remove(sessionId)
            } ?: return
            val event = when (status) {
                PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                    val confirm = IntentCompat.getParcelableExtra(intent, Intent.EXTRA_INTENT, Intent::class.java)
                    if (confirm != null) InstallEvent.PendingUserAction(confirm)
                    else {
                        callbacks.remove(sessionId)
                        InstallEvent.Failed(UpdateInstaller.Failure.OTHER)
                    }
                }
                PackageInstaller.STATUS_SUCCESS -> InstallEvent.Success
                PackageInstaller.STATUS_FAILURE_ABORTED -> InstallEvent.Aborted
                PackageInstaller.STATUS_FAILURE_STORAGE -> InstallEvent.Failed(UpdateInstaller.Failure.NO_SPACE)
                PackageInstaller.STATUS_FAILURE_INVALID -> InstallEvent.Failed(UpdateInstaller.Failure.VERIFY)
                else -> InstallEvent.Failed(UpdateInstaller.Failure.OTHER)
            }
            callback(sessionId, event)
        }
    }

    private fun ensureRegistered() {
        if (registered) return
        synchronized(lock) {
            if (registered) return
            ContextCompat.registerReceiver(app, receiver, IntentFilter(action), ContextCompat.RECEIVER_NOT_EXPORTED)
            registered = true
        }
    }

    override fun commit(apkFile: File, expectedPackage: String, onEvent: (Int, InstallEvent) -> Unit): Int {
        ensureRegistered()
        val installer = app.packageManager.packageInstaller
        val size = apkFile.length()
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply {
            setAppPackageName(expectedPackage)
            if (size > 0) setSize(size)
        }
        val sessionId = installer.createSession(params)
        var committed = false
        try {
            installer.openSession(sessionId).use { session ->
                session.openWrite("base.apk", 0L, size).use { out ->
                    apkFile.inputStream().use { it.copyTo(out, 64 * 1024) }
                    session.fsync(out)
                }
                callbacks[sessionId] = onEvent
                val intent = Intent(action).setPackage(app.packageName)
                val flags = PendingIntent.FLAG_UPDATE_CURRENT or
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) PendingIntent.FLAG_MUTABLE else 0
                val sender = PendingIntent.getBroadcast(app, sessionId, intent, flags).intentSender
                session.commit(sender)
                committed = true
            }
        } catch (t: Throwable) {
            callbacks.remove(sessionId)
            if (!committed) try { installer.abandonSession(sessionId) } catch (_: Exception) {}
            throw t
        }
        return sessionId
    }

    override fun abandon(sessionId: Int) {
        callbacks.remove(sessionId)
        try { app.packageManager.packageInstaller.abandonSession(sessionId) } catch (_: Exception) {}
    }

    override fun abandonLeftovers() {
        val installer = app.packageManager.packageInstaller
        installer.mySessions.forEach { runCatching { installer.abandonSession(it.sessionId) } }
    }
}
