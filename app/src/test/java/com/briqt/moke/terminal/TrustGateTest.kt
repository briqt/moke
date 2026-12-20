package com.briqt.moke.terminal

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import com.briqt.moke.core.uniffi.*
import com.briqt.moke.data.kernel.LegacyBlobs
import com.briqt.moke.data.kernel.fingerprints
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class TrustGateTest {
    private val app = ApplicationProvider.getApplicationContext<Application>()
    private val key = SshHostKeyInfo("ssh-ed25519", "current", "legacy")

    @Test fun bothRequestsMustBeLiveAtThePhysicalWrite(): Unit = runBlocking {
        withTimeout(5000) {
            var writes = 0
            val known = KnownHosts(app) { writes++; it.commit() }
            val blobs = LegacyBlobs(emptyMap(), known, { it }, { it })
            for ((i, scenario) in listOf("owner", "verify", "write", "expiredVerify", "expiredWrite", "claimed").withIndex()) {
                val requests = KernelHost.WorkTable { 100uL }
                val verify = OperationId(8u, 1u)
                val write = OperationId(8u, 2u)
                val v = requests.begin(verify, null)!!
                val w = requests.begin(write, null)!!
                val old = blobs.answer(StoreCall.Read(Block.TRUST, 1u)) as StoreReply.Present
                val call = StoreCall.Write(Block.TRUST, 1u, i.toULong() + 1u, old.version,
                    """{"record":"current"}""".encodeToByteArray(), verify.serial)
                requests.arm(verify, v, HostWork(HostRequest.Verify(false, key.keyType, key.sha256, null),
                    if (scenario == "expiredVerify") 99uL else 101uL))
                requests.arm(write, w, HostWork(HostRequest.Storage(call),
                    if (scenario == "expiredWrite") 100uL else 101uL))
                when (scenario) {
                    "owner" -> v.waiter.cancel()
                    "verify" -> requests.interrupt(verify)
                    "write" -> requests.interrupt(write)
                }
                val result = blobs.answer(call) {
                    requests.claim(write, verify.serial).also {
                        if (it) {
                            requests.interrupt(verify)
                            requests.interrupt(write)
                        }
                    }
                }
                if (scenario == "claimed") {
                    assertTrue(result is StoreReply.Durable)
                    assertEquals("current", known.stored("record"))
                    assertEquals(1, writes)
                    assertFalse(requests.claim(write, verify.serial))
                } else {
                    assertEquals(StoreReply.Refused, result)
                    assertNull(known.stored("record"))
                    assertEquals(0, writes)
                }
            }
        }
    }

    @Test fun aLegacyConflictCanBeReconsideredOnlyBeforeAWrite() {
        val known = KnownHosts(app)
        val policy = HostKeyPrompt.autoTrust
        try {
            HostKeyPrompt.autoTrust = true
            val record = KnownHosts.idOf("entry", 22)
            for (scenario in listOf("retry", "cancel", "expired", "physical", "pending")) {
                if (scenario == "pending") known.store(record, key.sha256)
                var calls = 0
                var reads = 0
                val owner = TailscaleSshAuth.Owner()
                var live = true
                val verifier = MokeHostKeyVerifier(known, app, {}, read = {
                    reads++
                    when {
                        scenario == "pending" -> BlockView(Block.TRUST, ReadState.PENDING, 0u, null).fingerprints()
                        reads == 1 -> mapOf(record to "legacy")
                        else -> emptyMap()
                    }
                }) { id, expected ->
                    assertEquals(record, id)
                    calls++
                    if (calls == 1) {
                        assertEquals("legacy", expected)
                        when (scenario) {
                            "cancel" -> owner.cancel()
                            "expired" -> live = false
                            "physical" -> return@MokeHostKeyVerifier KnownHosts.Commit.Unavailable
                        }
                        KnownHosts.Commit.Conflict(null)
                    } else {
                        assertNull(expected)
                        KnownHosts.Commit.Written
                    }
                }
                val result = verifier.verifyFingerprint("entry", 22, key, owner) { live }
                assertEquals(if (scenario == "retry") SshHostKeyVerdict.TRUST else SshHostKeyVerdict.REJECT, result)
                assertEquals(when (scenario) { "retry" -> 2; "pending" -> 0; else -> 1 }, calls)
            }
        } finally {
            HostKeyPrompt.autoTrust = policy
        }
    }
}
