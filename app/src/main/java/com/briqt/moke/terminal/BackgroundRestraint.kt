package com.briqt.moke.terminal

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.os.Handler
import android.os.Looper
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch

/** What the system reported about the network of this app during one stay in the background. */
internal class BackgroundStay {
    private var network: Any? = null
    private var changed = false
    private var blocked = false

    /** [network] is the one in use. The first one was there when the app was left. */
    fun available(network: Any) {
        if (this.network == null) this.network = network else if (network != this.network) changed = true
    }

    fun lost() { changed = true }

    fun blocked(network: Any) { if (network == this.network) blocked = true }

    /** The app was kept from its network, and that stayed the same: a change ends connections by itself. */
    val restrained get() = blocked && !changed
}

/**
 * Finds out whether the system kept the app from its network while it was in the background with connections open.
 * A foreground service normally prevents that, but some systems do it all the same unless the app is exempt from
 * battery optimization. Main thread.
 */
internal class BackgroundRestraint(context: Context, private val scope: CoroutineScope, connected: Flow<Boolean>) {
    private val manager = context.getSystemService(ConnectivityManager::class.java)
    private val handler = Handler(Looper.getMainLooper())
    private var stay: BackgroundStay? = null
    private var callback: ConnectivityManager.NetworkCallback? = null

    init {
        scope.launch {
            combine(TerminalAlerts.appVisibleFlow, connected) { visible, open -> open && !visible }
                .distinctUntilChanged()
                .collectLatest { away ->
                    // A session may turn out to have ended only once the user is back.
                    if (!away) delay(BackgroundKeepalive.RESUME_THAW_GRACE_MS)
                    forget()
                    if (away) watch()
                }
        }
    }

    /** A session was cut off in the background, or found to be. [restrained] runs if its network had been blocked. */
    fun ended(restrained: () -> Unit) {
        val current = stay ?: return
        scope.launch {
            // The system blocks a network, cuts its connections and tells the app at once, in no certain order.
            delay(REPORT_MS)
            if (current.restrained) restrained()
        }
    }

    private fun watch() {
        val current = BackgroundStay().also { stay = it }
        val reports = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) { handler.post { current.available(network) } }
            override fun onLost(network: Network) { handler.post { current.lost() } }
            override fun onBlockedStatusChanged(network: Network, blocked: Boolean) {
                if (blocked) handler.post { current.blocked(network) }
            }
        }
        // The system limits how many there may be, and nothing here is worth failing for.
        callback = runCatching { reports.also { manager.registerDefaultNetworkCallback(it) } }.getOrNull()
    }

    private fun forget() {
        callback?.let { runCatching { manager.unregisterNetworkCallback(it) } }
        callback = null
        stay = null
    }

    private companion object {
        const val REPORT_MS = 1_000L
    }
}
