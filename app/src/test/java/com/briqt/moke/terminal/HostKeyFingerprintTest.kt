package com.briqt.moke.terminal

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import com.briqt.moke.core.uniffi.SshHostKeyInfo
import com.briqt.moke.core.uniffi.SshHostKeyVerdict
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class HostKeyFingerprintTest {
    private val app = ApplicationProvider.getApplicationContext<Application>()
    private val known = KnownHosts(app)
    private val host = "host.example"
    private val id = KnownHosts.idOf(host, 22)
    private val messages = mutableListOf<String>()
    private val verifier = MokeHostKeyVerifier(known, app, { messages += it }, read = known::all) { id, old ->
        known.writeForTest(id, old, key.sha256)
    }
    private val originalPolicy = HostKeyPrompt.autoTrust
    private val key = SshHostKeyInfo(
        "ssh-ed25519",
        "SHA256:eIdRL/RagzDlK2ZqJ/pgpX/PztTOBKbJDnJZOc+DCas",
        "SHA256:48Yw4IHnFVTPaSwm/wUH4I4HN133sGQT/BNdVgwWOg8",
    )

    @After fun reset() {
        known.writeForTest(id, known.stored(id), null)
        HostKeyPrompt.autoTrust = originalPolicy
        HostKeyChangePrompt.dismiss()
    }

    @Test fun cancelledFirstUseDoesNotRecordAKey() {
        HostKeyPrompt.autoTrust = false
        val owner = TailscaleSshAuth.Owner().apply { cancel() }
        assertEquals(SshHostKeyVerdict.REJECT, verifier.verifyFingerprint(host, 22, key, owner))
        assertNull(known.stored(id))
        assertNull(HostKeyPrompt.pending.value)
        assertNull(HostKeyChangePrompt.pending.value)
    }

    @Test fun firstUseRecordsTheCurrentFingerprintAndMatchingKeysStaySilent() {
        HostKeyPrompt.autoTrust = true
        val noLegacyDigest = key.copy(legacySpkiSha256 = null)
        assertEquals(SshHostKeyVerdict.TRUST, verifier.verifyFingerprint(host, 22, noLegacyDigest))
        assertEquals(key.sha256, known.stored(id))
        assertTrue(messages.single().contains(key.sha256))
        HostKeyPrompt.autoTrust = false
        assertEquals(SshHostKeyVerdict.TRUST, verifier.verifyFingerprint(host, 22, key))
        assertEquals(1, messages.size)
    }

    @Test fun oldSpkiRecordMigratesSilentlyOnlyForTheSameKey() {
        known.store(id, requireNotNull(key.legacySpkiSha256))
        assertEquals(SshHostKeyVerdict.TRUST, verifier.verifyFingerprint(host, 22, key))
        assertEquals(key.sha256, known.stored(id))
        assertTrue(messages.isEmpty())
        assertNull(HostKeyChangePrompt.pending.value)
    }

    @Test fun autoTrustNeverReplacesAChangedKeyOrAnUnverifiableLegacyDigest() {
        HostKeyPrompt.autoTrust = true
        val other = SshHostKeyInfo("ssh-rsa", "SHA256:F3q9aUP/j+Soy0SRwhfplHh7YsxUDpWmRUVB6rDpuDU", null)
        for (saved in listOf(key.sha256, requireNotNull(key.legacySpkiSha256))) {
            known.store(id, saved)
            assertEquals(SshHostKeyVerdict.CHANGED, verifier.verifyFingerprint(host, 22, other))
            assertEquals(saved, known.stored(id))
            val prompt = checkNotNull(HostKeyChangePrompt.pending.value)
            assertEquals(id, prompt.target)
            assertEquals(saved, prompt.saved)
            assertEquals(other.sha256, prompt.current)
            HostKeyChangePrompt.dismiss()
        }
    }
}
