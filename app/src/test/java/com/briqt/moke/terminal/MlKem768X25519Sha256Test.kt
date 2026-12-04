package com.briqt.moke.terminal

import com.hierynomus.sshj.key.KeyAlgorithm
import com.hierynomus.sshj.key.KeyAlgorithms
import java.lang.reflect.Proxy
import java.security.MessageDigest
import java.security.SecureRandom
import net.schmizz.sshj.DefaultConfig
import net.schmizz.sshj.common.Buffer
import net.schmizz.sshj.common.Message
import net.schmizz.sshj.common.SSHPacket
import net.schmizz.sshj.transport.Transport
import net.schmizz.sshj.transport.TransportException
import net.schmizz.sshj.transport.kex.KeyExchange
import org.bouncycastle.crypto.kems.MLKEMGenerator
import org.bouncycastle.crypto.params.MLKEMParameters
import org.bouncycastle.crypto.params.MLKEMPublicKeyParameters
import org.bouncycastle.math.ec.rfc7748.X25519
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class MlKem768X25519Sha256Test {

    @Test
    fun `RawSecretBigInteger preserves exact 32-byte string framing under Buffer putMPInt`() {
        val cases = listOf(
            ByteArray(32), // all zeros
            ByteArray(32).apply { this[0] = 0x00; this[1] = 0x00; this[2] = 0x5a }, // leading zeros
            ByteArray(32).apply { this[0] = 0x80.toByte(); this[31] = 0x01 }, // MSB set
            ByteArray(32) { 0xff.toByte() }, // all 0xff
            ByteArray(32) { (it + 1).toByte() }, // standard positive
        )
        for (raw in cases) {
            val viaMpInt = Buffer.PlainBuffer()
                .putMPInt(MlKem768X25519Sha256.RawSecretBigInteger(raw))
                .compactData
            val expectedString = Buffer.PlainBuffer()
                .putBytes(raw)
                .compactData
            assertEquals(36, viaMpInt.size)
            assertArrayEquals(expectedString, viaMpInt)
        }
    }

    @Test
    fun `full RFC 10042 mlkem768x25519-sha256 handshake agrees on K and H across MSB=0 and MSB=1 secrets`() {
        val hostKeyParsed = SshKeys.generate(KeyGenAlgorithm.ED25519, comment = "host")
        val hostKp = SshKeys.loadKeyProvider(hostKeyParsed.privateKeyPem, "")!!
        val hostKeyAlg: KeyAlgorithm = KeyAlgorithms.EdDSA25519().create()
        val kS = Buffer.PlainBuffer().putPublicKey(hostKp.public).compactData

        val vC = "SSH-2.0-moke_test"
        val vS = "SSH-2.0-OpenSSH_10.2"
        val iC = "client-kexinit-payload".toByteArray(Charsets.US_ASCII)
        val iS = "server-kexinit-payload".toByteArray(Charsets.US_ASCII)

        var sawMsbZero = false
        var sawMsbOne = false
        val random = SecureRandom(ByteArray(32) { (it * 3 + 1).toByte() })

        repeat(24) {
            var capturedInitPacket: SSHPacket? = null
            val config = DefaultConfig()
            val transport = Proxy.newProxyInstance(
                Transport::class.java.classLoader,
                arrayOf(Transport::class.java),
            ) { _, method, args ->
                when (method.name) {
                    "write" -> {
                        capturedInitPacket = args[0] as SSHPacket
                        0L
                    }
                    "getHostKeyAlgorithm" -> hostKeyAlg
                    "getConfig" -> config
                    "getRemoteHost" -> "example.internal"
                    else -> throw UnsupportedOperationException("Unexpected Transport.${method.name}")
                }
            } as Transport

            val kex = MlKem768X25519Sha256.Factory().create()
            kex.init(transport, vS, vC, iS, iC)

            val initCopy = Buffer.PlainBuffer(capturedInitPacket!!.compactData)
            assertEquals(Message.KEXDH_INIT.toByte(), initCopy.readByte())
            val cInit = initCopy.readBytes()
            assertEquals(1216, cInit.size)

            // Simulate RFC 10042 server encapsulation + X25519 key agreement + Ed25519 signature over H.
            val clientKemPub = MLKEMPublicKeyParameters(
                MLKEMParameters.ml_kem_768,
                cInit.copyOfRange(0, 1184),
            )
            val enc = MLKEMGenerator(random).generateEncapsulated(clientKemPub)
            val ct = enc.encapsulation
            val kPq = enc.secret
            assertEquals(1088, ct.size)
            assertEquals(32, kPq.size)

            val sPriv = ByteArray(32)
            val sPub = ByteArray(32)
            val kCl = ByteArray(32)
            X25519.generatePrivateKey(random, sPriv)
            X25519.generatePublicKey(sPriv, 0, sPub, 0)
            assertTrue(X25519.calculateAgreement(sPriv, 0, cInit, 1184, kCl, 0))

            val sReply = ct + sPub
            assertEquals(1120, sReply.size)

            val expectedRawK = MessageDigest.getInstance("SHA-256").digest(kPq + kCl)
            if ((expectedRawK[0].toInt() and 0x80) == 0) sawMsbZero = true else sawMsbOne = true

            val hInput = Buffer.PlainBuffer()
                .putString(vC)
                .putString(vS)
                .putBytes(iC)
                .putBytes(iS)
                .putBytes(kS)
                .putBytes(cInit)
                .putBytes(sReply)
                .putBytes(expectedRawK)
                .compactData
            val expectedH = MessageDigest.getInstance("SHA-256").digest(hInput)

            val sigEngine = hostKeyAlg.newSignature()
            sigEngine.initSign(hostKp.private)
            sigEngine.update(expectedH, 0, expectedH.size)
            val sigWire = Buffer.PlainBuffer()
                .putString(hostKeyAlg.keyFormat.toString())
                .putBytes(sigEngine.encode(sigEngine.sign()))
                .compactData

            val replyPacket = SSHPacket(Message.KEXDH_31)
                .putBytes(kS)
                .putBytes(sReply)
                .putBytes(sigWire)
            // Position reader past the message byte, matching sshj's KeyExchanger dispatch.
            replyPacket.readByte()

            assertTrue(kex.next(Message.KEXDH_31, replyPacket))
            assertArrayEquals(expectedH, kex.h)
            assertArrayEquals(expectedRawK, kex.k.toByteArray())
            assertEquals(hostKp.public, kex.hostKey)
        }
        assertTrue("Expected both MSB=0 and MSB=1 shared secrets across rounds", sawMsbZero && sawMsbOne)
    }

    @Test
    fun `rejects truncated reply, low-order X25519 peer key, and tampered ciphertext`() {
        val hostKeyParsed = SshKeys.generate(KeyGenAlgorithm.ED25519)
        val hostKp = SshKeys.loadKeyProvider(hostKeyParsed.privateKeyPem, "")!!
        val hostKeyAlg: KeyAlgorithm = KeyAlgorithms.EdDSA25519().create()
        val kS = Buffer.PlainBuffer().putPublicKey(hostKp.public).compactData
        val config = DefaultConfig()

        fun newInitialized(): Pair<KeyExchange, ByteArray> {
            var cInit = ByteArray(0)
            val transport = Proxy.newProxyInstance(
                Transport::class.java.classLoader,
                arrayOf(Transport::class.java),
            ) { _, method, args ->
                when (method.name) {
                    "write" -> {
                        val copy = Buffer.PlainBuffer((args[0] as SSHPacket).compactData)
                        copy.readByte()
                        cInit = copy.readBytes()
                        0L
                    }
                    "getHostKeyAlgorithm" -> hostKeyAlg
                    "getConfig" -> config
                    "getRemoteHost" -> "example.internal"
                    else -> throw UnsupportedOperationException()
                }
            } as Transport
            val kex = MlKem768X25519Sha256()
            kex.init(transport, "SSH-2.0-S", "SSH-2.0-C", byteArrayOf(1), byteArrayOf(2))
            return kex to cInit
        }

        // 1. Wrong S_REPLY size
        run {
            val (kex, _) = newInitialized()
            val pkt = SSHPacket(Message.KEXDH_31).putBytes(kS).putBytes(ByteArray(1119)).putBytes(ByteArray(64))
            pkt.readByte()
            try {
                kex.next(Message.KEXDH_31, pkt)
                fail("Expected TransportException on truncated S_REPLY")
            } catch (_: TransportException) {
            }
        }

        // 2. All-zero (low-order) X25519 peer public key
        run {
            val (kex, cInit) = newInitialized()
            val clientKemPub = MLKEMPublicKeyParameters(MLKEMParameters.ml_kem_768, cInit.copyOfRange(0, 1184))
            val enc = MLKEMGenerator(SecureRandom()).generateEncapsulated(clientKemPub)
            val badReply = enc.encapsulation + ByteArray(32) // all-zero X25519 point
            val pkt = SSHPacket(Message.KEXDH_31).putBytes(kS).putBytes(badReply).putBytes(ByteArray(64))
            pkt.readByte()
            try {
                kex.next(Message.KEXDH_31, pkt)
                fail("Expected TransportException on low-order X25519 peer key")
            } catch (_: TransportException) {
            }
        }

        // 3. Tampered ML-KEM ciphertext leads to implicit rejection -> different K -> signature mismatch
        run {
            val (kex, cInit) = newInitialized()
            val random = SecureRandom()
            val clientKemPub = MLKEMPublicKeyParameters(MLKEMParameters.ml_kem_768, cInit.copyOfRange(0, 1184))
            val enc = MLKEMGenerator(random).generateEncapsulated(clientKemPub)
            val sPriv = ByteArray(32)
            val sPub = ByteArray(32)
            val kCl = ByteArray(32)
            X25519.generatePrivateKey(random, sPriv)
            X25519.generatePublicKey(sPriv, 0, sPub, 0)
            X25519.calculateAgreement(sPriv, 0, cInit, 1184, kCl, 0)
            val origReply = enc.encapsulation + sPub
            val origK = MessageDigest.getInstance("SHA-256").digest(enc.secret + kCl)
            val h = MessageDigest.getInstance("SHA-256").digest(
                Buffer.PlainBuffer()
                    .putString("SSH-2.0-C").putString("SSH-2.0-S")
                    .putBytes(byteArrayOf(2)).putBytes(byteArrayOf(1))
                    .putBytes(kS).putBytes(cInit).putBytes(origReply).putBytes(origK)
                    .compactData
            )
            val sigEngine = hostKeyAlg.newSignature()
            sigEngine.initSign(hostKp.private)
            sigEngine.update(h, 0, h.size)
            val sigWire = Buffer.PlainBuffer().putString(hostKeyAlg.keyFormat.toString()).putBytes(sigEngine.encode(sigEngine.sign())).compactData

            val tamperedReply = origReply.copyOf().also { it[0] = (it[0].toInt() xor 0x01).toByte() }
            val pkt = SSHPacket(Message.KEXDH_31).putBytes(kS).putBytes(tamperedReply).putBytes(sigWire)
            pkt.readByte()
            try {
                kex.next(Message.KEXDH_31, pkt)
                fail("Expected TransportException on tampered ciphertext")
            } catch (_: TransportException) {
            }
            try {
                kex.k
                fail("Unauthenticated shared secret K must not be retained after signature failure")
            } catch (_: IllegalStateException) {
            }
        }

        // 4. Mismatched K_S host key wire format and oversized ssh-ed25519 length field are rejected cleanly without OOM
        run {
            val (kexMismatch, _) = newInitialized()
            val fakeRsaKs = Buffer.PlainBuffer().putString("ssh-rsa").putBytes(ByteArray(16)).compactData
            val pkt1 = SSHPacket(Message.KEXDH_31).putBytes(fakeRsaKs).putBytes(ByteArray(1120)).putBytes(ByteArray(64))
            pkt1.readByte()
            try {
                kexMismatch.next(Message.KEXDH_31, pkt1)
                fail("Expected TransportException on mismatched K_S wire type")
            } catch (_: TransportException) {
            }

            val (kexOversized, _) = newInitialized()
            val maliciousEdKs = Buffer.PlainBuffer().putString("ssh-ed25519").putUInt32(0x7fff_ffffL).compactData
            val pkt2 = SSHPacket(Message.KEXDH_31).putBytes(maliciousEdKs).putBytes(ByteArray(1120)).putBytes(ByteArray(64))
            pkt2.readByte()
            try {
                kexOversized.next(Message.KEXDH_31, pkt2)
                fail("Expected TransportException on oversized ssh-ed25519 length")
            } catch (_: TransportException) {
            }
        }
    }
}
