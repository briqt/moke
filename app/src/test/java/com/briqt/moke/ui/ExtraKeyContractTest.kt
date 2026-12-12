package com.briqt.moke.ui

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ExtraKeyContractTest {
    private fun signature(config: ExtraKeyConfig) = config.rows.joinToString("|") { row ->
        row.joinToString(",") { (it.primary as? ExtraKeySpec.Builtin)?.id ?: "custom" }
    }

    private fun apply(config: ExtraKeyConfig, op: String) = with(config) {
        when (op) {
            "move" -> swapSlots(0 to 0, 1 to 5)
            "tail" -> swapSlots(0 to 6, 1 to 2)
            "mod" -> assignPrimary(1, 0, ExtraKeySpec.Builtin("ctrl"))
            "dup" -> assignPrimary(0, 5, ExtraKeySpec.Builtin("shift"))
            "reassign" -> assignPrimary(1, 2, ExtraKeySpec.Builtin("shift"))
            "sub" -> assignSecondary(0, 5, ExtraKeySpec.Builtin("tab", "↘", ExtraKeyIcon.RETURN))
            "badsub" -> assignSecondary(0, 0, ExtraKeySpec.Builtin("ctrl"))
            "combo" -> assignPrimary(0, 5, ExtraKeySpec.CustomCombo(
                listOf(ComboStepSpec.PREFIX_CTRL_B, ComboStepSpec(ComboTarget.SLASH, true, true, true)),
                "/\"\\字", ExtraKeyIcon.SPLIT_HORIZONTAL,
            ))
            "replace" -> assignPrimary(1, 6, ExtraKeySpec.Builtin("f12"))
            "compact" -> copy(height = ExtraKeyHeight.COMFORTABLE, compactSymbols = true)
            else -> resizeColumns(op.toInt())
        }
    }

    @Test fun savedLayoutsAndEditsMatchAndroidBytes() {
        val lines = checkNotNull(javaClass.getResource("/extra-keys/layouts.jsonl")).readText().lines()
        for ((i, line) in lines.withIndex().drop(1)) {
            if (line.isEmpty()) continue
            val case = JSONObject(line)
            val raw = case.getString("raw")
            val pad = if (case.has("limit")) case.getInt("limit") - raw.toByteArray().size else 0
            var config = ExtraKeyLayout.parseConfig(raw + " ".repeat(pad))
            if (case.optBoolean("loose")) {
                assertFalse(case.getBoolean("default"))
                assertTrue(config.isDefault)
                continue
            }
            assertEquals("before $i", case.getString("before"), signature(config))
            for (op in case.getString("ops").split(' ').filter { it.isNotEmpty() }) {
                config = apply(config, op)
            }
            assertEquals("after $i", case.getString("after"), signature(config))
            assertEquals("default $i", case.getBoolean("default"), config.isDefault)
            assertEquals("displaced $i", case.getString("displaced"), ExtraKeyLayout.displacedDefaults(config).joinToString(","))
            val encoded = ExtraKeyLayout.encodeConfig(config)
            assertEquals("encoded $i", case.getString("encoded"), encoded)
            assertEquals("read back $i", config, ExtraKeyLayout.parseConfig(encoded))
        }
    }

    @Test fun untouchedEarlierDefaultFollowsAndCustomLayoutsKeepTheirBasis() {
        assertTrue(ExtraKeyLayout.parseConfig(ExtraKeyLayout.LEGACY_DEFAULT).isDefault)
        val legacyCustom = ExtraKeyLayout.parseConfig("f1,ctrl,alt,up,home,end|tab,btab,left,down,right,cc")
        assertEquals(listOf("esc"), ExtraKeyLayout.displacedDefaults(legacyCustom))
        assertEquals(listOf("esc"), ExtraKeyLayout.displacedDefaults(legacyCustom.resizeColumns(8)))
        val edited = ExtraKeyConfig.DEFAULT.assignPrimary(0, 0, ExtraKeySpec.Builtin("f2"))
        assertEquals(listOf("esc"), ExtraKeyLayout.displacedDefaults(edited))
        assertEquals(edited, ExtraKeyLayout.parseConfig(ExtraKeyLayout.encodeConfig(edited)))
    }

    @Test fun editorCatalogRoundTripsThroughTheCore() {
        val base = ExtraKeyConfig.DEFAULT
        val specs = (ExtraKeyLayout.groups.flatMap { it.second } + ExtraKeyLayout.actionIds)
            .map { ExtraKeySpec.Builtin(it) } +
            ComboTarget.entries.map { ExtraKeySpec.CustomCombo(listOf(ComboStepSpec(it))) } +
            ExtraKeyIcon.entries.map { ExtraKeySpec.Builtin("esc", customIcon = it) }
        for (spec in specs) {
            val config = base.assignPrimary(0, 0, spec)
            assertEquals(spec, config.rows[0][0].primary)
            assertEquals(config, ExtraKeyLayout.parseConfig(ExtraKeyLayout.encodeConfig(config)))
        }
    }
}
