package com.briqt.moke.terminal

import com.briqt.moke.core.uniffi.Block
import com.briqt.moke.core.uniffi.StoreCall
import com.briqt.moke.core.uniffi.StoreReply
import com.briqt.moke.data.kernel.LegacyBlobs
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONObject

/** Isolated adapter for prompt and rollback tests without a transport. */
internal fun KnownHosts.writeForTest(
    id: String, expected: String?, next: String?, live: () -> Boolean = { true },
): KnownHosts.Commit = runBlocking {
    withTimeout(5000) {
        val adapter = LegacyBlobs(emptyMap(), this@writeForTest, { it }, { it })
        val before = adapter.answer(StoreCall.Read(Block.TRUST, 1u)) as StoreReply.Present
        val values = JSONObject(before.bytes.decodeToString())
        val old = if (values.has(id)) values.getString(id) else null
        if (old != expected) return@withTimeout KnownHosts.Commit.Conflict(old)
        if (next == null) values.remove(id) else values.put(id, next)
        val request = StoreCall.Write(Block.TRUST, 1u, 1u, before.version, values.toString().encodeToByteArray(), 2u)
        when (adapter.answer(request, live)) {
            is StoreReply.Durable -> KnownHosts.Commit.Written
            StoreReply.TrustRolledBack -> KnownHosts.Commit.NotSaved
            StoreReply.Refused -> KnownHosts.Commit.Cancelled
            StoreReply.Conflict -> KnownHosts.Commit.Conflict(stored(id))
            else -> KnownHosts.Commit.Unavailable
        }
    }
}

internal fun KnownHosts.store(id: String, fingerprint: String) {
    check(writeForTest(id, stored(id), fingerprint) == KnownHosts.Commit.Written)
}
