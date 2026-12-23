package com.briqt.moke.terminal

import android.app.ForegroundServiceStartNotAllowedException
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.briqt.moke.MainActivity
import com.briqt.moke.MokeApplication
import com.briqt.moke.R
import com.briqt.moke.localized
import com.briqt.moke.terminal.sftp.RemotePath
import com.briqt.moke.terminal.sftp.TransferState
import com.briqt.moke.terminal.sftp.TransferTask
import com.briqt.moke.terminal.sftp.busy
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.onEach

/**
 * 文件传输的前台服务。
 *
 * 与 [MokeSessionService] 分开，因为两者的"什么时候可以停"完全不同：会话服务在会话归零时停，
 * 传输服务在队列跑空时停。混在一个服务里会让停止条件变得难以推理，也会让通知说不清现在在干嘛。
 * 类型是 `dataSync`（Android 14+ 还需 FOREGROUND_SERVICE_DATA_SYNC 权限）——传文件不是"特殊用途"。
 */
class MokeTransferService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val fgsState = ForegroundServiceState()
    private val transfers get() = (application as MokeApplication).transfers

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        ensureChannel()
        merge(transfers.tasks, transfers.starting).onEach {
            when (fgsState.onWorkChanged(transfers.busy, ::stopSelfResult)) {
                FgsUpdateAction.NOTIFY -> notificationManager().notify(NOTIF_ID, build(active()))
                FgsUpdateAction.STOP_FOREGROUND -> stopForegroundCompat()
                FgsUpdateAction.NONE -> Unit
            }
        }.launchIn(scope)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val notification = build(active())
        try {
            ServiceCompat.startForeground(this, NOTIF_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } catch (e: IllegalStateException) {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S || e !is ForegroundServiceStartNotAllowedException) throw e
            // 系统可以在启动之后才拒绝：不许从后台转前台，或 dataSync 当天的时限已用完。传输照常进行，只是没有
            // 服务护着；回到应用时会再申请一次。
            Log.w(TAG, "Not allowed in the foreground", e)
            if (!fgsState.started) {
                stopSelfResult(startId)
                return START_NOT_STICKY
            }
        }
        if (fgsState.onStartCommand(startId, transfers.busy, ::stopSelfResult)) {
            stopForegroundCompat()
        }
        // 传输无法凭空恢复（凭据与 SAF 授权都要 app 进程在），被杀后由用户在应用内「继续」。
        return START_NOT_STICKY
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        // 超时与新的启动可能交错：那时 stopSelf 停不掉本实例，它还要接着跟随队列，所以这里不取消订阅。
        fgsState.onStop()
        transfers.interruptActive()
        stopForegroundCompat()
        stopSelf(startId)
    }

    override fun onDestroy() {
        fgsState.onStop()
        scope.cancel()
        super.onDestroy()
    }

    /** Empty while the first command is still on its way. */
    private fun active() = transfers.tasks.value.filter { it.active }

    private fun build(active: List<TransferTask>): android.app.Notification {
        val (running, waiting) = notifiedTransfer(active)
        val b = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(localized(R.string.notif_transfer_title))
            .setOngoing(true)
            .setShowWhen(false)
            .setContentIntent(
                PendingIntent.getActivity(
                    this, 0, Intent(this, MainActivity::class.java),
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
                )
            )
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
        if (running != null) {
            val text = if (waiting > 0) {
                localized(R.string.notif_transfer_multi, running.name, waiting)
            } else {
                running.name
            }
            b.setContentText(text)
            b.setSubText(
                RemotePath.formatSize(running.done) +
                    (if (running.total > 0) " / " + RemotePath.formatSize(running.total) else "")
            )
            val fraction = running.fraction
            if (fraction != null) b.setProgress(100, (fraction * 100).toInt(), false) else b.setProgress(0, 0, true)
        }
        return b.build()
    }

    private fun ensureChannel() {
        val ch = NotificationChannel(
            CHANNEL_ID,
            localized(R.string.notif_transfer_channel_name),
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            description = localized(R.string.notif_transfer_channel_desc)
            setShowBadge(false)
        }
        notificationManager().createNotificationChannel(ch)
    }

    private fun notificationManager() = getSystemService(NOTIFICATION_SERVICE) as NotificationManager

    private fun stopForegroundCompat() {
        stopForeground(STOP_FOREGROUND_REMOVE)
    }

    companion object {
        private const val TAG = "MokeTransferService"
        private const val CHANNEL_ID = "moke_transfers"
        private const val NOTIF_ID = 1002

        /** Called again when the user comes back, in case the system refuses it from the background. */
        fun start(context: Context) {
            try {
                ContextCompat.startForegroundService(context, Intent(context, MokeTransferService::class.java))
            } catch (e: Exception) {
                Log.w(TAG, "Failed to start foreground service", e)
            }
        }
    }
}

/** The transfer the notification names, and how many others wait for their turn. */
internal fun notifiedTransfer(active: List<TransferTask>): Pair<TransferTask?, Int> {
    val named = active.firstOrNull { it.state == TransferState.RUNNING } ?: active.firstOrNull()
    return named to active.count { it !== named && it.state == TransferState.QUEUED }
}
