package com.briqt.moke.terminal

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import com.briqt.moke.core.uniffi.SshHostKeyInfo
import com.briqt.moke.core.uniffi.SshHostKeyVerdict
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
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

    private fun verifyAsync(v: MokeHostKeyVerifier, info: SshHostKeyInfo): ArrayBlockingQueue<SshHostKeyVerdict> {
        val result = ArrayBlockingQueue<SshHostKeyVerdict>(1)
        Thread { result.put(v.verifyFingerprint("host.example", 22, info)) }.start()
        return result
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

    @Test fun firstUseRejectedStoresNothing() {
        val verdict = verifyAsync(verifier(), key)
        HostKeyPrompt.resolve(awaitPending().id, false)
        assertEquals(SshHostKeyVerdict.REJECT, verdict.poll(2, TimeUnit.SECONDS))
        assertNull(known.stored(direct))
    }

    @Test fun autoTrustStoresWithoutAsking() {
        HostKeyPrompt.autoTrust = true
        assertEquals(SshHostKeyVerdict.TRUST, verifier().verifyFingerprint("host.example", 22, key))
        assertNull(HostKeyPrompt.pending.value)
        assertEquals(key.sha256, known.stored(direct))
    }

    @Test fun matchingKeyIsTrustedSilently() {
        known.store(direct, key.sha256)
        assertEquals(SshHostKeyVerdict.TRUST, verifier().verifyFingerprint("host.example", 22, key))
        assertTrue(notices.isEmpty())
        assertNull(HostKeyChangePrompt.pending.value)
    }

    @Test fun legacyDigestOfTheSameKeyMigratesSilently() {
        known.store(direct, "SHA256:legacy")
        assertEquals(SshHostKeyVerdict.TRUST, verifier().verifyFingerprint("host.example", 22, key))
        assertEquals(key.sha256, known.stored(direct))
        assertTrue(notices.isEmpty())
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
        val second = verifyAsync(verifier(), other)
        Thread.sleep(200)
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

    @Test fun aRecordWrittenBeforeTheCommitTurnsAutoTrustIntoAChange() {
        HostKeyPrompt.autoTrust = true
        val racing = MokeHostKeyVerifier(known, context, { notices += it }, null) { commit ->
            known.store(direct, "SHA256:other")
            commit()
        }
        assertEquals(SshHostKeyVerdict.CHANGED, racing.verifyFingerprint("host.example", 22, key))
        assertEquals("SHA256:other", known.stored(direct))
    }

    @Test fun theSameKeyCommittedMeanwhileIsTrustedQuietly() {
        HostKeyPrompt.autoTrust = true
        val racing = MokeHostKeyVerifier(known, context, { notices += it }, null) { commit ->
            known.store(direct, key.sha256)
            commit()
        }
        assertEquals(SshHostKeyVerdict.TRUST, racing.verifyFingerprint("host.example", 22, key))
        assertTrue(notices.isEmpty())
    }

    @Test fun aCancelledHandshakeCommitsNothing() {
        HostKeyPrompt.autoTrust = true
        val owner = TailscaleSshAuth.Owner().apply { cancel() }
        assertEquals(SshHostKeyVerdict.REJECT, verifier().verifyFingerprint("host.example", 22, key, owner))
        assertNull(known.stored(direct))
    }

    @Test fun aStaleRouteAtCommitTimeWritesNothing() {
        HostKeyPrompt.autoTrust = true
        val stale = MokeHostKeyVerifier(known, context, { notices += it }, null) { throw IllegalStateException("route changed") }
        assertThrows(IllegalStateException::class.java) { stale.verifyFingerprint("host.example", 22, key) }
        assertNull(known.stored(direct))
    }

    @Test fun clearingOnlyRemovesTheValueTheUserSaw() {
        known.store(direct, "SHA256:newer")
        assertEquals(KnownHosts.Commit.Conflict("SHA256:newer"), known.compareAndSet(direct, "SHA256:shown", null))
        assertEquals("SHA256:newer", known.stored(direct))
        assertEquals(KnownHosts.Commit.Written, known.compareAndSet(direct, "SHA256:newer", null))
        assertNull(known.stored(direct))
    }

    @Test fun aFailedDiskWriteIsRolledBackAndTheHandshakeStillTrusted() {
        var failures = 1
        val flaky = KnownHosts(context) { editor -> editor.commit(); failures-- <= 0 }
        HostKeyPrompt.autoTrust = true
        val v = MokeHostKeyVerifier(flaky, context, { notices += it }, null)
        assertEquals(SshHostKeyVerdict.TRUST, v.verifyFingerprint("host.example", 22, key))
        assertNull(flaky.stored(direct))
        assertEquals(KnownHosts.Commit.Written, flaky.compareAndSet(direct, null, key.sha256))
    }
}
