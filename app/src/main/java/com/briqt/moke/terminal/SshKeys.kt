package com.briqt.moke.terminal

import com.briqt.moke.core.uniffi.SshKeyAlgorithm
import com.briqt.moke.core.uniffi.SshKeyError
import com.briqt.moke.core.uniffi.SshKeyInfo
import com.briqt.moke.core.uniffi.SshKeyInspection
import com.briqt.moke.core.uniffi.sshKeyGenerate
import com.briqt.moke.core.uniffi.sshKeyInspect
import com.briqt.moke.core.uniffi.sshKeyIsEncrypted
import com.briqt.moke.core.uniffi.sshKeyKindLabel
import com.briqt.moke.core.uniffi.sshKeySanitizeComment
import com.briqt.moke.core.uniffi.sshKeyWithCommentIfBlank

enum class KeyGenAlgorithm(val defaultName: String) {
    ED25519("Ed25519"),
    RSA_4096("RSA 4096"),
}

enum class KeyParseError {
    EMPTY_KEY,
    PASSPHRASE_REQUIRED,
    WRONG_PASSPHRASE,
    INVALID_KEY,
}

data class ParsedKey(
    val privateKeyPem: String,
    val passphrase: String,
    val publicKey: String,
    val fingerprint: String,
    val algorithmLabel: String,
    val comment: String,
)

sealed interface KeyParseResult {
    data class Ok(val key: ParsedKey) : KeyParseResult
    data class Invalid(val error: KeyParseError) : KeyParseResult
}

/**
 * SSH private key validation, generation (`openssh-key-v1`), fingerprints and `authorized_keys`
 * lines, implemented in the shared core.
 */
object SshKeys {
    /** Generate a key pair; with a passphrase it is encrypted with `aes256-ctr` + bcrypt (16 rounds). */
    fun generate(
        algorithm: KeyGenAlgorithm,
        passphrase: String = "",
        comment: String = "",
    ): ParsedKey {
        val kind = when (algorithm) {
            KeyGenAlgorithm.ED25519 -> SshKeyAlgorithm.ED25519
            KeyGenAlgorithm.RSA_4096 -> SshKeyAlgorithm.RSA4096
        }
        val info = sshKeyGenerate(kind, passphrase, comment)
            ?: throw IllegalStateException("Key generation failed")
        return info.toParsed(passphrase)
    }

    /**
     * Validate any supported private key (`openssh-key-v1`, PKCS#1 RSA/EC/DSA, PKCS#8 plain &
     * PBES1/PBES2 encrypted, `.ppk`) in memory without touching disk.
     */
    fun inspectPrivateKey(
        pem: String,
        passphrase: String = "",
        commentOverride: String? = null,
    ): KeyParseResult = when (val result = sshKeyInspect(pem, passphrase, commentOverride)) {
        is SshKeyInspection.Valid -> KeyParseResult.Ok(result.key.toParsed(passphrase))
        is SshKeyInspection.Rejected -> KeyParseResult.Invalid(result.error.toParseError())
    }

    /** Replace or append a single-line comment on an `authorized_keys` public key line when absent. */
    fun withCommentIfBlank(parsed: ParsedKey, fallbackComment: String): String =
        sshKeyWithCommentIfBlank(parsed.publicKey, parsed.comment, fallbackComment)

    /** Fallback label for legacy unverified keys migrated from older app versions. */
    fun guessKeyKindLabel(pem: String): String = sshKeyKindLabel(pem)

    fun sanitizeComment(comment: String): String = sshKeySanitizeComment(comment)

    internal fun isEncryptedPrivateKey(pem: String): Boolean = sshKeyIsEncrypted(pem)

    private fun SshKeyInfo.toParsed(passphrase: String) = ParsedKey(
        privateKeyPem = privateKeyPem,
        passphrase = passphrase,
        publicKey = publicKey,
        fingerprint = fingerprint,
        algorithmLabel = algorithmLabel,
        comment = comment,
    )

    private fun SshKeyError.toParseError() = when (this) {
        SshKeyError.EMPTY -> KeyParseError.EMPTY_KEY
        SshKeyError.PASSPHRASE_REQUIRED -> KeyParseError.PASSPHRASE_REQUIRED
        SshKeyError.WRONG_PASSPHRASE -> KeyParseError.WRONG_PASSPHRASE
        SshKeyError.INVALID -> KeyParseError.INVALID_KEY
    }
}
