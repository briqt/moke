package com.briqt.moke.terminal

import android.content.Context
import com.briqt.moke.R
import com.briqt.moke.localized
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.IOException
import java.util.UUID

/** Browser approval is entirely server-driven. Opening a link is not a local authentication result. */
object TailscaleSshAuth {
    data class Request(val id: String, val target: String, val message: String, val url: String?)

    private val requests = TailscaleSshAuthRequests()
    val pending: StateFlow<List<Request>> = requests.pending

    /** Cancels every active handshake belonging to this connection owner. */
    class Owner {
        private val lock = Any()
        private var cancelled = false
        private val listeners = linkedSetOf<() -> Unit>()

        val isCancelled: Boolean get() = synchronized(lock) { cancelled }

        internal fun onCancel(listener: () -> Unit): () -> Unit {
            val active = synchronized(lock) {
                if (cancelled) false else { listeners.add(listener); true }
            }
            if (!active) listener()
            return { synchronized(lock) { listeners.remove(listener) } }
        }

        fun cancel() {
            val pending = synchronized(lock) {
                if (cancelled) return
                cancelled = true
                listeners.toList().also { listeners.clear() }
            }
            pending.forEach { runCatching(it) }
        }
    }

    /** The transport handles socket shutdown off the UI thread. */
    fun cancel(id: String) = requests.cancel(id)

    /** Push-based transports provide their own timeout and nonblocking cancellation. */
    internal fun approval(target: String, cancel: () -> Unit): Approval = requests.approval(target, cancel)

    internal interface Approval : AutoCloseable {
        fun banner(text: String)
        val detail: String
    }
}

internal enum class TailscaleSshAuthFailureKind { CANCELLED, TIMED_OUT, REJECTED }

/** Safe, localized authentication failure; browsing must not silently launch another approval. */
internal class TailscaleSshAuthException(val kind: TailscaleSshAuthFailureKind, message: String) : IOException(message)

internal fun Context.approvalFailure(kind: TailscaleSshAuthFailureKind, detail: String = ""): TailscaleSshAuthException {
    val message = when (kind) {
        TailscaleSshAuthFailureKind.CANCELLED -> localized(R.string.tailscale_ssh_auth_cancelled)
        TailscaleSshAuthFailureKind.TIMED_OUT -> localized(R.string.tailscale_ssh_auth_timed_out)
        TailscaleSshAuthFailureKind.REJECTED -> if (detail.isBlank()) {
            localized(R.string.tailscale_ssh_auth_rejected)
        } else {
            localized(R.string.tailscale_ssh_auth_rejected_detail, detail)
        }
    }
    return TailscaleSshAuthException(kind, message)
}

/** Each handshake owns an independent approval, even when several connect to the same host. */
internal class TailscaleSshAuthRequests {
    private val lock = Any()
    private val attempts = linkedMapOf<String, Attempt>()
    private val mutablePending = MutableStateFlow<List<TailscaleSshAuth.Request>>(emptyList())
    val pending: StateFlow<List<TailscaleSshAuth.Request>> = mutablePending.asStateFlow()

    fun approval(target: String, cancel: () -> Unit): TailscaleSshAuth.Approval {
        val attempt = Attempt(TailscaleSshAuthText.target(target), cancel)
        synchronized(lock) { attempts[attempt.id] = attempt }
        return attempt
    }

    fun cancel(id: String) {
        // Notify the transport outside the registry lock, after dismissing the prompt.
        val attempt = retire(id) ?: return
        attempt.cancel()
    }

    private fun retire(id: String): Attempt? = synchronized(lock) {
        val attempt = attempts.remove(id) ?: return@synchronized null
        attempt.request = null
        publishLocked()
        attempt
    }

    private fun publishLocked() {
        mutablePending.value = attempts.values.mapNotNull { it.request }
    }

    private inner class Attempt(val target: String, val cancel: () -> Unit) : TailscaleSshAuth.Approval {
        val id = UUID.randomUUID().toString()
        var request: TailscaleSshAuth.Request? = null

        override val detail: String get() = synchronized(lock) { request?.message.orEmpty() }

        override fun banner(text: String) {
            val banner = TailscaleSshAuthText.banner(text)
            synchronized(lock) {
                if (attempts[id] !== this) return
                request = if (banner.message.isBlank() && banner.url == null) null else
                    TailscaleSshAuth.Request(id, target, banner.message, banner.url)
                publishLocked()
            }
        }

        override fun close() {
            retire(id)
        }
    }
}
