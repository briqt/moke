package com.briqt.moke.terminal

import android.content.Context
import android.util.Log
import com.briqt.moke.core.uniffi.FingerprintCommit
import com.briqt.moke.core.uniffi.fingerprintCommit
import com.briqt.moke.core.uniffi.fingerprintKey

/**
 * 已知主机指纹存储（TOFU）。用 SharedPreferences（同步 API，数据量小，适合在连接线程读写）。
 * key = "host:port"，value = "SHA256:<base64>"（SSH 线格式公钥的摘要；v0.1.20 及以前存的是旧格式，
 * 连接时由 [MokeHostKeyVerifier] 识别并改存）。
 */
class KnownHosts internal constructor(
    context: Context,
    /** Persists one edit; returns whether it reached disk. Replaced in tests to simulate failures. */
    private val persist: (android.content.SharedPreferences.Editor) -> Boolean,
) {
    constructor(context: Context) : this(context, { it.commit() })

    private val prefs = context.applicationContext
        .getSharedPreferences("moke_known_hosts", Context.MODE_PRIVATE)

    // Reads share the write lock so a value that is being rolled back is never observed.
    fun stored(id: String): String? = synchronized(lock) { prefs.getString(id, null) }

    /** Result of [compareAndSet]. */
    sealed interface Commit {
        data object Written : Commit
        data object AlreadyDone : Commit
        /** The record changed since it was read; nothing was written. */
        data class Conflict(val current: String?) : Commit
        /** The edit did not reach disk; the previous value was put back. */
        data object NotSaved : Commit
        /** [compareAndSet]'s `proceed` check failed after the locks were taken; nothing was written. */
        data object Cancelled : Commit
        /** Authorization could not be completed against a definite store value. */
        data object Unavailable : Commit
    }

    /**
     * Write [next] (null removes the record) only while the record still holds [expected] and
     * [proceed] (checked under the lock, right before writing) still holds.
     * SharedPreferences updates memory before it tries the disk, so a failed commit is rolled back
     * here; if the rollback fails too the in-memory value stays (a known, logged residual risk).
     */
    fun compareAndSet(id: String, expected: String?, next: String?, proceed: () -> Boolean = { true }): Commit = synchronized(lock) {
        val current = stored(id)
        when (val decision = fingerprintCommit(current, expected, next)) {
            FingerprintCommit.AlreadyDone -> Commit.AlreadyDone
            is FingerprintCommit.Conflict -> Commit.Conflict(decision.current)
            FingerprintCommit.Write -> if (!proceed()) Commit.Cancelled else if (write(id, next)) Commit.Written else {
                if (!write(id, current)) Log.w(TAG, "fingerprint rollback failed")
                Commit.NotSaved
            }
        }
    }

    private fun write(id: String, value: String?): Boolean =
        persist(prefs.edit().apply { if (value == null) remove(id) else putString(id, value) })

    /** Unconditional write for tests and fixtures; product code uses [compareAndSet]. */
    internal fun store(id: String, fingerprint: String) = synchronized(lock) { write(id, fingerprint) }

    /**
     * 忘记某主机的指纹（下次连接重新 TOFU）。
     *
     * 指纹以 `host:port` 为键、与连接条目的生命周期无关：服务器换过密钥时，删除并重建连接
     * **不会**清除它，用户会卡在「主机密钥已变更」上（社区实报）。删除连接时走这里；
     * 弹窗与编辑页的清除带上显示的旧值，走 [compareAndSet]。
     */
    fun forget(id: String): Commit = synchronized(lock) { compareAndSet(id, stored(id), null) }

    /** 全部已记录的指纹（同步导出用）。 */
    fun all(): Map<String, String> = synchronized(lock) { prefs.all }.mapNotNull { (k, v) -> (v as? String)?.let { k to it } }.toMap()

    /** 整体写成 [entries]（同步恢复用；合并与否由调用方算好）。同步提交，返回是否落盘。 */
    fun replaceAll(entries: Map<String, String>): Boolean = synchronized(lock) {
        val editor = prefs.edit().clear()
        entries.forEach { (k, v) -> editor.putString(k, v) }
        persist(editor)
    }

    /**
     * Restore writes: [transform] maps the current records to the next ones under the lock. A write
     * that does not reach disk is rolled back. Returns whether the result is on disk.
     */
    fun restore(transform: (Map<String, String>) -> Map<String, String>): Boolean = synchronized(lock) {
        val current = all()
        val next = transform(current)
        if (next == current) return@synchronized true
        if (replaceAll(next)) true else {
            if (!replaceAll(current)) Log.w(TAG, "fingerprint rollback failed")
            false
        }
    }

    internal enum class SaveResult { DURABLE, RESTORED, UNCONFIRMED }

    // A failed commit can already have published its value to the process.
    // Retry only the rollback, never the original trust decision.
    private var pendingRollback: (() -> Boolean)? = null

    private fun applyChanges(from: Map<String, String>, to: Map<String, String>): Boolean {
        val editor = prefs.edit()
        for (k in from.keys - to.keys) editor.remove(k)
        for ((k, v) in to) if (from[k] != v) editor.putString(k, v)
        return try {
            persist(editor)
        } catch (_: Exception) {
            false
        }
    }

    /** Keep the write and its verified rollback under the same lock as the readers. */
    internal fun <T> withRecords(
        block: (Map<String, String>, (Map<String, String>) -> SaveResult) -> T,
    ): T = synchronized(lock) {
        pendingRollback?.let { restore ->
            check(restore()) { "Fingerprint storage is unavailable" }
            pendingRollback = null
        }
        val before = all()
        block(before) { next ->
            if (applyChanges(before, next)) {
                SaveResult.DURABLE
            } else {
                val restore = { applyChanges(next, before) && all() == before }
                pendingRollback = restore
                if (try { restore() } catch (_: Exception) { false }) {
                    pendingRollback = null
                    SaveResult.RESTORED
                } else {
                    SaveResult.UNCONFIRMED
                }
            }
        }
    }

    companion object {
        private const val TAG = "KnownHosts"
        private val lock = Any()

        fun idOf(host: String, port: Int) = fingerprintKey(host, port, null)

        /**
         * 经某个网络（tailnet / 代理）到达时，同一个 `host:port` 可能是另一台机器（如不同 tailnet
         * 里同名的节点），指纹按网络分开记：`<networkId>/host:port`。直连保持旧键，存量无需迁移。
         */
        fun idOf(host: String, port: Int, networkId: String?) =
            fingerprintKey(host, port, networkId)
    }
}
