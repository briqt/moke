package com.briqt.moke.terminal

import com.briqt.moke.data.normalizeKeyPem
import java.security.MessageDigest
import java.util.Base64
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SshKeysTest {
    private fun fixture(name: String): String = checkNotNull(javaClass.getResource("/keys/corpus/$name")).readText()

    private fun inspect(pem: String, passphrase: String = "", comment: String? = null): ParsedKey =
        (SshKeys.inspectPrivateKey(pem, passphrase, comment) as KeyParseResult.Ok).key.also { key ->
            val wire = Base64.getDecoder().decode(key.publicKey.split(' ')[1])
            val digest = MessageDigest.getInstance("SHA-256").digest(wire)
            assertEquals("SHA256:" + Base64.getEncoder().withoutPadding().encodeToString(digest), key.fingerprint)
            assertEquals(normalizeKeyPem(pem), key.privateKeyPem)
            assertEquals(passphrase, key.passphrase)
        }

    @Test fun generatedKeysRoundTripWithAndWithoutEncryption() {
        val cases = listOf(
            Triple(KeyGenAlgorithm.RSA_4096, "ssh-rsa", ""),
            Triple(KeyGenAlgorithm.ED25519, "ssh-ed25519", "  correct horse battery staple  "),
        )
        for ((algorithm, type, pass) in cases) {
            val generated = SshKeys.generate(algorithm, pass, "sec\nkey")
            val pem = generated.privateKeyPem
            assertTrue(pem.startsWith("-----BEGIN OPENSSH PRIVATE KEY-----\n"))
            assertTrue(pem.endsWith("-----END OPENSSH PRIVATE KEY-----"))
            assertEquals(pass.isNotEmpty(), SshKeys.isEncryptedPrivateKey(pem))
            assertEquals(algorithm.defaultName, generated.algorithmLabel)
            assertEquals("sec key", generated.comment)
            assertTrue(generated.publicKey.startsWith("$type "))
            assertTrue(generated.publicKey.endsWith(" sec key"))
            assertTrue(generated.fingerprint.startsWith("SHA256:"))
            val loaded = inspect(pem, pass)
            assertEquals(generated.publicKey, loaded.publicKey)
            assertEquals(generated.fingerprint, loaded.fingerprint)
            if (pass.isEmpty()) {
                val overridden = inspect(pem, pass, "imported")
                assertEquals("imported", overridden.comment)
                assertTrue(overridden.publicKey.endsWith(" imported"))
            } else {
                assertEquals(KeyParseResult.Invalid(KeyParseError.PASSPHRASE_REQUIRED), SshKeys.inspectPrivateKey(pem))
                assertEquals(KeyParseResult.Invalid(KeyParseError.WRONG_PASSPHRASE), SshKeys.inspectPrivateKey(pem, pass.trim()))
            }
        }
    }

    @Test fun onlyAnEmptyPassphraseOmitsEncryption() {
        assertFalse(SshKeys.isEncryptedPrivateKey(SshKeys.generate(KeyGenAlgorithm.ED25519).privateKeyPem))
        for (pass in listOf(" ", "a  b")) {
            val generated = SshKeys.generate(KeyGenAlgorithm.ED25519, pass)
            val pem = generated.privateKeyPem
            assertTrue(SshKeys.isEncryptedPrivateKey(pem))
            assertEquals(generated.fingerprint, inspect(pem, pass).fingerprint)
            val changed = pass.trim().replace("  ", " ")
            val expected = if (changed.isEmpty()) KeyParseError.PASSPHRASE_REQUIRED else KeyParseError.WRONG_PASSPHRASE
            assertEquals(KeyParseResult.Invalid(expected), SshKeys.inspectPrivateKey(pem, changed))
        }
    }

    @Test
    fun `Proc-Type encrypted wrong passphrases never misclassify as INVALID_KEY on padding collision`() {
        val encPem = fixture("pem-rsa2048-enc")
        assertTrue(encPem.contains("DEK-Info: AES-128-CBC"))
        assertEquals("RSA 2048", inspect(encPem, "pw-test").algorithmLabel)
        // Across 1,500 wrong passphrases (~6 expected 1/256 PKCS#7 padding collisions), every failure must be WRONG_PASSPHRASE.
        for (i in 0 until 1500) {
            assertEquals(
                "Iteration $i misclassified wrong passphrase",
                KeyParseResult.Invalid(KeyParseError.WRONG_PASSPHRASE),
                SshKeys.inspectPrivateKey(encPem, "wrong-candidate-$i"),
            )
        }

        // Malformed Proc-Type envelopes with missing DEK-Info or broken Base64 still classify as INVALID_KEY.
        val missingDek = """
            -----BEGIN RSA PRIVATE KEY-----
            Proc-Type: 4,ENCRYPTED

            QUJDRA==
            -----END RSA PRIVATE KEY-----
        """.trimIndent()
        assertEquals(
            KeyParseResult.Invalid(KeyParseError.INVALID_KEY),
            SshKeys.inspectPrivateKey(missingDek, "any-pass"),
        )
    }

    @Test
    fun `empty and malformed inputs classify cleanly`() {
        assertEquals(KeyParseResult.Invalid(KeyParseError.EMPTY_KEY), SshKeys.inspectPrivateKey("   \n\t  "))
        assertEquals(KeyParseResult.Invalid(KeyParseError.EMPTY_KEY), SshKeys.inspectPrivateKey("\uFEFF  \r\n "))
        assertEquals(KeyParseResult.Invalid(KeyParseError.INVALID_KEY), SshKeys.inspectPrivateKey("not a key"))
        assertEquals(
            KeyParseResult.Invalid(KeyParseError.INVALID_KEY),
            SshKeys.inspectPrivateKey("-----BEGIN OPENSSH PRIVATE KEY-----\nAAAA\n-----END OPENSSH PRIVATE KEY-----"),
        )
        val validHeaderPuttyV3 = fixture("bad-ppk3-zero-mac")
        assertEquals(
            KeyParseResult.Invalid(KeyParseError.PASSPHRASE_REQUIRED),
            SshKeys.inspectPrivateKey(validHeaderPuttyV3, ""),
        )
        assertEquals(
            KeyParseResult.Invalid(KeyParseError.WRONG_PASSPHRASE),
            SshKeys.inspectPrivateKey(validHeaderPuttyV3, "wrong-passphrase"),
        )
        assertTrue(SshKeys.isEncryptedPrivateKey(fixture("p8-ecdsa256-enc")))
        assertFalse(SshKeys.isEncryptedPrivateKey("-----BEGIN PRIVATE KEY-----"))
        assertTrue(SshKeys.isEncryptedPrivateKey("-----BEGIN RSA PRIVATE KEY-----\nProc-Type: 4,ENCRYPTED"))
        assertFalse(SshKeys.isEncryptedPrivateKey("-----BEGIN OPENSSH PRIVATE KEY-----"))
        val ecWithParams = fixture("py-ec256-params-aes128")
        assertTrue(ecWithParams.contains("BEGIN EC PARAMETERS"))
        assertTrue(SshKeys.isEncryptedPrivateKey(ecWithParams))
    }
}
