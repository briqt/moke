package com.briqt.moke.sync

import com.briqt.moke.core.uniffi.FfiKdfParams
import com.briqt.moke.core.uniffi.FfiSyncCryptoException
import com.briqt.moke.core.uniffi.syncDecrypt
import com.briqt.moke.core.uniffi.syncEncrypt
import com.briqt.moke.core.uniffi.syncEncryptWithEntropy
import com.briqt.moke.core.uniffi.syncInspect
import java.security.SecureRandom

/**
 * 备份文件的端到端加密：同步密码经 Argon2id 派生 256 位密钥，AES-256-GCM 加密正文（由 Rust `moke-sync` 实现）。
 *
 * 文件布局（大端）：`MOKESYNC` · 格式版本 u8 · KDF u8(1=Argon2id) · 内存 KiB u32 · 迭代 u32 · 并行 u8 ·
 * salt 长度 u8 + salt · nonce 长度 u8 + nonce · 密文（含 16 字节 tag）。整个头部作为 AAD 参与认证，
 * 改动任何参数都会让解密失败。参数写在头部里，以后调高强度不影响读旧文件。
 */
object SyncCrypto {
    const val FORMAT = 1
    private const val SALT_BYTES = 16
    private const val NONCE_BYTES = 12

    data class KdfParams(val memoryKiB: Int, val iterations: Int, val parallelism: Int)

    val DEFAULT_PARAMS = KdfParams(memoryKiB = 64 * 1024, iterations = 3, parallelism = 1)

    enum class Failure { NOT_BACKUP, NEWER_FORMAT, WRONG_PASSWORD, CORRUPT }

    class CryptoException(val failure: Failure) : Exception(failure.name)

    fun encrypt(
        plain: ByteArray,
        password: String,
        params: KdfParams = DEFAULT_PARAMS,
        random: SecureRandom? = null,
    ): ByteArray = mapErrors {
        val ffiParams = params.toFfi()
        if (random == null) {
            syncEncrypt(plain, password, ffiParams)
        } else {
            val salt = ByteArray(SALT_BYTES).also(random::nextBytes)
            val nonce = ByteArray(NONCE_BYTES).also(random::nextBytes)
            syncEncryptWithEntropy(plain, password, ffiParams, salt, nonce)
        }
    }

    fun decrypt(blob: ByteArray, password: String): ByteArray = mapErrors {
        syncDecrypt(blob, password)
    }

    /** 只看头部：是不是备份文件、格式是否能读（不需要密码）。 */
    fun inspect(blob: ByteArray): KdfParams = mapErrors {
        val p = syncInspect(blob)
        KdfParams(memoryKiB = p.memoryKib, iterations = p.iterations, parallelism = p.parallelism)
    }

    private fun KdfParams.toFfi() = FfiKdfParams(
        memoryKib = memoryKiB,
        iterations = iterations,
        parallelism = parallelism,
    )

    private inline fun <R> mapErrors(block: () -> R): R = try {
        block()
    } catch (e: FfiSyncCryptoException) {
        val failure = when (e) {
            is FfiSyncCryptoException.NotBackup -> Failure.NOT_BACKUP
            is FfiSyncCryptoException.NewerFormat -> Failure.NEWER_FORMAT
            is FfiSyncCryptoException.WrongPassword -> Failure.WRONG_PASSWORD
            is FfiSyncCryptoException.Corrupt -> Failure.CORRUPT
        }
        throw CryptoException(failure)
    }
}
