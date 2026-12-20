package com.briqt.moke.data

import com.briqt.moke.terminal.KeyGenAlgorithm
import com.briqt.moke.terminal.SshKeys
import org.junit.Assert.assertEquals
import org.junit.Test

class KeyMigrationTest {
    @Test
    fun `normalizes UTF-8 BOM in deterministicKeyId and matches equals ignoreCase on Unicode key names`() {
        val gen = SshKeys.generate(KeyGenAlgorithm.ED25519, comment = "bom-test")
        val withBomAndCrlf = "\uFEFF" + gen.privateKeyPem.replace("\n", "\r\n") + "\r\n"
        assertEquals(deterministicKeyId(gen.privateKeyPem, "p"), deterministicKeyId(withBomAndCrlf, "p"))

        // Turkish dotted capital 'İ' equals 'i' under Kotlin/JVM equals(ignoreCase = true),
        // matching the editor name check.
        val existing = listOf(KeyEntry(id = "k1", name = "İstanbul"))
        assertEquals("istanbul (2)", uniqueKeyName("istanbul", existing))
    }
}
