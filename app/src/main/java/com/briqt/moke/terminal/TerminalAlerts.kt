package com.briqt.moke.terminal

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.SystemClock
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import com.briqt.moke.MainActivity
import com.briqt.moke.R
import com.briqt.moke.localized
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * 终端提醒：远端程序响铃（BEL）或发出通知序列（OSC 9 / OSC 777）时，若用户此刻不在这个会话里，
 * 发一条系统通知。只实现通用终端协议，不针对任何特定程序（交互原则 P6）；设置开关默认打开。
 *
 * 状态放在进程作用域：回调来自终端（任意会话、可能没有界面），不能依赖 ViewModel 活着。
 */
object TerminalAlerts {

    /** 设置「提醒通知」的镜像（`MokeApplication` 维护）。默认打开。 */
    @Volatile var enabled: Boolean = true

    /** Whether the user would be told of a session if only the system allowed it. */
    internal fun lacksPermission(context: Context): Boolean =
        enabled && !BackgroundKeepalive.isPostNotificationsPermissionGranted(context)

    // Same main-thread turn as the lifecycle or active-session transition, even without output.
    private val visibilityListeners = mutableSetOf<Runnable>()

    internal fun observeVisibility(callback: Runnable, active: Boolean) {
        if (active) visibilityListeners.add(callback) else visibilityListeners.remove(callback)
    }

    private fun visibilityChanged() {
        visibilityListeners.toList().forEach { it.run() }
    }

    private var startedCount: Int = 0
    private val _appVisibleFlow = MutableStateFlow(false)

    /** 应用界面是否在前台（`MainActivity` 的 onStart / onStop 维护，兼容 Activity 重建期间的生命周期交叠）。 */
    @Volatile var appVisible: Boolean = false
        private set

    val appVisibleFlow: StateFlow<Boolean> = _appVisibleFlow.asStateFlow()

    /** 最近一次进入后台的单调时间戳（`SystemClock.elapsedRealtime()`）；未发生过为 -1。 */
    @Volatile var lastBackgroundedAtElapsedMs: Long = -1L
        private set

    /** 最近一次从后台回到前台的单调时间戳（`SystemClock.elapsedRealtime()`）；未发生过为 -1。 */
    @Volatile var lastResumedAtElapsedMs: Long = -1L
        private set

    fun onAppStarted(nowElapsedMs: Long = SystemClock.elapsedRealtime()) {
        synchronized(this) {
            val wasVisible = startedCount > 0
            startedCount += 1
            if (!wasVisible && lastBackgroundedAtElapsedMs >= 0L) {
                lastResumedAtElapsedMs = nowElapsedMs
            }
            appVisible = true
        }
        if (!_appVisibleFlow.value) visibilityChanged()
        _appVisibleFlow.value = true
    }

    fun onAppStopped(nowElapsedMs: Long = SystemClock.elapsedRealtime()) {
        val nowVisible: Boolean
        synchronized(this) {
            startedCount = (startedCount - 1).coerceAtLeast(0)
            nowVisible = startedCount > 0
            appVisible = nowVisible
            if (!nowVisible) {
                lastBackgroundedAtElapsedMs = nowElapsedMs
            }
        }
        if (_appVisibleFlow.value != nowVisible) visibilityChanged()
        _appVisibleFlow.value = nowVisible
    }

    internal fun resetVisibilityForTest() {
        synchronized(this) {
            startedCount = 0
            appVisible = false
            lastBackgroundedAtElapsedMs = -1L
            lastResumedAtElapsedMs = -1L
            held = null
        }
        _appVisibleFlow.value = false
    }

    /** 当前正在看的会话（终端页显示时设置，离开时清空）。 */
    @Volatile var visibleSessionId: String? = null
        set(value) {
            if (field == value) return
            field = value
            visibilityChanged()
        }

    /** The terminal that was left, while it is not known yet whether the user comes back to it. */
    private var held: String? = null

    /** The app comes forward. Nobody looks at the terminal that was left until [releaseVisibleSession]. */
    internal fun holdVisibleSession() {
        held = visibleSessionId ?: return
        visibleSessionId = null
    }

    /** It [stays], or the app leads elsewhere. */
    internal fun releaseVisibleSession(stays: Boolean) {
        if (stays) held?.let { visibleSessionId = it }
        held = null
    }

    /** The terminal of session [id] is not on the page any more. */
    internal fun sessionLeft(id: String) {
        if (held == id) held = null
        if (visibleSessionId == id) visibleSessionId = null
    }

    internal const val CHANNEL_ID = "moke_alerts"

    /** 同一会话两次提醒的最小间隔：程序连响几下只算一次，不刷屏；期间来了新内容就静静换掉。 */
    private const val MIN_INTERVAL_MS = 5_000L

    /** [heardAt] is null as long as none of them was heard. */
    private class Posted(val at: Long, val heardAt: Long?, val text: Pair<String?, String?>)
    private val lastPosted = HashMap<String, Posted>()

    /**
     * 远端程序请求提醒。[title] / [body] 来自 OSC 777 / OSC 9；响铃时二者皆为 null。
     * 用户正看着这个会话时不打扰——提醒本来就是为"你不在场"准备的。应用在前台、看着别处时只静静进通知栏：
     * 界面上已有记号，弹出的横幅反而会盖住终端标题。
     */
    fun post(context: Context, sessionId: String, sessionTitle: String, title: String?, body: String?) {
        if (!enabled) return
        if (appVisible && visibleSessionId == sessionId) return
        val now = SystemClock.elapsedRealtime()
        val headline = title?.takeIf { it.isNotBlank() }
        val message = body?.takeIf { it.isNotBlank() }
            ?: if (headline == null) context.localized(R.string.session_bell) else null
        val silent: Boolean
        synchronized(lastPosted) {
            val last = lastPosted[sessionId]
            val text = headline to message
            // One that nobody could hear does not hold back the first one after the user left.
            val justHeard = last?.heardAt?.let { now - it < MIN_INTERVAL_MS } == true
            silent = appVisible || justHeard
            if (silent && last != null && last.text == text && now - last.at < MIN_INTERVAL_MS) return
            lastPosted[sessionId] = Posted(now, if (silent) last?.heardAt else now, text)
        }
        val nm = NotificationManagerCompat.from(context)
        if (!nm.areNotificationsEnabled()) return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) return
        ensureChannel(context)
        val sysNm = context.getSystemService(NotificationManager::class.java)
        if ((sysNm?.getNotificationChannel(CHANNEL_ID)?.importance
                ?: NotificationManager.IMPORTANCE_HIGH) == NotificationManager.IMPORTANCE_NONE
        ) return
        val intent = Intent(context, MainActivity::class.java)
            .setAction(MainActivity.ACTION_OPEN_SESSIONS)
            .putExtra(MainActivity.EXTRA_SESSION_ID, sessionId)
            .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        val n = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(headline ?: sessionTitle)
            .setAutoCancel(true)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setSilent(silent)
            // What a program says can hold a whole command, which a lock screen may be set to hide.
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setPublicVersion(
                NotificationCompat.Builder(context, CHANNEL_ID)
                    .setSmallIcon(R.drawable.ic_notification)
                    .setContentTitle(context.localized(R.string.sessions_need_you))
                    .build()
            )
            .apply {
                if (message != null) setContentText(message)
                if (headline != null) setSubText(sessionTitle)
            }
            .setContentIntent(
                // requestCode 按会话区分：同一 Activity 的多条 PendingIntent 只差 extra 时会被合并成一条。
                PendingIntent.getActivity(
                    context, notificationId(sessionId), intent,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
                )
            )
            .build()
        runCatching { nm.notify(notificationId(sessionId), n) }
    }

    /** 进入会话 / 会话关闭时收起它的提醒。 */
    fun cancel(context: Context, sessionId: String) {
        withdraw(context, sessionId)
        synchronized(lastPosted) { lastPosted.remove(sessionId) }
    }

    /** What it told of is over, though nobody looked. */
    internal fun withdraw(context: Context, sessionId: String) {
        runCatching { NotificationManagerCompat.from(context).cancel(notificationId(sessionId)) }
    }

    /**
     * 进程启动时调用：会话不跨进程存活，上一个进程留下的提醒都指向已不存在的会话，一并收起。
     */
    fun cancelStale(context: Context) {
        val nm = context.getSystemService(NotificationManager::class.java) ?: return
        runCatching {
            nm.activeNotifications.filter { it.notification.channelId == CHANNEL_ID }.forEach { nm.cancel(it.id) }
        }
    }

    /** 每个会话一条通知：新的提醒覆盖旧的。避开前台服务通知所用的 id。 */
    private fun notificationId(sessionId: String): Int = 0x4D4B0000 or (sessionId.hashCode() and 0xFFFF)

    internal fun ensureChannel(context: Context) {
        val nm = context.getSystemService(NotificationManager::class.java) ?: return
        val ch = NotificationChannel(
            CHANNEL_ID,
            context.localized(R.string.alert_channel_name),
            NotificationManager.IMPORTANCE_HIGH,
        ).apply { description = "" }
        nm.createNotificationChannel(ch)
    }
}
