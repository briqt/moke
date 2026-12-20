package com.briqt.moke.data.kernel

import android.os.SystemClock
import com.briqt.moke.core.uniffi.OperationId

/** Only the two local request lifetimes share this lock. It never spans storage I/O. */
internal class TrustGate(private val clock: () -> ULong = { SystemClock.elapsedRealtime().toULong() }) {
    private class Entry(val deadline: ULong, val verify: Boolean)
    private val live = mutableMapOf<OperationId, Entry>()

    @Synchronized fun register(id: OperationId, deadline: ULong, verify: Boolean) {
        live[id] = Entry(deadline, verify)
    }

    @Synchronized fun close(id: OperationId) { live.remove(id) }

    @Synchronized fun claim(write: OperationId, waiter: ULong): Boolean {
        val verify = OperationId(write.instance, waiter)
        val source = live[verify] ?: return false
        val target = live[write] ?: return false
        val now = clock()
        if (!source.verify || target.verify || now >= source.deadline || now >= target.deadline) return false
        live.remove(write)
        live.remove(verify)
        return true
    }
}
