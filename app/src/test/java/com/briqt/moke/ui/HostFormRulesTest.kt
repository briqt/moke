package com.briqt.moke.ui

import com.briqt.moke.terminal.PortForwards
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Shared golden cases for the host form text rules (same file as the Rust tests). */
class HostFormRulesTest {
    private fun unhex(hex: String) = hex.chunked(2).map { it.toInt(16).toByte() }.toByteArray().decodeToString()

    private fun cases(kind: String): List<Pair<String, String>> =
        checkNotNull(javaClass.getResource("/host-form/rules.tsv")).readText().lines()
            .filter { it.startsWith("$kind\t") }
            .map { line -> line.split('\t').let { unhex(it[1]) to it[2] } }

    @Test fun ports() {
        for ((kind, minimum) in listOf("port1" to 1, "port1024" to 1024)) {
            val all = cases(kind)
            assertTrue(all.size > 20)
            for ((input, expected) in all)
                assertEquals("$kind $input", expected, FormValidation.port(input, minimum)?.toString() ?: "-")
        }
    }

    @Test fun hosts() {
        for ((input, expected) in cases("host")) assertEquals(input, expected == "T", FormValidation.host(input))
    }

    @Test fun usernames() {
        for ((input, expected) in cases("user")) assertEquals(input, expected == "T", FormValidation.username(input))
    }

    @Test fun forwardPorts() {
        for ((input, expected) in cases("fwd")) {
            val (ports, invalid) = expected.split('|')
            val parsed = PortForwards.parsePorts(input)
            assertEquals(input, ports, parsed.ports.joinToString(","))
            assertEquals(input, invalid.split('.').filter { it.isNotEmpty() }.map(::unhex), parsed.invalid)
        }
    }
}
