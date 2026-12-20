package com.briqt.moke

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assume.assumeTrue
import org.junit.Test

/**
 * The first kernel start and the first plain call into the native binding must not wait on each
 * other when they happen on two threads at once. Each run uses a fresh JVM, since the order
 * only matters while JNA's classes are still uninitialized.
 */
class CoreBindingStartupTest {
    @Test fun `prepared binding survives a kernel start waiting on a held structure lock`() {
        val run = runRace("forced", "prepared")
        assertEquals(run.output, CoreBindingRace.FINISHED, run.exit)
    }

    /**
     * Repeats every mode many times and records how often the calls deadlock. Skipped unless
     * `MOKE_BINDING_RACE_ROUNDS` is set, for example:
     *
     *     MOKE_BINDING_RACE_ROUNDS=40 ./gradlew :app:testDebugUnitTest --tests '*CoreBindingStartupTest*'
     *
     * The summary and the output of the first deadlocked run of each mode go to `build/binding-race`.
     */
    @Test fun `race rounds`() {
        val rounds = System.getenv("MOKE_BINDING_RACE_ROUNDS")?.toIntOrNull()
        assumeTrue(rounds != null && rounds > 0)
        val modes = (System.getenv("MOKE_BINDING_RACE_MODES") ?: "cold,aligned,forced").split(',')
        val out = File("build/binding-race").apply { deleteRecursively(); mkdirs() }
        val summary = StringBuilder()
        for (mode in modes) for (prepared in listOf(false, true)) {
            val name = mode + if (prepared) "-prepared" else ""
            val counts = sortedMapOf<Int, Int>()
            repeat(rounds!!) { round ->
                val run = runRace(*listOfNotNull(mode, "prepared".takeIf { prepared }).toTypedArray())
                counts.merge(run.exit, 1, Int::plus)
                if (counts[run.exit] == 1) File(out, "$name-exit${run.exit}-round$round.log").writeText(run.output)
            }
            val deadlocks = counts[CoreBindingRace.DEADLOCKED] ?: 0
            summary.appendLine("$name: deadlocked $deadlocks/$rounds, exits $counts")
        }
        File(out, "summary.txt").writeText(summary.toString())
        print(summary)
    }
}
