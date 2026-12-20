package com.briqt.moke.terminal

import com.briqt.moke.MokeApplication
import com.briqt.moke.ui.finishTerminalApplication
import com.briqt.moke.core.uniffi.FingerprintCommit
import com.briqt.moke.core.uniffi.fingerprintCommit
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import androidx.test.core.app.ApplicationProvider
import com.briqt.moke.R
import com.briqt.moke.core.uniffi.SshHostKeyInfo
import com.briqt.moke.core.uniffi.SshHostKeyVerdict
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Single-connection trust decisions that must survive moving the rules into the core. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = MokeApplication::class)
class MokeHostKeyVerifierTest {
    private val context = ApplicationProvider.getApplicationContext<MokeApplication>()
    private val known = KnownHosts(context)
    private val notices = mutableListOf<String>()
    private val key = SshHostKeyInfo("ssh-ed25519", "SHA256:first", "SHA256:legacy")
    private val direct = KnownHosts.idOf("host.example", 22)
    private val viaNetwork = KnownHosts.idOf("host.example", 22, "net")

    private val stores get() = context.kernelStores
    private fun seed(values: Map<String, String>) = runBlocking {
        withTimeout(5000) { check(stores.restoreFingerprints { _, _ -> values }) }
    }

    // These prompt tests have no SSH transport. Model the peer's conditional
    // write through a versioned restore. The transport tests supply real proofs.
    private fun verifier(namespace: String? = null, presented: SshHostKeyInfo = key) =
        MokeHostKeyVerifier(known, context, { notices += it }, namespace,
            read = { runBlocking { withTimeout(5000) { stores.fingerprints(context.kernelHost.storeRoot) } } },
        ) { id, expected ->
            runBlocking {
                withTimeout(5000) {
                    var outcome: KnownHosts.Commit = KnownHosts.Commit.Unavailable
                    check(stores.restoreFingerprints { rows, _ ->
                        when (val decision = fingerprintCommit(rows[id], expected, presented.sha256)) {
                            FingerprintCommit.Write -> {
                                outcome = KnownHosts.Commit.Written
                                rows + (id to presented.sha256)
                            }
                            FingerprintCommit.AlreadyDone -> rows.also { outcome = KnownHosts.Commit.AlreadyDone }
                            is FingerprintCommit.Conflict -> rows.also { outcome = KnownHosts.Commit.Conflict(decision.current) }
                        }
                    })
                    outcome
                }
            }
        }

    @Before fun clean() {
        seed(emptyMap())
        HostKeyPrompt.autoTrust = false
        HostKeyChangePrompt.dismiss()
    }

    @After fun tearDown() {
        HostKeyPrompt.pending.value?.let { HostKeyPrompt.dismiss(it.id) }
        HostKeyPrompt.autoTrust = false
        HostKeyChangePrompt.dismiss()
        finishTerminalApplication()
    }

    private fun verifyAsync(
        v: MokeHostKeyVerifier,
        info: SshHostKeyInfo,
        owner: TailscaleSshAuth.Owner? = null,
    ): ArrayBlockingQueue<SshHostKeyVerdict> {
        val result = ArrayBlockingQueue<SshHostKeyVerdict>(1)
        Thread { result.put(v.verifyFingerprint("host.example", 22, info, owner)) }.start()
        return result
    }

    /** A commit hook that reports when it is reached and holds the commit until released. */
    private class Gate {
        val entered = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)
        fun hold(commit: () -> KnownHosts.Commit): KnownHosts.Commit {
            entered.countDown()
            check(release.await(5, TimeUnit.SECONDS))
            return commit()
        }
        fun awaitEntered() = assertTrue(entered.await(2, TimeUnit.SECONDS))
    }

    @Test fun firstUseApprovedStoresTheKeyAndAnnouncesIt() {
        val verdict = verifyAsync(verifier(), key)
        val request = awaitHostKeyPrompt()
        assertEquals(direct, request.target)
        assertEquals(key.sha256, request.fingerprint)
        HostKeyPrompt.resolve(request.id, true)
        assertEquals(SshHostKeyVerdict.TRUST, verdict.poll(2, TimeUnit.SECONDS))
        assertEquals(key.sha256, known.stored(direct))
        assertTrue(notices.single().contains(key.sha256))
    }

    @Test fun changedKeyIsRefusedAndOffersToClearTheSavedOne() {
        seed(mapOf(direct to "SHA256:old"))
        assertEquals(SshHostKeyVerdict.CHANGED, verifier().verifyFingerprint("host.example", 22, key))
        assertEquals("SHA256:old", known.stored(direct))
        val offer = HostKeyChangePrompt.pending.value!!
        assertEquals(direct, offer.target)
        assertEquals("SHA256:old", offer.saved)
        assertEquals(key.sha256, offer.current)
        assertTrue(notices.single().contains(key.sha256))
    }

    @Test fun networkNamespaceKeepsItsOwnRecord() {
        seed(mapOf(direct to "SHA256:other"))
        HostKeyPrompt.autoTrust = true
        assertEquals(SshHostKeyVerdict.TRUST, verifier("net").verifyFingerprint("host.example", 22, key))
        assertEquals(key.sha256, known.stored(viaNetwork))
        assertEquals("SHA256:other", known.stored(direct))
    }

    @Test fun concurrentFirstUseWithAnotherKeyBecomesAChangeWithoutASecondPrompt() {
        val first = verifyAsync(verifier(), key)
        val request = awaitHostKeyPrompt()
        val other = key.copy(sha256 = "SHA256:second", legacySpkiSha256 = null)
        val second = awaitHostKeyWait(joined = false) { verifyAsync(verifier(presented = other), other) }
        assertEquals(request.id, HostKeyPrompt.pending.value?.id)

        HostKeyPrompt.resolve(request.id, true)
        assertEquals(SshHostKeyVerdict.TRUST, first.poll(2, TimeUnit.SECONDS))
        assertEquals(SshHostKeyVerdict.CHANGED, second.poll(2, TimeUnit.SECONDS))
        assertNull(HostKeyPrompt.pending.value)
        assertEquals(key.sha256, known.stored(direct))
        val offer = HostKeyChangePrompt.pending.value!!
        assertEquals(key.sha256, offer.saved)
        assertEquals(other.sha256, offer.current)
    }

    @Test fun aFailedDiskWriteIsRolledBackAndTheHandshakeStillTrusted() {
        var failures = 1
        val flaky = KnownHosts(context) { editor -> editor.commit(); failures-- <= 0 }
        HostKeyPrompt.autoTrust = true
        val v = MokeHostKeyVerifier(flaky, context, { notices += it }, read = flaky::all) { id, expected ->
            flaky.compareAndSet(id, expected, key.sha256)
        }
        assertEquals(SshHostKeyVerdict.TRUST, v.verifyFingerprint("host.example", 22, key))
        assertNull(flaky.stored(direct))
        assertEquals(listOf(context.getString(R.string.hostkey_first_seen_unsaved, direct, key.sha256)), notices)
        assertEquals(KnownHosts.Commit.Written, flaky.compareAndSet(direct, null, key.sha256))
    }

    @Test fun aHandshakeCancelledWhileWaitingForTheLocksWritesNothing() {
        HostKeyPrompt.autoTrust = true
        val gate = Gate()
        val owner = TailscaleSshAuth.Owner()
        val waiting = MokeHostKeyVerifier(known, context, { notices += it }, read = known::all) { id, expected ->
            gate.hold { known.compareAndSet(id, expected, key.sha256) { !owner.isCancelled } }
        }
        val result = verifyAsync(waiting, key, owner)
        try {
            gate.awaitEntered()
            owner.cancel()
        } finally {
            gate.release.countDown()
        }
        assertEquals(SshHostKeyVerdict.REJECT, result.poll(2, TimeUnit.SECONDS))
        assertNull(known.stored(direct))
        assertTrue(notices.isEmpty())
    }

    @Test fun readersNeverSeeAWriteThatIsBeingRolledBack() {
        val inWrite = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)
        var first = true
        val flaky = KnownHosts(context) { editor ->
            editor.commit()
            if (first) { first = false; inWrite.countDown(); check(release.await(5, TimeUnit.SECONDS)); false } else true
        }
        val writer = ArrayBlockingQueue<KnownHosts.Commit>(1)
        Thread { writer.put(flaky.compareAndSet(direct, null, key.sha256)) }.start()
        assertTrue(inWrite.await(2, TimeUnit.SECONDS))
        val read = ArrayBlockingQueue<Any>(1)
        Thread { read.put(flaky.stored(direct) ?: "none") }.start()
        assertNull(read.poll(200, TimeUnit.MILLISECONDS))
        release.countDown()
        assertEquals(KnownHosts.Commit.NotSaved, writer.poll(2, TimeUnit.SECONDS))
        assertEquals("none", read.poll(2, TimeUnit.SECONDS))
    }

    @Test fun aChangeRequestIsClaimedOnceAndARefreshNeverReplacesANewerOne() {
        HostKeyChangePrompt.offer(direct, "SHA256:old", "SHA256:new")
        val first = HostKeyChangePrompt.pending.value!!
        assertEquals(first, HostKeyChangePrompt.claim(first.id))
        assertNull(HostKeyChangePrompt.claim(first.id))
        HostKeyChangePrompt.offer(viaNetwork, "SHA256:a", "SHA256:b")
        val newer = HostKeyChangePrompt.pending.value!!
        HostKeyChangePrompt.offerIfIdle(direct, "SHA256:other", "SHA256:new")
        assertEquals(newer, HostKeyChangePrompt.pending.value)
    }
}
