package com.briqt.moke.terminal

import com.briqt.moke.data.normalizeKeyPem
import java.security.MessageDigest
import java.util.Base64
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SshKeysTest {
    companion object {
        private const val ECDSA_PKCS8_PBES2 = """-----BEGIN ENCRYPTED PRIVATE KEY-----
MIHsMFcGCSqGSIb3DQEFDTBKMCkGCSqGSIb3DQEFDDAcBAhajQp89NmL0AICCAAw
DAYIKoZIhvcNAgkFADAdBglghkgBZQMEAQIEEACVThbHZLpD4W0nei6F0+4EgZCm
w0YrMIqkhLPwfjkVGNnz3coMspgCke1aua7qGgzPo9hwCWZxWlbBVgJTVXzRCIZO
mjJufmYZ8fgamY7OT96avJl8/eLq4dwK6z7/APrKm8cgvCcZoyt6VLiLxCxYN1TU
XIWwTQg0VeqUHcO05RPHDNEInjyCto/zhIFuiiQNzdUwXdLv/0oyagSC4sbM18o=
-----END ENCRYPTED PRIVATE KEY-----
"""
        private const val ECDSA_PKCS8_PBES2_PUB =
            "AAAAE2VjZHNhLXNoYTItbmlzdHAyNTYAAAAIbmlzdHAyNTYAAABBBKe72vZprXYPYChyhrQ2AtWQJ55eL0OPUfFbrzho4A7JHMrAc1fxLraKO6dZFDCj/9Raj791qgHJrcF7DbJWdas="
    }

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
        for ((algorithm, type) in listOf(KeyGenAlgorithm.ED25519 to "ssh-ed25519", KeyGenAlgorithm.RSA_4096 to "ssh-rsa")) {
            for (pass in listOf("", "  correct horse battery staple  ")) {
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
                if (pass.isNotEmpty()) {
                    assertEquals(KeyParseResult.Invalid(KeyParseError.PASSPHRASE_REQUIRED), SshKeys.inspectPrivateKey(pem))
                    assertEquals(KeyParseResult.Invalid(KeyParseError.WRONG_PASSPHRASE), SshKeys.inspectPrivateKey(pem, "wrong"))
                }
            }
        }
    }

    @Test fun onlyAnEmptyPassphraseOmitsEncryption() {
        assertFalse(SshKeys.isEncryptedPrivateKey(SshKeys.generate(KeyGenAlgorithm.ED25519).privateKeyPem))
        for (pass in listOf(" ", " secret ", "a  b")) {
            val generated = SshKeys.generate(KeyGenAlgorithm.ED25519, pass)
            val pem = generated.privateKeyPem
            assertTrue(SshKeys.isEncryptedPrivateKey(pem))
            assertEquals(generated.fingerprint, inspect(pem, pass).fingerprint)
            val changed = pass.trim().replace("  ", " ")
            val expected = if (changed.isEmpty()) KeyParseError.PASSPHRASE_REQUIRED else KeyParseError.WRONG_PASSPHRASE
            assertEquals(KeyParseResult.Invalid(expected), SshKeys.inspectPrivateKey(pem, changed))
        }
    }

    @Test fun encryptedAndPlainEncodingsKeepTheirPublicIdentity() {
        val rsa = inspect(fixture("osl-rsa-pkcs1-plain"))
        assertEquals("RSA 2048", rsa.algorithmLabel)
        val encrypted = inspect(fixture("osl-rsa-pkcs1-aes192"), "pw-test", "imported")
        assertTrue(encrypted.publicKey.endsWith(" imported"))
        assertEquals(rsa.fingerprint, encrypted.fingerprint)
        assertEquals(rsa.fingerprint, inspect(fixture("osl-rsa-p8-plain")).fingerprint)
        assertEquals(rsa.fingerprint, inspect(fixture("osl-rsa-p8-pbes1-sha1-3des"), "pw-test").fingerprint)

        val ed = inspect(fixture("osl-ed25519-p8-plain"), comment = "p8-ed")
        assertEquals("Ed25519", ed.algorithmLabel)
        assertTrue(ed.publicKey.endsWith(" p8-ed"))
        assertEquals(ed.fingerprint, inspect(fixture("osl-ed25519-p8-pbes2-aes256"), "pw-test").fingerprint)
    }

    @Test fun traditionalEncryptedKeysSupportLeadingParametersAndDsa() {
        val ec = fixture("py-ec256-params-aes128")
        assertTrue(ec.contains("BEGIN EC PARAMETERS"))
        assertEquals(KeyParseResult.Invalid(KeyParseError.WRONG_PASSPHRASE), SshKeys.inspectPrivateKey(ec, "wrong"))
        assertEquals("ECDSA P-256", inspect(ec, "pw-test").algorithmLabel)
        assertEquals("DSA 1024", inspect(fixture("py-dsa-pkcs1-des3"), "pw-test").algorithmLabel)
    }

    @Test fun encryptedPkcs8ProducesTheExpectedEcdsaPublicKey() {
        assertEquals(KeyParseResult.Invalid(KeyParseError.PASSPHRASE_REQUIRED), SshKeys.inspectPrivateKey(ECDSA_PKCS8_PBES2))
        assertEquals(KeyParseResult.Invalid(KeyParseError.WRONG_PASSPHRASE), SshKeys.inspectPrivateKey(ECDSA_PKCS8_PBES2, "wrong"))
        val parsed = inspect(ECDSA_PKCS8_PBES2, "pw123")
        assertEquals("ECDSA P-256", parsed.algorithmLabel)
        assertEquals("ecdsa-sha2-nistp256 $ECDSA_PKCS8_PBES2_PUB", parsed.publicKey)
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
    }

    @Test
    fun `enforces PEM size cap, KDF DoS bounds, UTF-8 BOM normalization, and control-char comment sanitization`() {
        // Input size cap (> 256 KiB normalized -> INVALID_KEY).
        val oversized = "-----BEGIN OPENSSH PRIVATE KEY-----\n" + "A".repeat(260 * 1024) + "\n-----END OPENSSH PRIVATE KEY-----"
        assertEquals(
            KeyParseResult.Invalid(KeyParseError.INVALID_KEY),
            SshKeys.inspectPrivateKey(oversized, "pass"),
        )

        for (name in listOf(
            "bad-ossh-bcrypt-rounds2048", "bad-ossh-bcrypt-salt4", "bad-ossh-bcrypt-rounds0",
            "ppk3-ed25519-argon-memory-high", "ppk3-ed25519-argon-passes-high", "bad-ppk3-parallelism16",
        )) {
            assertEquals(name, KeyParseResult.Invalid(KeyParseError.INVALID_KEY), SshKeys.inspectPrivateKey(fixture(name), "pass"))
        }

        // UTF-8 BOM normalization + terminal escape / Unicode separator stripping in comments.
        val generated = SshKeys.generate(KeyGenAlgorithm.ED25519, comment = "clean")
        val withBom = "\uFEFF" + generated.privateKeyPem.replace("\n", "\r\n") + "\r\n"
        val evilComment = "ops\u001b[31m-injected\u0007\u0085line2\u2028line3\u2029end\t!"
        val parsed = (SshKeys.inspectPrivateKey(withBom, commentOverride = evilComment) as KeyParseResult.Ok).key
        assertEquals(generated.privateKeyPem, parsed.privateKeyPem)
        assertEquals("ops [31m-injected line2 line3 end !", parsed.comment)
        assertTrue(parsed.publicKey.endsWith(" ops [31m-injected line2 line3 end !"))
        assertTrue(parsed.publicKey.none { it.isISOControl() || it == '\u0085' || it == '\u2028' || it == '\u2029' })
    }
}
