package com.briqt.moke.terminal

import com.hierynomus.sshj.userauth.certificate.Certificate
import java.math.BigInteger
import java.security.GeneralSecurityException
import java.security.MessageDigest
import java.security.SecureRandom
import net.schmizz.sshj.common.Buffer
import net.schmizz.sshj.common.DisconnectReason
import net.schmizz.sshj.common.KeyType
import net.schmizz.sshj.common.Message
import net.schmizz.sshj.common.SSHPacket
import net.schmizz.sshj.common.SSHRuntimeException
import net.schmizz.sshj.transport.Transport
import net.schmizz.sshj.transport.TransportException
import net.schmizz.sshj.transport.digest.SHA256
import net.schmizz.sshj.transport.kex.KeyExchange
import net.schmizz.sshj.transport.kex.KeyExchangeBase
import org.bouncycastle.crypto.generators.MLKEMKeyPairGenerator
import org.bouncycastle.crypto.kems.MLKEMExtractor
import org.bouncycastle.crypto.params.MLKEMKeyGenerationParameters
import org.bouncycastle.crypto.params.MLKEMParameters
import org.bouncycastle.crypto.params.MLKEMPrivateKeyParameters
import org.bouncycastle.crypto.params.MLKEMPublicKeyParameters
import org.bouncycastle.math.ec.rfc7748.X25519

/**
 * Post-quantum hybrid SSH key exchange `mlkem768x25519-sha256` (RFC 10042).
 *
 * Combines NIST FIPS 203 ML-KEM-768 with X25519 and derives the 32-byte shared secret
 * `K = SHA-256(K_PQ || K_CL)` encoded on the wire as an SSH `string` rather than a signed `mpint`.
 */
class MlKem768X25519Sha256 : KeyExchangeBase(SHA256()) {

    class Factory : net.schmizz.sshj.common.Factory.Named<KeyExchange> {
        override fun getName(): String = NAME
        override fun create(): KeyExchange = MlKem768X25519Sha256()
    }

    private var mlkemPriv: MLKEMPrivateKeyParameters? = null
    private var x25519Priv: ByteArray? = null
    private var cInit: ByteArray? = null
    private var sharedK: BigInteger? = null
    private var completed = false

    override fun init(
        trans: Transport,
        V_S: String,
        V_C: String,
        I_S: ByteArray,
        I_C: ByteArray,
    ) {
        clearEphemeralState()
        sharedK = null
        completed = false
        super.init(trans, V_S, V_C, I_S, I_C)
        digest.init()

        val random = SecureRandom()
        val kpg = MLKEMKeyPairGenerator().apply {
            init(MLKEMKeyGenerationParameters(random, MLKEMParameters.ml_kem_768))
        }
        val mlkemPair = kpg.generateKeyPair()
        val kemPriv = mlkemPair.private as MLKEMPrivateKeyParameters
        val kemPub = (mlkemPair.public as MLKEMPublicKeyParameters).encoded
        if (kemPub.size != MLKEM768_PUBLIC_KEY_BYTES) {
            kemPriv.destroy()
            throw GeneralSecurityException("Unexpected ML-KEM-768 public key length: ${kemPub.size}")
        }

        val xPriv = ByteArray(X25519_KEY_BYTES)
        val xPub = ByteArray(X25519_KEY_BYTES)
        X25519.generatePrivateKey(random, xPriv)
        X25519.generatePublicKey(xPriv, 0, xPub, 0)

        val initPayload = ByteArray(C_INIT_BYTES)
        System.arraycopy(kemPub, 0, initPayload, 0, MLKEM768_PUBLIC_KEY_BYTES)
        System.arraycopy(xPub, 0, initPayload, MLKEM768_PUBLIC_KEY_BYTES, X25519_KEY_BYTES)
        xPub.fill(0)

        mlkemPriv = kemPriv
        x25519Priv = xPriv
        cInit = initPayload

        try {
            trans.write(SSHPacket(Message.KEXDH_INIT).putBytes(initPayload))
        } catch (t: Throwable) {
            clearEphemeralState()
            throw t
        }
    }

    override fun next(msg: Message, packet: SSHPacket): Boolean {
        var rawK: ByteArray? = null
        try {
            if (completed || msg != Message.KEXDH_31) {
                throw TransportException(DisconnectReason.KEY_EXCHANGE_FAILED, "Unexpected packet: $msg")
            }
            completed = true

            val kS = packet.readBytes()
            val sReply = packet.readBytes()
            val sig = packet.readBytes()
            if (packet.available() != 0) {
                throw TransportException(DisconnectReason.KEY_EXCHANGE_FAILED, "Unexpected trailing bytes in KEX reply")
            }

            val expectedFormat = trans.hostKeyAlgorithm.keyFormat
            validateHostKeyBlob(kS, expectedFormat)
            val ksBuf = Buffer.PlainBuffer(kS)
            val parsedHostKey = ksBuf.readPublicKey()
            if (ksBuf.available() != 0 || KeyType.fromKey(parsedHostKey) != expectedFormat) {
                throw TransportException(
                    DisconnectReason.KEY_EXCHANGE_FAILED,
                    "Server host key does not match negotiated ${expectedFormat}",
                )
            }
            hostKey = parsedHostKey

            val clientInit = cInit
            val kemPriv = mlkemPriv
            val xPriv = x25519Priv
            if (clientInit == null || kemPriv == null || xPriv == null || sReply.size != S_REPLY_BYTES) {
                throw TransportException(
                    DisconnectReason.KEY_EXCHANGE_FAILED,
                    "Invalid $NAME reply size: ${sReply.size}",
                )
            }

            val derivedK = decapsulateHybridSecret(kemPriv, xPriv, sReply)
            rawK = derivedK

            val buf = initializedBuffer()
                .putString(kS)
                .putBytes(clientInit)
                .putBytes(sReply)
                .putBytes(derivedK)
            digest.update(buf.array(), buf.rpos(), buf.available())
            H = digest.digest()
            buf.array().fill(0)

            val signature = trans.hostKeyAlgorithm.newSignature()
            val verifyKey = (hostKey as? Certificate<*>)?.key ?: hostKey
            signature.initVerify(verifyKey)
            signature.update(H, 0, H.size)
            if (!signature.verify(sig)) {
                throw TransportException(
                    DisconnectReason.KEY_EXCHANGE_FAILED,
                    "KeyExchange signature verification failed",
                )
            }
            verifyHostCertificateIfPresent(kS)
            sharedK = RawSecretBigInteger(derivedK)
            return true
        } catch (e: TransportException) {
            throw e
        } catch (e: Exception) {
            throw TransportException(DisconnectReason.KEY_EXCHANGE_FAILED, e)
        } finally {
            rawK?.fill(0)
            clearEphemeralState()
        }
    }

    override fun getK(): BigInteger =
        sharedK ?: throw IllegalStateException("Shared secret K has not been established")

    private fun validateHostKeyBlob(kS: ByteArray, expectedFormat: KeyType) {
        val header = Buffer.PlainBuffer(kS)
        val wireType = header.readString()
        val expectedWire = expectedFormat.toString()
        if (wireType != expectedWire) {
            throw TransportException(
                DisconnectReason.KEY_EXCHANGE_FAILED,
                "Host key wire type '$wireType' does not match negotiated '$expectedWire'",
            )
        }
        // Guard against `sshj` `KeyType.ED25519` / `SK_ED25519` allocating `new byte[len]` before checking `available()`.
        when (wireType) {
            "ssh-ed25519" -> {
                val pkLen = header.readUInt32()
                if (pkLen != 32L || header.available() != 32) {
                    throw TransportException(DisconnectReason.KEY_EXCHANGE_FAILED, "Malformed ssh-ed25519 host key blob")
                }
            }
            "sk-ssh-ed25519@openssh.com" -> {
                val pkLen = header.readUInt32()
                if (pkLen != 32L || header.available() < 32) {
                    throw TransportException(DisconnectReason.KEY_EXCHANGE_FAILED, "Malformed sk-ssh-ed25519 host key blob")
                }
            }
        }
    }

    private fun verifyHostCertificateIfPresent(kS: ByteArray) {
        val cert = hostKey as? Certificate<*> ?: return
        if (!trans.config.isVerifyHostKeyCertificates) return
        val certError = try {
            KeyType.CertUtils.verifyHostCertificate(kS, cert, trans.remoteHost)
        } catch (e: Buffer.BufferException) {
            throw TransportException(DisconnectReason.KEY_EXCHANGE_FAILED, "KeyExchange certificate check failed", e)
        } catch (e: SSHRuntimeException) {
            throw TransportException(DisconnectReason.KEY_EXCHANGE_FAILED, "KeyExchange certificate check failed", e)
        }
        if (certError != null) {
            throw TransportException(
                DisconnectReason.KEY_EXCHANGE_FAILED,
                "KeyExchange certificate check failed: $certError",
            )
        }
    }

    private fun clearEphemeralState() {
        runCatching { mlkemPriv?.destroy() }
        mlkemPriv = null
        x25519Priv?.fill(0)
        x25519Priv = null
        cInit?.fill(0)
        cInit = null
    }

    /**
     * `sshj`'s `KeyExchanger` serializes `getK()` via `Buffer.putMPInt(BigInteger)`, which writes
     * `putUInt32(bi.toByteArray().length)` followed by `putRawBytes(bi.toByteArray())`.
     *
     * RFC 10042 encodes the 32-byte hybrid hash `K` as an SSH `string` (exact 32 bytes without
     * `mpint` sign-padding when bit 255 is 1 or zero-stripping when leading bytes are `0x00`).
     * Overriding [toByteArray] makes `Buffer.putMPInt` emit the exact SSH `string` framing.
     */
    internal class RawSecretBigInteger(rawBytes: ByteArray) : BigInteger(1, NON_ZERO_PLACEHOLDER) {
        private val exactBytes: ByteArray = rawBytes.copyOf()
        override fun toByteArray(): ByteArray = exactBytes.copyOf()
        override fun toByte(): Byte = exactBytes.lastOrNull() ?: 0
        override fun toShort(): Short = toByte().toShort()

        companion object {
            private val NON_ZERO_PLACEHOLDER = byteArrayOf(1)
        }
    }

    companion object {
        const val NAME = "mlkem768x25519-sha256"
        internal const val MLKEM768_PUBLIC_KEY_BYTES = 1184
        internal const val MLKEM768_CIPHERTEXT_BYTES = 1088
        internal const val MLKEM768_SECRET_BYTES = 32
        internal const val X25519_KEY_BYTES = 32
        internal const val C_INIT_BYTES = MLKEM768_PUBLIC_KEY_BYTES + X25519_KEY_BYTES
        internal const val S_REPLY_BYTES = MLKEM768_CIPHERTEXT_BYTES + X25519_KEY_BYTES

        internal fun decapsulateHybridSecret(
            kemPriv: MLKEMPrivateKeyParameters,
            xPriv: ByteArray,
            sReply: ByteArray,
        ): ByteArray {
            if (sReply.size != S_REPLY_BYTES) {
                throw TransportException(
                    DisconnectReason.KEY_EXCHANGE_FAILED,
                    "Invalid $NAME reply size: ${sReply.size}",
                )
            }
            val ct = sReply.copyOfRange(0, MLKEM768_CIPHERTEXT_BYTES)
            var kPq: ByteArray? = null
            val kCl = ByteArray(X25519_KEY_BYTES)
            val combined = ByteArray(MLKEM768_SECRET_BYTES + X25519_KEY_BYTES)
            try {
                val extracted = try {
                    MLKEMExtractor(kemPriv).extractSecret(ct)
                } catch (e: RuntimeException) {
                    throw TransportException(DisconnectReason.KEY_EXCHANGE_FAILED, "ML-KEM-768 decapsulation failed", e)
                }
                kPq = extracted
                if (extracted.size != MLKEM768_SECRET_BYTES) {
                    throw TransportException(
                        DisconnectReason.KEY_EXCHANGE_FAILED,
                        "Unexpected ML-KEM-768 secret length: ${extracted.size}",
                    )
                }
                val validCurve = X25519.calculateAgreement(xPriv, 0, sReply, MLKEM768_CIPHERTEXT_BYTES, kCl, 0)
                var nonZero = 0
                for (b in kCl) nonZero = nonZero or (b.toInt() and 0xff)
                if (!validCurve || nonZero == 0) {
                    throw TransportException(DisconnectReason.KEY_EXCHANGE_FAILED, "Invalid X25519 peer public key")
                }
                System.arraycopy(extracted, 0, combined, 0, MLKEM768_SECRET_BYTES)
                System.arraycopy(kCl, 0, combined, MLKEM768_SECRET_BYTES, X25519_KEY_BYTES)
                return MessageDigest.getInstance("SHA-256").digest(combined)
            } finally {
                ct.fill(0)
                kPq?.fill(0)
                kCl.fill(0)
                combined.fill(0)
            }
        }
    }
}
