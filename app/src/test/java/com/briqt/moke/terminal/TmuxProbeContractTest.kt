package com.briqt.moke.terminal

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class TmuxProbeContractTest {
    private fun cases(): List<Pair<String, String>> =
        checkNotNull(javaClass.getResource("/tmux-probe/capability.tsv")).readText().lines()
            .filter { it.isNotEmpty() && !it.startsWith("#") }
            .map { line ->
                val (expected, hex) = line.split('\t')
                expected to hex.chunked(2).map { it.toInt(16).toByte() }.toByteArray().decodeToString()
            }

    private fun name(c: TmuxObserverCapability) = when (c) {
        TmuxObserverCapability.Supported -> "SUPPORTED"
        TmuxObserverCapability.Unsupported -> "UNSUPPORTED"
        TmuxObserverCapability.Failure -> "FAILURE"
    }

    @Test fun `capability classification matches the shared golden cases`() {
        val all = cases()
        assertTrue(all.size > 20)
        for ((expected, output) in all) assertEquals(output, expected, name(parseTmuxObserverCapability(output)))
    }

    @Test fun `capability length bound counts UTF-16 units`() {
        val record = "__MOKE_TMUX_V1__|CAPABILITY|SUPPORTED\n"
        val padLine = "x".repeat(262_144 - record.length - 1) + "\n"
        assertEquals("SUPPORTED", name(parseTmuxObserverCapability(padLine + record)))
        assertEquals("FAILURE", name(parseTmuxObserverCapability("x$padLine$record")))
        val wide = "😀".repeat((262_144 - record.length - 1) / 2) + "\n"
        assertEquals("SUPPORTED", name(parseTmuxObserverCapability(wide + record)))
        assertEquals("FAILURE", name(parseTmuxObserverCapability("😀$wide$record")))
    }
}
