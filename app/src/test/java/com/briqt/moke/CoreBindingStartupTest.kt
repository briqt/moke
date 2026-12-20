package com.briqt.moke

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * The first kernel start and the first plain call into the native binding must not wait on each
 * other when they happen on two threads at once. Each run uses a fresh JVM, since the order
 * only matters while JNA's classes are still uninitialized.
 */
class CoreBindingStartupTest {
    @Test fun `prepared binding survives a kernel start waiting on a held structure lock`() {
        val run = runRace("prepared")
        assertEquals(run.output, CoreBindingRace.FINISHED, run.exit)
    }
}
