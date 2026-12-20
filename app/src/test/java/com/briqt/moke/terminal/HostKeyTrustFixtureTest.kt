package com.briqt.moke.terminal

import androidx.test.core.app.ApplicationProvider
import com.briqt.moke.MokeApplication
import com.briqt.moke.core.uniffi.SshHostKeyInfo
import com.briqt.moke.core.uniffi.SshHostKeyVerdict
import com.briqt.moke.ui.PreviewTestStorage
import com.briqt.moke.ui.finishTerminalApplication
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = MokeApplication::class, shadows = [PreviewTestStorage::class])
class HostKeyTrustFixtureTest {
    private val host = "trust-fixture.example"
    private val id = KnownHosts.idOf(host, 22)

    @After fun tearDown() {
        val app = ApplicationProvider.getApplicationContext<MokeApplication>()
        app.knownHosts.forget(id)
        HostKeyPrompt.pending.value?.takeIf { it.target == id }?.let { HostKeyPrompt.dismiss(it.id) }
        finishTerminalApplication()
    }

    @Test(timeout = 30_000)
    fun approvesFirstUseWithoutDependingOnGlobalAutoTrustPolicy(): Unit = runBlocking {
        val app = ApplicationProvider.getApplicationContext<MokeApplication>()
        val key = SshHostKeyInfo("ssh-ed25519", "SHA256:trustFixtureKey", null)
        val verifier = MokeHostKeyVerifier(app.knownHosts, app, {})

        // Even while MokeApplication mirrors the default false policy (including re-emissions
        // from unrelated settings writes), approving through HostKeyPrompt completes first use
        // without touching HostKeyPrompt.autoTrust.
        app.settingsStore.setDanglingJumpsCleared()
        val owner = TailscaleSshAuth.Owner()
        val verdict = withTrustedHostKey(id) {
            val verify = async(Dispatchers.IO) {
                verifier.verifyFingerprint(host, 22, key, owner)
            }
            try {
                withTimeout(5_000) { verify.await() }
            } finally {
                owner.cancel()
                withContext(NonCancellable) { verify.cancelAndJoin() }
            }
        }
        assertEquals(SshHostKeyVerdict.TRUST, verdict)
        assertEquals(key.sha256, app.knownHosts.stored(id))
        assertFalse(HostKeyPrompt.autoTrust)
        assertNull(HostKeyPrompt.pending.value)
    }
}
