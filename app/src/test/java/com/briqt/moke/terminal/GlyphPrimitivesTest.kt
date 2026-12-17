package com.briqt.moke.terminal

import com.briqt.moke.core.uniffi.GlyphRequest
import com.briqt.moke.core.uniffi.glyphBatch
import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Inspect decoded edge occupancy independently of the production arm table. */
class GlyphPrimitivesTest {
    private fun masks(codes: List<Int>): List<Array<BooleanArray>> {
        val data = ByteBuffer.wrap(glyphBatch(codes.map { GlyphRequest(it, 32, 32, 4) }))
            .order(ByteOrder.LITTLE_ENDIAN)
        return codes.map {
            val mask = Array(32) { BooleanArray(32) }
            while (true) {
                val op = data.get().toInt()
                if (op == 0) break
                assertEquals(1, op)
                assertEquals(255, data.get().toInt() and 255)
                val x0 = data.int
                val y0 = data.int
                val x1 = data.int
                val y1 = data.int
                for (y in y0 until y1) mask[y].fill(true, x0, x1)
            }
            mask
        }.also { assertTrue(!data.hasRemaining()) }
    }

    @Test fun straightEdgesAndDashCountsMatchCharacterNames() {
        val codes = (0x2500..0x257f).filterNot { it in 0x256d..0x2573 }
        val names = listOf("LEFT", "RIGHT", "UP", "DOWN")
        val weight = mapOf("LIGHT" to 1, "SINGLE" to 1, "HEAVY" to 2, "DOUBLE" to 3)
        for ((cp, mask) in codes.zip(masks(codes))) {
            val name = requireNotNull(Character.getName(cp)).removePrefix("BOX DRAWINGS ")
            if ("DASH" in name) {
                val count = when {
                    "TRIPLE" in name -> 3
                    "QUADRUPLE" in name -> 4
                    else -> 2
                }
                val line = if ("HORIZONTAL" in name) mask[16] else BooleanArray(32) { mask[it][16] }
                assertEquals(name, count, line.indices.count { line[it] && (it == 0 || !line[it - 1]) })
                continue
            }
            val arms = IntArray(4)
            for (clause in name.split(" AND ")) {
                val size = clause.split(" ").firstNotNullOfOrNull { weight[it] }
                    ?: weight.getValue(name.substringBefore(' '))
                for (i in arms.indices) {
                    val axis = if (i < 2) "HORIZONTAL" else "VERTICAL"
                    if (names[i] in clause || axis in clause) arms[i] = size
                }
            }
            for (i in arms.indices) for (j in 0 until 32) {
                val edge = if (i % 2 == 0) 0 else 31
                val actual = if (i < 2) mask[j][edge] else mask[edge][j]
                val expected = when (arms[i]) {
                    1 -> j in 14..17
                    2 -> j in 12..19
                    3 -> j in 10..13 || j in 18..21
                    else -> false
                }
                assertEquals("$name ${names[i]} $j", expected, actual)
            }
        }
    }

    @Test fun junctionsPreserveNestedRailsAndSingleBranches() {
        val expected = mapOf(
            '╔' to "...../.####/.#.../.#.##/.#.#.",
            '╒' to "...../..###/..#../..###/..#..",
            '╓' to "...../...../.####/.#.#./.#.#.",
            '╠' to ".#.#./.#.##/.#.../.#.##/.#.#.",
            '╪' to "..#../#####/..#../#####/..#..",
            '╫' to ".#.#./.#.#./#####/.#.#./.#.#.",
            '╬' to ".#.#./##.##/...../##.##/.#.#.",
        )
        for ((glyph, mask) in expected.keys.zip(masks(expected.keys.map { it.code }))) {
            val sample = (8..24 step 4).joinToString("/") { y ->
                (8..24 step 4).map { x -> if (mask[y][x]) '#' else '.' }.joinToString("")
            }
            assertEquals(glyph.toString(), expected[glyph], sample)
        }
    }
}
