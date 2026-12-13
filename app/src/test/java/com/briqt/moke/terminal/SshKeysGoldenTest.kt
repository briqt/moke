package com.briqt.moke.terminal

import com.briqt.moke.data.normalizeKeyPem
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The frozen key corpus (`keys/golden.json`, shared with the Rust tests) through [SshKeys]:
 * public key line, fingerprint, label, comment and error for every file and passphrase, and
 * every accepted key loading for authentication with the same fingerprint.
 */
class SshKeysGoldenTest {
    private val golden = JSONObject(resource("/keys/golden.json"))

    /**
     * Same intentional differences as the Rust golden test: file and passphrase (`null` for any)
     * to the expected error name or fingerprint.
     */
    private val deviations = listOf(
        Triple("osl-ec-k256-p8-plain", null, "INVALID_KEY"),
        Triple("osl-ec256-compressed-plain", null, "SHA256:5tWYIiVxl5TbCoOqBY8NeomZqMDH4212ZG30D3G/VpU"),
        Triple("osl-rsa-p8-pbes2-des", "wrong-pass", "INVALID_KEY"),
        Triple("osl-rsa-p8-pbes2-des", "pw-test", "INVALID_KEY"),
        Triple("uni-osl-p8-pbes1-md5-des", "p\u00e4ssw\u00f6rd \u5bc6\u7801 \u2713", "SHA256:/iSSiQI6FiEYEJiM+8UfUeH7XhFjdNjZek6jM2DRlTo"),
    )

    private fun deviation(file: String, passphrase: String) =
        deviations.firstOrNull { (f, p, _) -> f == file && (p == null || p == passphrase) }?.third

    private fun resource(path: String) =
        checkNotNull(javaClass.getResource(path)) { path }.readBytes().toString(Charsets.UTF_8)

    private fun corpus(file: String) = resource("/keys/corpus/$file")

    @Test
    fun inspectMatchesGolden() {
        val mismatches = mutableListOf<String>()
        val cases = golden.getJSONArray("cases")
        for (i in 0 until cases.length()) {
            val case = cases.getJSONObject(i)
            val file = case.getString("file")
            val passphrase = case.getString("passphrase")
            val comment = if (case.isNull("comment")) null else case.getString("comment")
            val want = case.getJSONObject("result")
            val pem = corpus(file)
            val got = SshKeys.inspectPrivateKey(pem, passphrase, comment)
            val tag = "$file [$passphrase, $comment]"
            val outcome = when (got) {
                is KeyParseResult.Ok -> "OK"
                is KeyParseResult.Invalid -> got.error.name
            }
            val deviation = deviation(file, passphrase)
            if (deviation != null) {
                val actual = (got as? KeyParseResult.Ok)?.key?.fingerprint ?: outcome
                if (deviation != actual) mismatches += "$tag: deviation expects $deviation, got $actual"
                continue
            }
            when {
                want.has("error") -> if (want.getString("error") != outcome) mismatches += "$tag: $outcome, want ${want.getString("error")}"
                got !is KeyParseResult.Ok -> mismatches += "$tag: $outcome, want OK"
                else -> {
                    val k = got.key
                    val actual = mapOf(
                        "publicKey" to k.publicKey,
                        "fingerprint" to k.fingerprint,
                        "algorithmLabel" to k.algorithmLabel,
                        "comment" to k.comment,
                        "withFallback" to SshKeys.withCommentIfBlank(k, " fall\u0007back "),
                    )
                    for ((field, value) in actual) {
                        if (want.getString(field) != value) mismatches += "$tag: $field = $value"
                    }
                    if (k.privateKeyPem != normalizeKeyPem(pem)) mismatches += "$tag: private key text"
                    if (k.passphrase != passphrase) mismatches += "$tag: passphrase"
                }
            }
        }
        val files = golden.getJSONArray("files")
        for (i in 0 until files.length()) {
            val f = files.getJSONObject(i)
            val pem = corpus(f.getString("file"))
            if (f.getBoolean("encrypted") != SshKeys.isEncryptedPrivateKey(pem)) mismatches += "${f.getString("file")}: encrypted"
            if (f.getString("kind") != SshKeys.guessKeyKindLabel(pem)) mismatches += "${f.getString("file")}: kind"
        }
        val comments = golden.getJSONArray("comments")
        for (i in 0 until comments.length()) {
            val c = comments.getJSONObject(i)
            val actual = SshKeys.sanitizeComment(c.getString("input"))
            if (c.getString("sanitized") != actual) mismatches += "comment ${c.getString("input")} -> $actual"
        }
        assertTrue("${mismatches.size} mismatches:\n" + mismatches.joinToString("\n"), mismatches.isEmpty())
        assertTrue(cases.length() > 400)
    }

    @Test
    fun costlyParametersAreRejectedQuickly() {
        for ((file, passphrase) in listOf(
            "dos-ossh-shadowed-rounds" to "pw-test",
            "dos-ppk-argon2-behind-openssh-comment" to "pw-test",
            "dos-ppk-argon2-behind-openssh-comment" to "",
            "dos-p8-dsa-p16384" to "",
        )) {
            val pem = corpus(file)
            val start = System.nanoTime()
            assertEquals(file, KeyParseResult.Invalid(KeyParseError.INVALID_KEY), SshKeys.inspectPrivateKey(pem, passphrase))
            assertEquals(file, null, SshKeys.loadKeyProvider(normalizeKeyPem(pem), passphrase))
            assertTrue("$file too slow", System.nanoTime() - start < 500_000_000L)
        }
    }

    @Test
    fun everyAcceptedKeyLoadsForAuthentication() {
        val cases = golden.getJSONArray("cases")
        var loaded = 0
        for (i in 0 until cases.length()) {
            val case = cases.getJSONObject(i)
            val file = case.getString("file")
            val passphrase = case.getString("passphrase")
            if (passphrase == "wrong-pass" || !case.isNull("comment")) continue
            val parsed = SshKeys.inspectPrivateKey(corpus(file), passphrase) as? KeyParseResult.Ok ?: continue
            if (parsed.key.algorithmLabel.startsWith("SK-")) continue // needs a hardware signer
            val kp = SshKeys.loadKeyProvider(parsed.key.privateKeyPem, passphrase)
            assertNotNull(file, kp)
            assertEquals(file, parsed.key.fingerprint, HostKeyFingerprint.of(kp!!.public))
            assertNotNull(file, kp.private)
            loaded++
        }
        assertTrue(loaded >= 150)
    }
}
