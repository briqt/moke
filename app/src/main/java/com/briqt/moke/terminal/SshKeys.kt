package com.briqt.moke.terminal

import com.briqt.moke.core.uniffi.SshKeyAlgorithm
import com.briqt.moke.core.uniffi.SshKeyError
import com.briqt.moke.core.uniffi.SshKeyInfo
import com.briqt.moke.core.uniffi.SshKeyInspection
import com.briqt.moke.core.uniffi.SshKeyPlain
import com.briqt.moke.core.uniffi.sshKeyGenerate
import com.briqt.moke.core.uniffi.sshKeyInspect
import com.briqt.moke.core.uniffi.sshKeyIsEncrypted
import com.briqt.moke.core.uniffi.sshKeyKindLabel
import com.briqt.moke.core.uniffi.sshKeySanitizeComment
import com.briqt.moke.core.uniffi.sshKeyUnencryptedPem
import com.briqt.moke.core.uniffi.sshKeyWithCommentIfBlank
import com.hierynomus.sshj.common.KeyDecryptionFailedException
import com.hierynomus.sshj.userauth.keyprovider.OpenSSHKeyV1KeyFile
import java.io.ByteArrayInputStream
import java.io.InputStreamReader
import java.security.Security
import net.schmizz.sshj.userauth.keyprovider.FileKeyProvider
import net.schmizz.sshj.userauth.keyprovider.KeyProvider
import net.schmizz.sshj.userauth.keyprovider.PKCS8KeyFile
import org.bouncycastle.jce.provider.BouncyCastleProvider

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
 * lines, implemented in the shared core. [loadKeyProvider] hands the decrypted key to the
 * connection's key reader.
 */
object SshKeys {
    private const val OPENSSH_BEGIN = "-----BEGIN OPENSSH PRIVATE KEY-----"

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

    /**
     * The key as an `sshj` provider for authentication: decrypted in memory into a plain form
     * `sshj` reads. `null` for unsupported input; a wrong or missing passphrase throws.
     */
    internal fun loadKeyProvider(normalizedPem: String, passphrase: String): KeyProvider? {
        val plain = when (val result = sshKeyUnencryptedPem(normalizedPem, passphrase)) {
            is SshKeyPlain.Pem -> result.utf8
            is SshKeyPlain.Rejected -> when (result.error) {
                SshKeyError.PASSPHRASE_REQUIRED, SshKeyError.WRONG_PASSPHRASE ->
                    throw KeyDecryptionFailedException("Private key decryption failed")
                SshKeyError.EMPTY, SshKeyError.INVALID -> return null
            }
        }
        ensureProvider()
        return try {
            val provider: FileKeyProvider =
                if (plain.startsWith(OPENSSH_BEGIN.toByteArray(Charsets.US_ASCII))) OpenSSHKeyV1KeyFile() else PKCS8KeyFile()
            provider.init(InputStreamReader(ByteArrayInputStream(plain), Charsets.UTF_8))
            // Read now so the decrypted text can be wiped before returning.
            provider.public
            provider.private
            provider
        } finally {
            plain.fill(0)
        }
    }

    private fun ByteArray.startsWith(prefix: ByteArray): Boolean =
        size >= prefix.size && prefix.indices.all { this[it] == prefix[it] }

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

    private fun ensureProvider() {
        if (Security.getProvider(BouncyCastleProvider.PROVIDER_NAME) is BouncyCastleProvider) return
        try {
            Security.removeProvider(BouncyCastleProvider.PROVIDER_NAME)
            Security.insertProviderAt(BouncyCastleProvider(), 1)
        } catch (_: Exception) {
        }
    }
}
