package com.briqt.moke.terminal

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * 首次连接新主机时的指纹确认。
 *
 * TOFU 的安全性全押在"第一次连的是真主机"这一刻：那时若被中间人截住，假指纹一入库，之后
 * 每次校验都只会稳稳地确认那把假密钥。所以默认要把指纹摆到用户面前问一次。
 *
 * 连接线程通过 [ask] 等待 UI 答复。
 *
 * - **同一台主机只问一次**：并发连接遇到相同的未知主机密钥时，共用一次弹窗和同一个答案。
 * - **一次只显示一个弹窗**：不同主机同时首连时排队。
 * - **一定有结果**：超时（[TIMEOUT_MS]）按拒绝处理，绝不把连接线程永久挂住。
 * - **不放行未确认的密钥**：进程被杀、页面销毁、超时都落在"拒绝"这一侧。
 *
 * 对象是 Application 作用域的（连接线程与 UI 都要够得着，而 verifier 是每条连接新建的）。
 */
object HostKeyPrompt {

    /** 待确认的一次首连。[id] 用于把回答对回请求，避免过期弹窗的回答落到新请求上。 */
    data class Request(
        val id: String,
        /** `host:port`（校验发生在传输层，这里只认得目标地址，没有连接条目的展示名）。 */
        val target: String,
        /** `SHA256:…` 指纹。 */
        val fingerprint: String,
        /** 密钥算法（如 ssh-ed25519）。 */
        val keyType: String,
    )

    private class Pending(val request: Request) {
        var waiters = 0
        var trusted: Boolean? = null
    }

    private val _pending = MutableStateFlow<Request?>(null)
    val pending: StateFlow<Request?> = _pending.asStateFlow()

    /**
     * 首连是否直接信任（对应设置项，默认 false=先问）。
     *
     * 由 `MokeApplication` 在进程作用域镜像设置值：校验必须同步返回，不能在连接线程上读 DataStore，
     * 也不能只依赖某个 ViewModel 活着。
     */
    @Volatile
    var autoTrust: Boolean = false

    private val lock = ReentrantLock()
    private val changed = lock.newCondition()
    private var current: Pending? = null

    /** Nonblocking test observer, called under the lock when another caller joins or queues. */
    @Volatile internal var onWaitForTest: ((joined: Boolean) -> Unit)? = null

    /** Outcome of [ask]. Close an approval once the caller has committed the key (or given up). */
    sealed interface Answer {
        data object Rejected : Answer

        /** Another connection filled the record before this prompt was shown: decide again. */
        data object Superseded : Answer

        class Approved internal constructor(private val release: () -> Unit) : Answer, AutoCloseable {
            private val done = AtomicBoolean()
            override fun close() {
                if (done.compareAndSet(false, true)) release()
            }
        }
    }

    /**
     * Wait for the user's answer. After an approval the target stays reserved until every approved
     * waiter has closed its [Answer.Approved], so a queued request with a different key cannot be
     * shown as a first use before the approved key is committed. [stillFirstUse] is checked right
     * before a new prompt is shown. One cancelled handshake leaves the prompt to other waiters.
     */
    fun ask(
        target: String,
        fingerprint: String,
        keyType: String,
        owner: TailscaleSshAuth.Owner? = null,
        stillFirstUse: () -> Boolean = { true },
    ): Answer {
        var cancelled = false
        val release = owner?.onCancel {
            lock.withLock {
                cancelled = true
                changed.signalAll()
            }
        }
        try {
            lock.withLock {
                var left = TimeUnit.MILLISECONDS.toNanos(TIMEOUT_MS)
                while (!cancelled && left > 0) {
                    val active = current
                    if (active != null && (active.request.target != target || active.request.fingerprint != fingerprint)) {
                        onWaitForTest?.invoke(false)
                        left = changed.awaitNanos(left)
                        continue
                    }
                    val pending = active ?: run {
                        if (!stillFirstUse()) return Answer.Superseded
                        Pending(Request(UUID.randomUUID().toString(), target, fingerprint, keyType)).also {
                            current = it
                            _pending.value = it.request
                        }
                    }
                    pending.waiters++
                    var approved = false
                    try {
                        if (active != null) onWaitForTest?.invoke(true)
                        while (!cancelled && pending.trusted == null && left > 0) left = changed.awaitNanos(left)
                        if (cancelled || pending.trusted != true) return Answer.Rejected
                        approved = true
                        return Answer.Approved { lock.withLock { leaveLocked(pending) } }
                    } finally {
                        if (!approved) leaveLocked(pending)
                    }
                }
                return Answer.Rejected
            }
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            return Answer.Rejected
        } finally {
            release?.invoke()
        }
    }

    private fun leaveLocked(pending: Pending) {
        pending.waiters--
        if (pending.waiters == 0 && current === pending) clearLocked()
    }

    /** UI 回答。[id] 与当前请求不一致或已回答过时忽略（过期或重复的点击）。 */
    fun resolve(id: String, trusted: Boolean) {
        lock.withLock {
            val pending = current?.takeIf { it.request.id == id && it.trusted == null } ?: return
            pending.trusted = trusted
            // The dialog closes now; the target stays reserved until the waiters have committed.
            _pending.value = null
            changed.signalAll()
        }
    }

    /** 弹窗被取消（返回键 / 页面销毁）等同于拒绝。 */
    fun dismiss(id: String) = resolve(id, false)

    private fun clearLocked() {
        current = null
        _pending.value = null
        changed.signalAll()
    }

    private const val TIMEOUT_MS = 120_000L
}
