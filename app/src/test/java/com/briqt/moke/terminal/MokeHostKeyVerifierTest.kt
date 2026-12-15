package com.briqt.moke.terminal

import android.app.Application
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
@Config(sdk = [36], application = Application::class)
class MokeHostKeyVerifierTest {
    private val context = ApplicationProvider.getApplicationContext<Application>()
    private val known = KnownHosts(context)
    private val notices = mutableListOf<String>()
    private val key = SshHostKeyInfo("ssh-ed25519", "SHA256:first", "SHA256:legacy")
    private val direct = KnownHosts.idOf("host.example", 22)
    private val viaNetwork = KnownHosts.idOf("host.example", 22, "net")

    private fun verifier(namespace: String? = null) =
        MokeHostKeyVerifier(known, context, { notices += it }, namespace)

    @Before fun clean() {
        known.replaceAll(emptyMap())
        HostKeyPrompt.autoTrust = false
        HostKeyChangePrompt.dismiss()
    }

    @After fun tearDown() {
        HostKeyPrompt.pending.value?.let { HostKeyPrompt.dismiss(it.id) }
        HostKeyPrompt.autoTrust = false
        HostKeyChangePrompt.dismiss()
        known.replaceAll(emptyMap())
    }

    private fun verifyAsync(
        v: MokeHostKeyVerifier,
        info: SshHostKeyInfo,
        owner: TailscaleSshAuth.Owner? = null,
    ): ArrayBlockingQueue<SshHostKeyVerdict> = verifyThread(v, info, owner).second

    private fun verifyThread(
        v: MokeHostKeyVerifier,
        info: SshHostKeyInfo,
        owner: TailscaleSshAuth.Owner? = null,
    ): Pair<Thread, ArrayBlockingQueue<SshHostKeyVerdict>> {
        val result = ArrayBlockingQueue<SshHostKeyVerdict>(1)
        val thread = Thread { result.put(v.verifyFingerprint("host.example", 22, info, owner)) }.apply { start() }
        return thread to result
    }

    /** Waits until [thread] parks in a timed wait (the prompt queue). Reads the state once per check. */
    private fun awaitQueued(thread: Thread) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
        var state = thread.state
        while (state != Thread.State.TIMED_WAITING && System.nanoTime() < deadline) {
            Thread.sleep(5)
            state = thread.state
        }
        assertEquals(Thread.State.TIMED_WAITING, state)
    }

    /** A commit hook that reports when it is reached and holds the commit until released. */
    private class Gate {
        val entered = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)
        fun hold(commit: () -> KnownHosts.Commit): KnownHosts.Commit {
            entered.countDown()
            release.await()
            return commit()
        }
        fun awaitEntered() = assertTrue(entered.await(2, TimeUnit.SECONDS))
    }

    private fun awaitPending(): HostKeyPrompt.Request {
        repeat(200) {
            HostKeyPrompt.pending.value?.let { return it }
            Thread.sleep(10)
        }
        throw AssertionError("no pending request")
    }

    @Test fun firstUseApprovedStoresTheKeyAndAnnouncesIt() {
        val verdict = verifyAsync(verifier(), key)
        val request = awaitPending()
        assertEquals(direct, request.target)
        assertEquals(key.sha256, request.fingerprint)
        HostKeyPrompt.resolve(request.id, true)
        assertEquals(SshHostKeyVerdict.TRUST, verdict.poll(2, TimeUnit.SECONDS))
        assertEquals(key.sha256, known.stored(direct))
        assertTrue(notices.single().contains(key.sha256))
    }

    @Test fun changedKeyIsRefusedAndOffersToClearTheSavedOne() {
        known.store(direct, "SHA256:old")
        assertEquals(SshHostKeyVerdict.CHANGED, verifier().verifyFingerprint("host.example", 22, key))
        assertEquals("SHA256:old", known.stored(direct))
        val offer = HostKeyChangePrompt.pending.value!!
        assertEquals(direct, offer.target)
        assertEquals("SHA256:old", offer.saved)
        assertEquals(key.sha256, offer.current)
        assertTrue(notices.single().contains(key.sha256))
    }

    @Test fun networkNamespaceKeepsItsOwnRecord() {
        known.store(direct, "SHA256:other")
        HostKeyPrompt.autoTrust = true
        assertEquals(SshHostKeyVerdict.TRUST, verifier("net").verifyFingerprint("host.example", 22, key))
        assertEquals(key.sha256, known.stored(viaNetwork))
        assertEquals("SHA256:other", known.stored(direct))
    }

    @Test fun concurrentFirstUseWithAnotherKeyBecomesAChangeWithoutASecondPrompt() {
        val first = verifyAsync(verifier(), key)
        val request = awaitPending()
        val other = key.copy(sha256 = "SHA256:second", legacySpkiSha256 = null)
        val (waiting, second) = verifyThread(verifier(), other)
        awaitQueued(waiting)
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
        val v = MokeHostKeyVerifier(flaky, context, { notices += it }, null)
        assertEquals(SshHostKeyVerdict.TRUST, v.verifyFingerprint("host.example", 22, key))
        assertNull(flaky.stored(direct))
        assertEquals(listOf(context.getString(R.string.hostkey_first_seen_unsaved, direct, key.sha256)), notices)
        assertEquals(KnownHosts.Commit.Written, flaky.compareAndSet(direct, null, key.sha256))
    }

    @Test fun aHandshakeCancelledWhileWaitingForTheLocksWritesNothing() {
        HostKeyPrompt.autoTrust = true
        val gate = Gate()
        val waiting = MokeHostKeyVerifier(known, context, { notices += it }, null, gate::hold)
        val owner = TailscaleSshAuth.Owner()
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
            if (first) { first = false; inWrite.countDown(); release.await(); false } else true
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
