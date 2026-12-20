package com.briqt.moke.terminal

import android.content.Context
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

    /** Result of a conditional fingerprint change. */
    sealed interface Commit {
        data object Written : Commit
        data object AlreadyDone : Commit
        /** The record changed since it was read; nothing was written. */
        data class Conflict(val current: String?) : Commit
        /** The edit did not reach disk; the previous value was put back. */
        data object NotSaved : Commit
        /** The request was no longer live at authorization. */
        data object Cancelled : Commit
        /** Authorization could not be completed against a definite store value. */
        data object Unavailable : Commit
    }

    fun all(): Map<String, String> = synchronized(lock) { prefs.all }.mapNotNull { (k, v) -> (v as? String)?.let { k to it } }.toMap()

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
