package com.briqt.moke.update

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class UpdateCheckerTest {
    @Test
    fun `isNewer bridges semver precedence in both directions`() {
        assertTrue(UpdateChecker.isNewer("0.1.17", "0.1.16"))
        assertFalse(UpdateChecker.isNewer("0.1.16", "0.1.16"))
        assertTrue(UpdateChecker.isNewer("0.1.17", "0.1.17-rc.1"))
        assertFalse(UpdateChecker.isNewer("0.1.17-rc.1", "0.1.17"))
    }

    @Test
    fun `invalid or null version is never offered and never throws`() {
        assertFalse(UpdateChecker.isNewer("latest", "0.1.16"))
        assertFalse(UpdateChecker.isNewer("0.1.17", "debug"))
        assertFalse(UpdateChecker.isNewer(null, "0.2.6"))
        assertFalse(UpdateChecker.isNewer("0.2.6", null))
        assertFalse(UpdateChecker.isNewer(null, null))
        assertFalse(UpdateChecker.isNewer("", "0.2.6"))
        assertFalse(UpdateChecker.isNewer("0.2.6", "   "))
    }
}
