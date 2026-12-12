package com.briqt.moke.terminal

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 加口令 PKCS#8 私钥（测试用一次性密钥，口令 pw123）。
 * 样本分别由 `ssh-keygen -m PKCS8`（PBES2 / AES-128-CBC）与 `openssl pkcs8 -v1 PBE-SHA1-3DES`（PBES1）生成，
 * 期望公钥取自 `ssh-keygen -y`。
 */
class EncryptedPkcs8Test {

    private fun publicKeyOf(pem: String, passphrase: String = "pw123"): String =
        (SshKeys.inspectPrivateKey(pem, passphrase) as KeyParseResult.Ok).key.publicKey.split(' ')[1]

    @Test fun pbes2FromSshKeygen() {
        assertEquals(SSH_KEYGEN_PBES2_PUB, publicKeyOf(SSH_KEYGEN_PBES2))
    }

    @Test fun pbes1FromOpenssl() {
        assertEquals(OPENSSL_PBES1_PUB, publicKeyOf(OPENSSL_PBES1))
    }

    @Test fun ed25519Pbes2Decrypts() {
        val key = (SshKeys.inspectPrivateKey(OPENSSL_ED25519_PBES2, "pw123") as KeyParseResult.Ok).key
        assertEquals("Ed25519", key.algorithmLabel)
        assertTrue(key.publicKey.startsWith("ssh-ed25519 "))
    }

    @Test fun wrongPassphrase() {
        assertEquals(
            KeyParseResult.Invalid(KeyParseError.WRONG_PASSPHRASE),
            SshKeys.inspectPrivateKey(SSH_KEYGEN_PBES2, "nope"),
        )
    }

    @Test fun encryptedDetection() {
        assertTrue(SshKeys.isEncryptedPrivateKey(SSH_KEYGEN_PBES2))
        assertTrue(!SshKeys.isEncryptedPrivateKey("-----BEGIN PRIVATE KEY-----"))
        assertTrue(SshKeys.isEncryptedPrivateKey("-----BEGIN RSA PRIVATE KEY-----\nProc-Type: 4,ENCRYPTED"))
        assertTrue(!SshKeys.isEncryptedPrivateKey("-----BEGIN OPENSSH PRIVATE KEY-----"))
    }

    private companion object {
        const val SSH_KEYGEN_PBES2 = """-----BEGIN ENCRYPTED PRIVATE KEY-----
MIHsMFcGCSqGSIb3DQEFDTBKMCkGCSqGSIb3DQEFDDAcBAhajQp89NmL0AICCAAw
DAYIKoZIhvcNAgkFADAdBglghkgBZQMEAQIEEACVThbHZLpD4W0nei6F0+4EgZCm
w0YrMIqkhLPwfjkVGNnz3coMspgCke1aua7qGgzPo9hwCWZxWlbBVgJTVXzRCIZO
mjJufmYZ8fgamY7OT96avJl8/eLq4dwK6z7/APrKm8cgvCcZoyt6VLiLxCxYN1TU
XIWwTQg0VeqUHcO05RPHDNEInjyCto/zhIFuiiQNzdUwXdLv/0oyagSC4sbM18o=
-----END ENCRYPTED PRIVATE KEY-----
"""
        const val SSH_KEYGEN_PBES2_PUB =
            "AAAAE2VjZHNhLXNoYTItbmlzdHAyNTYAAAAIbmlzdHAyNTYAAABBBKe72vZprXYPYChyhrQ2AtWQJ55eL0OPUfFbrzho4A7JHMrAc1fxLraKO6dZFDCj/9Raj791qgHJrcF7DbJWdas="

        const val OPENSSL_PBES1 = """-----BEGIN ENCRYPTED PRIVATE KEY-----
MIGxMBwGCiqGSIb3DQEMAQMwDgQIfwH8oLS8B2ACAggABIGQZtjHgxPPdJKm3leH
vY2aqXL7XrGds0MI1Qj2UaUSnIYVOufBk2ywuIBgCzQeA4y3st3X4igTfBLeMyo5
ECQQfHfvuCJKCRt9k0rl4iUeCs24udIZ4E3Uf7X5Mo5cdlZ0R0YJ3BsLG5fuHKsY
/9xGyGAaQGAX3YwQZ5josceh+IFgi9EVN3FJ1VhRliEb7rhJ
-----END ENCRYPTED PRIVATE KEY-----
"""
        const val OPENSSL_PBES1_PUB =
            "AAAAE2VjZHNhLXNoYTItbmlzdHAyNTYAAAAIbmlzdHAyNTYAAABBBHtjGRMx3fb+TM0P/i+lEs08F9KnTWKje8aAyMkD7blka9Ov0zZnWgPB6Cmu6Duwn/yZ8k7YVQx8QN9XIL/A+Vg="

        const val OPENSSL_ED25519_PBES2 = """-----BEGIN ENCRYPTED PRIVATE KEY-----
MIGbMFcGCSqGSIb3DQEFDTBKMCkGCSqGSIb3DQEFDDAcBAi9I+EeeAvHMAICCAAw
DAYIKoZIhvcNAgkFADAdBglghkgBZQMEASoEEIwHaiqgbcHCVdrwhRoNZfgEQJEs
opLTHjkg3MqcYjI+FAkkejv3r8N5+0wAOz1SnWfRKTSm+tdPjILdH+7Z+QmOpxwc
LNxI+rquGA1rg5KgLis=
-----END ENCRYPTED PRIVATE KEY-----
"""
    }
}
